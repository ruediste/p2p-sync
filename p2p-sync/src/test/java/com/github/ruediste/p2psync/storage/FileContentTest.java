package com.github.ruediste.p2psync.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage.RootRefHandle;

/**
 * Tests the content of the files in a {@link FileTree}, in particular sharing
 * it
 * with blobs. After each commit, the file is verified using
 * {@link StorageCheck}, which detects leaked blocks and wrong reference counts.
 */
class FileContentTest {
    private static final BlobPartMap.Config<Long> BLOBS = new BlobPartMap.Config<>(Area.META, KeyType.longs());
    private static final int KB = 1024;
    private static final int MB = 1024 * KB;
    private static final ShortGuid ROOT = FileTree.ROOT;
    private static final ShortGuid FILE = new ShortGuid(7, 2);
    private static final ShortGuid OTHER = new ShortGuid(7, 3);

    @TempDir
    Path tempDir;

    private final Random random = new Random(1);
    private String dbPath;
    private DataStorage storage;
    private List<RootRefHandle<?>> handles;
    private FileTree tree;
    /** An earlier version of {@link #tree}. */
    private FileTree snapshot;
    private BlobPartMap<Long> blobs;

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("files.db").toString();
        open();
        tree.create(ROOT, FILE, "file", false, false, 1);
        tree.create(ROOT, OTHER, "other", false, false, 1);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    private static List<RootRefHandle<?>> handles(DataStorage storage) {
        return List.of(storage.getRootRefHandle(1, FileTree.CONFIG.blockType),
                storage.getRootRefHandle(2, FileTree.CONFIG.blockType), storage.getRootRefHandle(3, BLOBS.blockType));
    }

    private void open() {
        storage = new DataStorage();
        handles = handles(storage);
        storage.open(dbPath);
        tree = new FileTree(storage, handles.get(0).blockOffset);
        snapshot = new FileTree(storage, handles.get(1).blockOffset);
        blobs = new BlobPartMap<>(storage, BLOBS);
        blobs.setRootOffset(handles.get(2).blockOffset);
    }

    /** @return the number of data blocks in use */
    private long commitAndCheck() {
        handles.get(0).blockOffset = tree.getRootOffset();
        handles.get(1).blockOffset = snapshot.getRootOffset();
        handles.get(2).blockOffset = blobs.rootOffset();
        storage.commit();
        storage.close();
        var checked = new DataStorage();
        handles(checked);
        var report = StorageCheck.check(checked, dbPath);
        assertTrue(report.isOk(), () -> String.join("\n", report.errors));
        open();
        return report.stats.get(Area.DATA).allocatedBlocks();
    }

    private byte[] bytes(int length) {
        byte[] result = new byte[length];
        random.nextBytes(result);
        return result;
    }

    private static byte[] replace(byte[] content, int offset, byte[] data) {
        byte[] result = Arrays.copyOf(content, Math.max(content.length, offset + data.length));
        System.arraycopy(data, 0, result, offset, data.length);
        return result;
    }

    /**
     * Makes random writes, copies from blobs of all types, and truncations, at
     * offsets which are not aligned to blocks. After each one, the content is
     * compared to an array to which the same change was made. Regularly keeps the
     * current version as snapshot, which must not be affected by later changes.
     */
    @Test
    void randomChanges() {
        int[] blobSizes = { 1000, 5000, 300 * KB, 5 * MB + 123 };
        byte[][] blobData = new byte[blobSizes.length][];
        for (int i = 0; i < blobSizes.length; i++) {
            blobData[i] = bytes(blobSizes[i]);
            blobs.write((long) i, 1, 0, blobData[i]);
        }
        byte[] expected = new byte[0];
        byte[] expectedSnapshot = null;
        for (int step = 0; step < 400; step++) {
            int offset = random.nextInt(6 * MB);
            // half of the changes are close to each other
            if (random.nextBoolean())
                offset %= 40 * KB;
            int action = random.nextInt(10);
            if (action < 5) {
                byte[] data = bytes(1 + random.nextInt(random.nextBoolean() ? 100 : 200 * KB));
                tree.write(FILE, offset, data);
                expected = replace(expected, offset, data);
            } else if (action < 9) {
                int blob = random.nextInt(blobSizes.length);
                int start = random.nextInt(blobSizes[blob]);
                int length = random.nextInt(blobSizes[blob] - start + 1);
                tree.copyFrom(blobs, (long) blob, 1, start, length, FILE, offset);
                if (length > 0)
                    expected = replace(expected, offset, Arrays.copyOfRange(blobData[blob], start, start + length));
            } else {
                tree.truncate(FILE, offset);
                expected = Arrays.copyOf(expected, offset);
            }
            int current = step;
            assertArrayEquals(expected, tree.read(FILE), () -> "step " + current);
            int from = random.nextInt(expected.length + 1);
            int length = random.nextInt(100 * KB);
            assertArrayEquals(Arrays.copyOfRange(expected, from, Math.min(expected.length, from + length)),
                    tree.read(FILE, from, length));
            if (step % 80 == 79) {
                if (expectedSnapshot != null)
                    assertArrayEquals(expectedSnapshot, snapshot.read(FILE));
                snapshot.setRootOffset(tree.getRootOffset());
                expectedSnapshot = expected;
            }
            if (step % 40 == 39)
                commitAndCheck();
        }
        // the content of the blobs has not been changed either
        for (int i = 0; i < blobSizes.length; i++)
            assertArrayEquals(blobData[i], blobs.read((long) i, 1, 0, blobSizes[i]));
        tree.delete(FILE, 2);
        blobs.remove(3L);
        commitAndCheck();
        assertArrayEquals(expectedSnapshot, snapshot.read(FILE));
    }

    /**
     * Copies a large blob to two files at different offsets. The number of data
     * blocks in use shows that the data is not duplicated. Then removes the blob
     * and one
     * of the files: the other one has to remain intact.
     */
    @Test
    void sharesDataWithBlobs() {
        byte[] data = bytes(20 * MB);
        blobs.write(1L, 1, 0, data);
        long blocks = commitAndCheck();

        tree.copyFrom(blobs, 1L, 1, 0, data.length, FILE, 0);
        tree.copyFrom(blobs, 1L, 1, 0, data.length, OTHER, 1234567);
        assertEquals(blocks, commitAndCheck());
        assertArrayEquals(data, tree.read(FILE));

        blobs.remove(1L);
        commitAndCheck();
        tree.write(FILE, 3 * MB + 7, new byte[] { 1, 2, 3 });
        tree.delete(FILE, 2);
        commitAndCheck();
        assertArrayEquals(data, tree.read(OTHER, 1234567, data.length));
        assertArrayEquals(new byte[1234567], tree.read(OTHER, 0, 1234567));
    }

    /**
     * Extends a file to a large size, which must neither need space nor time.
     * Shortening and extending it again must not bring back the previous content.
     */
    @Test
    void holes() throws Exception {
        commitAndCheck();
        long size = Files.size(Path.of(dbPath));
        long large = 1L << 50;
        tree.write(FILE, large, new byte[] { 5 });
        assertEquals(large + 1, tree.get(FILE).size());
        assertArrayEquals(new byte[] { 0, 0, 5 }, tree.read(FILE, large - 2, 10));
        tree.write(FILE, 0, new byte[] { 1, 2, 3 });
        tree.truncate(FILE, 1);
        tree.truncate(FILE, 4);
        assertArrayEquals(new byte[] { 1, 0, 0, 0 }, tree.read(FILE));
        commitAndCheck();
        assertEquals(size, Files.size(Path.of(dbPath)));
    }

    /** Rejects ranges outside of the blob before changing the file. */
    @Test
    void rejectsInvalidRanges() {
        blobs.write(1L, 1, 0, bytes(100));
        assertThrows(IllegalArgumentException.class, () -> tree.copyFrom(blobs, 1L, 1, 50, 51, FILE, 0));
        assertThrows(IllegalArgumentException.class, () -> tree.copyFrom(blobs, 1L, 1, -1, 10, FILE, 0));
        assertThrows(IllegalArgumentException.class, () -> tree.write(FILE, -1, new byte[1]));
        assertThrows(IllegalArgumentException.class, () -> tree.write(FILE, Long.MAX_VALUE, new byte[1]));
        assertEquals(0, tree.get(FILE).size());
    }
}
