package com.github.ruediste.p2psync.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.StorageCheck.BlockKind;

class BlobTreeTest {
    private static final int HANDLE_ID = 1;

    @TempDir
    Path tempDir;

    private Path file;
    private DataStorage storage;
    private DataStorage.RootRefHandle<BTree.NodeBlock> handle;
    private BlobTree blobs;

    @BeforeEach
    void setUp() {
        file = tempDir.resolve("blobs.db");
        open(true);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    private void open(boolean format) {
        storage = new DataStorage();
        handle = storage.getRootRefHandle(HANDLE_ID, Area.META, BlobTree.BLOCK_TYPE);
        if (format)
            storage.format(file.toString());
        else
            storage.open(file.toString());
        blobs = new BlobTree(storage, handle.blockOffset);
    }

    private void commit() {
        handle.blockOffset = blobs.rootOffset();
        storage.commit();
    }

    private StorageCheck.Report closeAndCheck() {
        storage.close();
        var checkStorage = new DataStorage();
        checkStorage.getRootRefHandle(HANDLE_ID, Area.META, BlobTree.BLOCK_TYPE);
        return StorageCheck.check(checkStorage, file.toString());
    }

    private static byte[] key(int seed) {
        byte[] key = new byte[BlobTree.KEY_SIZE];
        key[0] = (byte) seed;
        return key;
    }

    private static byte[] randomBytes(int length, long seed) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    /**
     * Stores blobs that are empty, shorter than, exactly as long as and longer than
     * the payload of one DATA block, and verifies that every blob is read back
     * unchanged, that absent keys are reported as such and that the keys are
     * listed in ascending order without reading any blob.
     */
    @Test
    void blobsOfAnySizeAreReadBack() {
        int chunk = storage.blockSize(Area.DATA);
        int[] sizes = { 0, 1, chunk - 13, chunk, chunk + 1, 5 * chunk + 17 };
        assertTrue(blobs.isEmpty());
        for (int i = sizes.length - 1; i >= 0; i--)
            blobs.put(key(i), randomBytes(sizes[i], i));
        assertFalse(blobs.isEmpty());

        for (int i = 0; i < sizes.length; i++) {
            assertTrue(blobs.contains(key(i)));
            assertArrayEquals(randomBytes(sizes[i], i), blobs.get(key(i)).orElseThrow());
        }
        assertFalse(blobs.contains(key(99)));
        assertTrue(blobs.get(key(99)).isEmpty());

        var keys = new ArrayList<byte[]>();
        blobs.keys().forEach(keys::add);
        assertEquals(sizes.length, keys.size());
        for (int i = 0; i < keys.size(); i++)
            assertArrayEquals(key(i), keys.get(i));
    }

    /**
     * Replaces a multi-block blob by a short one and removes the rest, committing
     * after every step. The storage check is clean at the end and no DATA block is
     * left, which shows that the chain of a replaced or removed blob is released
     * together with its entry.
     */
    @Test
    void replacingAndRemovingReleasesTheBlocks() {
        int chunk = storage.blockSize(Area.DATA);
        blobs.put(key(1), randomBytes(4 * chunk, 1));
        blobs.put(key(2), randomBytes(3 * chunk, 2));
        commit();

        blobs.put(key(1), randomBytes(10, 3));
        commit();
        assertArrayEquals(randomBytes(10, 3), blobs.get(key(1)).orElseThrow());

        assertTrue(blobs.remove(key(1)));
        assertFalse(blobs.remove(key(1)));
        assertTrue(blobs.remove(key(2)));
        commit();
        assertTrue(blobs.isEmpty());

        var report = closeAndCheck();
        assertTrue(report.isOk(), () -> String.join("\n", report.errors));
        assertEquals(0, report.stats.get(Area.DATA).blocks(BlockKind.REFERENCED));
        assertEquals(0, report.stats.get(Area.DATA).blocks(BlockKind.UNREFERENCED));
        assertEquals(0, report.stats.get(Area.META).blocks(BlockKind.UNREFERENCED));
    }

    /**
     * Commits blobs, closes and reopens the file and verifies that they are read
     * back from the stored root, and that the storage check sees every chain as
     * referenced by its entry.
     */
    @Test
    void blobsSurviveReopen() {
        int chunk = storage.blockSize(Area.DATA);
        blobs.put(key(1), randomBytes(2 * chunk + 5, 1));
        blobs.put(key(2), new byte[0]);
        commit();
        storage.close();

        open(false);
        assertArrayEquals(randomBytes(2 * chunk + 5, 1), blobs.get(key(1)).orElseThrow());
        assertArrayEquals(new byte[0], blobs.get(key(2)).orElseThrow());

        var report = closeAndCheck();
        assertTrue(report.isOk(), () -> String.join("\n", report.errors));
        assertEquals(0, report.stats.get(Area.DATA).blocks(BlockKind.UNREFERENCED));
        assertTrue(report.stats.get(Area.DATA).blocks(BlockKind.REFERENCED) > 0);
    }

    /**
     * Reads a chain with a wrong announced length. A length that is too long or
     * too short must be rejected instead of returning truncated or padded data.
     */
    @Test
    void chainWithWrongLengthIsRejected() {
        int chunk = storage.blockSize(Area.DATA);
        byte[] data = randomBytes(2 * chunk, 1);
        long head = BlockChain.write(storage, data);

        assertArrayEquals(data, BlockChain.read(storage, head, data.length));
        assertThrows(IllegalStateException.class, () -> BlockChain.read(storage, head, data.length + 1));
        assertThrows(IllegalStateException.class, () -> BlockChain.read(storage, head, data.length - 1));
        assertEquals(0, BlockChain.write(storage, new byte[0]));
        assertArrayEquals(new byte[0], BlockChain.read(storage, 0, 0));
    }
}
