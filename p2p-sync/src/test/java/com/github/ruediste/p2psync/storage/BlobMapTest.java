package com.github.ruediste.p2psync.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage.RootRefHandle;

/**
 * Tests {@link BlobMap}, {@link BlobPartMap} and {@link TypedBlobPartMap}.
 * After each commit, the file is verified using {@link StorageCheck}, which
 * detects leaked blocks, wrong reference counts and exclusive blocks with
 * several owners.
 */
public class BlobMapTest {
    private static final BlobMap.Config<Long> CONFIG = new BlobMap.Config<>(Area.META, KeyType.longs());
    private static final BlobPartMap.Config<Long> PART_CONFIG = new BlobPartMap.Config<>(Area.META, KeyType.longs());
    private static final int KB = 1024;
    private static final int MB = 1024 * KB;

    @TempDir
    Path tempDir;

    private final Random random = new Random(1);
    private String dbPath;
    private DataStorage storage;
    private List<RootRefHandle<?>> handles;
    private BlobMap<Long> map;
    /** Shares the blocks of {@link #map} after {@link #takeSnapshot()}. */
    private BlobMap<Long> snapshot;
    private BlobPartMap<Long> partMap;

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("blob-map.db").toString();
        openStorage();
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    private static List<RootRefHandle<?>> handles(DataStorage storage) {
        return List.of(storage.getRootRefHandle(1, CONFIG.blockType), storage.getRootRefHandle(2, CONFIG.blockType),
                storage.getRootRefHandle(3, PART_CONFIG.blockType));
    }

    private void openStorage() {
        storage = new DataStorage();
        handles = handles(storage);
        storage.open(dbPath);
        map = new BlobMap<>(storage, CONFIG);
        map.setRootOffset(handles.get(0).blockOffset);
        snapshot = new BlobMap<>(storage, CONFIG);
        snapshot.setRootOffset(handles.get(1).blockOffset);
        partMap = new BlobPartMap<>(storage, PART_CONFIG);
        partMap.setRootOffset(handles.get(2).blockOffset);
    }

    private void commit() {
        handles.get(0).blockOffset = map.rootOffset();
        handles.get(1).blockOffset = snapshot.rootOffset();
        handles.get(2).blockOffset = partMap.rootOffset();
        storage.commit();
    }

    /** Commits, checks the file and opens it again. */
    private void commitAndCheck() {
        commit();
        storage.close();
        var checked = new DataStorage();
        handles(checked);
        var report = StorageCheck.check(checked, dbPath);
        assertTrue(report.isOk(), () -> String.join("\n", report.errors));
        openStorage();
    }

    private void takeSnapshot() {
        snapshot.setRootOffset(map.rootOffset());
        commitAndCheck();
    }

    private byte[] bytes(int length) {
        byte[] result = new byte[length];
        random.nextBytes(result);
        return result;
    }

    private static byte[] readAll(BlobMap<Long> map, long key) {
        return map.read(key, 0, Math.toIntExact(map.length(key)));
    }

    private long referencedDataBlocks() {
        commit();
        storage.close();
        var checked = new DataStorage();
        handles(checked);
        long result = StorageCheck.check(checked, dbPath).stats.get(Area.DATA)
                .blocks(StorageCheck.BlockKind.REFERENCED);
        openStorage();
        return result;
    }

    /**
     * Writes blobs with lengths around the limits of the storage types, and checks
     * that the content survives reopening and that removing them frees all blocks.
     */
    @Test
    void roundTripsAllSizes() {
        roundTrip(0, 1, 2 * KB - 1, 2 * KB, 4 * KB, 4 * KB + 1, 64 * KB, 64 * KB + 1, 512 * KB - 1, 512 * KB,
                2 * MB + 1);
    }

    /**
     * Like {@link #roundTripsAllSizes()}, with a blob spanning several entries of
     * external extents.
     */
    @Test
    @Tag("integration")
    void roundTripsLargeBlob() {
        roundTrip(33 * MB);
    }

    private void roundTrip(int... lengths) {
        long emptyBlocks = referencedDataBlocks();
        var expected = new ArrayList<byte[]>();
        for (int length : lengths) {
            byte[] data = bytes(length);
            map.write((long) expected.size(), 0, data);
            expected.add(data);
        }
        commitAndCheck();

        for (int i = 0; i < lengths.length; i++) {
            assertEquals(lengths[i], map.length((long) i));
            assertArrayEquals(expected.get(i), readAll(map, i));
        }
        var keys = new ArrayList<Long>();
        map.forEach(keys::add);
        assertEquals(java.util.stream.LongStream.range(0, lengths.length).boxed().toList(), keys);

        keys.forEach(key -> assertTrue(map.remove(key)));
        assertFalse(map.remove(0L));
        assertFalse(map.iterator().hasNext());
        commitAndCheck();
        assertEquals(emptyBlocks, referencedDataBlocks());
    }

    /**
     * Ranges are clipped at the end of the blob, and writes must not leave holes.
     */
    @Test
    void checksRanges() {
        for (int length : new int[] { 100, 10 * KB, MB }) {
            byte[] data = bytes(length);
            map.write(1L, 0, data);
            assertArrayEquals(Arrays.copyOfRange(data, length - 10, length), map.read(1L, length - 10, 100));
            assertEquals(0, map.read(1L, length, 10).length);
            assertEquals(0, map.read(1L, length + 5L, 10).length);
            assertThrows(IllegalArgumentException.class, () -> map.write(1L, length + 1L, new byte[1]));
        }
        assertThrows(NoSuchElementException.class, () -> map.read(2L, 0, 1));
        assertThrows(NoSuchElementException.class, () -> map.length(2L));
    }

    /**
     * Grows a blob by appending chunks with a commit after some of them, thus
     * moving it through all storage types. With a known final length, the final
     * type is used from the beginning.
     */
    @Test
    void appends() {
        for (long expectedLength : new long[] { 0, 3 * MB }) {
            byte[] data = bytes(3 * MB);
            for (int position = 0; position < data.length;) {
                int length = Math.min(data.length - position, position < 10 * KB ? 700 : 99_999);
                map.write(1L, position, Arrays.copyOfRange(data, position, position + length), expectedLength);
                position += length;
                assertEquals(position, map.length(1L));
                if (random.nextInt(5) == 0)
                    commitAndCheck();
            }
            commitAndCheck();
            assertArrayEquals(data, readAll(map, 1L));
            map.remove(1L);
        }
    }

    /**
     * Copying a blob of 8 MiB only adds a few blocks. Modifying the copy must not
     * change the original, and vice versa. The entries of the smaller blob are in
     * the same leaf, which then references the same blocks twice.
     */
    @Test
    void copiesShareDataUntilModified() {
        byte[] large = bytes(8 * MB);
        byte[] small = bytes(20 * KB);
        map.write(1L, 0, large);
        map.write(2L, 0, small);
        commitAndCheck();
        long before = referencedDataBlocks();

        map.copyFrom(map, 1L, 11L);
        map.copyFrom(map, 2L, 12L);
        assertEquals(before, referencedDataBlocks());

        byte[] patch = bytes(5000);
        map.write(11L, 3 * MB + 17, patch);
        map.write(2L, 100, patch);
        commitAndCheck();
        assertArrayEquals(large, readAll(map, 1L));
        assertArrayEquals(small, readAll(map, 12L));
        System.arraycopy(patch, 0, large, 3 * MB + 17, patch.length);
        System.arraycopy(patch, 0, small, 100, patch.length);
        assertArrayEquals(large, readAll(map, 11L));
        assertArrayEquals(small, readAll(map, 2L));
        // one external extent block and its data blocks, and the modified small blocks
        assertEquals(before + 1 + 512 + 2, referencedDataBlocks());

        map.remove(1L);
        map.remove(2L);
        commitAndCheck();
        assertArrayEquals(large, readAll(map, 11L));
    }

    /**
     * Modifies a blob while a snapshot shares the whole tree. The external extent
     * blocks have a single reference then, but are still used by the snapshot.
     */
    @Test
    void snapshotIsNotChanged() {
        byte[] original = bytes(5 * MB);
        map.write(1L, 0, original);
        takeSnapshot();

        byte[] patch = bytes(10);
        map.write(1L, MB, patch);
        map.write(1L, MB + 1, patch); // now modifies the copy made before
        map.write(1L, original.length, patch);
        commitAndCheck();
        assertArrayEquals(original, readAll(snapshot, 1L));
        assertEquals(original.length + patch.length, map.length(1L));
        assertArrayEquals(patch, map.read(1L, MB + 1, patch.length));
        assertArrayEquals(patch, map.read(1L, original.length, patch.length));
    }

    /**
     * Applies random operations and compares the result with a simple model,
     * including a snapshot which is replaced from time to time.
     */
    @Test
    void randomOperations() {
        randomOperations(60);
    }

    /** More iterations of {@link #randomOperations()}. */
    @Test
    @Tag("integration")
    void manyRandomOperations() {
        randomOperations(1000);
    }

    private void randomOperations(int count) {
        Map<Long, byte[]> model = new HashMap<>();
        Map<Long, byte[]> snapshotModel = new HashMap<>();
        for (int i = 0; i < count; i++) {
            long key = random.nextInt(6);
            byte[] existing = model.get(key);
            switch (random.nextInt(10)) {
                case 0 -> assertEquals(model.remove(key) != null, map.remove(key));
                case 1, 2 -> {
                    long target = random.nextInt(6);
                    if (existing != null) {
                        map.copyFrom(map, key, target);
                        model.put(target, existing);
                    }
                }
                case 3 -> {
                    snapshotModel = new HashMap<>(model);
                    // the reference of the snapshot is only counted by the commit
                    takeSnapshot();
                }
                case 4 -> commitAndCheck();
                default -> {
                    int length = existing == null ? 0 : existing.length;
                    int offset = random.nextInt(3) == 0 ? length : random.nextInt(length + 1);
                    byte[] data = bytes(random.nextInt(random.nextBoolean() ? 3 * KB : 400 * KB));
                    byte[] updated = Arrays.copyOf(existing == null ? new byte[0] : existing,
                            Math.max(length, offset + data.length));
                    System.arraycopy(data, 0, updated, offset, data.length);
                    map.write(key, offset, data);
                    model.put(key, updated);
                }
            }
            if (i % 10 == 0) {
                assertContent(model, map);
                assertContent(snapshotModel, snapshot);
            }
        }
        commitAndCheck();
        assertContent(model, map);
        assertContent(snapshotModel, snapshot);
    }

    private static void assertContent(Map<Long, byte[]> expected, BlobMap<Long> map) {
        var keys = new ArrayList<Long>();
        map.forEach(keys::add);
        assertEquals(expected.keySet().stream().sorted().toList(), keys);
        expected.forEach((key, data) -> assertArrayEquals(data, readAll(map, key)));
    }

    /** Objects are replaced as a whole, also by a smaller one. */
    @Test
    void storesObjects() {
        assertNull(map.read(1L, ContactProto.parser()));
        for (int length : new int[] { 10_000, 10 }) {
            var contact = ContactProto.newBuilder().setNotes("x".repeat(length)).build();
            map.write(1L, contact);
            commitAndCheck();
            assertEquals(contact, map.read(1L, ContactProto.parser()));
        }
    }

    /**
     * Parts are independent blobs. Copying and removing a key affects all of its
     * parts, but not those of neighboring keys.
     */
    @Test
    void parts() {
        byte[] large = bytes(MB);
        partMap.write(1L, 0, 0, new byte[] { 1 });
        partMap.write(2L, 0, 0, new byte[] { 2 });
        partMap.write(2L, 1, 0, large);
        partMap.write(2L, BlobPartMap.MAX_PART_NUMBER, 0, new byte[0]);
        partMap.write(3L, 5, 0, new byte[] { 3 });
        partMap.write(4L, 7, 0, new byte[] { 4 });
        assertThrows(IllegalArgumentException.class, () -> partMap.contains(1L, BlobPartMap.MAX_PART_NUMBER + 1));

        partMap.copyFrom(partMap, 2L, 4L);
        assertTrue(partMap.remove(2L));
        assertFalse(partMap.remove(2L));
        commitAndCheck();

        var keys = new ArrayList<Long>();
        partMap.forEach(keys::add);
        assertEquals(List.of(1L, 3L, 4L), keys);
        assertEquals(List.of(), partMap.parts(2L));
        assertEquals(List.of(5), partMap.parts(3L));
        assertEquals(List.of(0, 1, BlobPartMap.MAX_PART_NUMBER), partMap.parts(4L));
        assertArrayEquals(large, partMap.read(4L, 1, 0, large.length));
        assertThrows(NoSuchElementException.class, () -> partMap.copyFrom(partMap, 2L, 1L));
        assertArrayEquals(new byte[] { 1 }, partMap.read(1L, 0, 0, 10));
    }

    /**
     * Writes and replaces the object in part 0 next to a blob in part 1. Verifies
     * after reopening the file that the object is returned with its type and the
     * blob is unchanged, and that a missing object is reported as {@code null}.
     */
    @Test
    void typedParts() {
        var typedMap = new TypedBlobPartMap<>(storage, PART_CONFIG, ContactProto.parser());
        byte[] blob = bytes(MB);
        typedMap.write(1L, 1, 0, blob);
        assertFalse(typedMap.containsObject(1L));
        assertNull(typedMap.readObject(1L));
        ContactProto contact = null;
        for (String notes : List.of("a longer text", "short")) {
            contact = ContactProto.newBuilder().setNotes(notes).build();
            typedMap.writeObject(1L, contact);
        }
        partMap.setRootOffset(typedMap.rootOffset());
        commitAndCheck();

        typedMap = new TypedBlobPartMap<>(storage, PART_CONFIG, ContactProto.parser());
        typedMap.setRootOffset(partMap.rootOffset());
        assertTrue(typedMap.containsObject(1L));
        assertEquals(contact, typedMap.readObject(1L));
        assertEquals(List.of(0, 1), typedMap.parts(1L));
        assertArrayEquals(blob, typedMap.read(1L, 1, 0, blob.length));
    }
}
