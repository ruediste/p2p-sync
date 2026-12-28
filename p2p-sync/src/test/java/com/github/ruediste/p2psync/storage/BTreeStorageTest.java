package com.github.ruediste.p2psync.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.storage.DataStorage.Area;

class BTreeStorageTest {
    private static final Area AREA = Area.META;

    /** Verifies allocator trees remain reachable without owning counted blocks. */
    @Test
    void allocatorTreesAreExclusive() throws java.io.IOException {
        var path = java.nio.file.Files.createTempFile("exclusive-trees", ".dat");
        try (var storage = new DataStorage()) {
            storage.open(path.toString());
            for (int transaction = 0; transaction < 4; transaction++) {
                storage.commit();
                for (var tree : storage.freeSpaceTrees.values())
                    tree.collectBlocks(offset -> assertEquals(0, storage.getRefPersistedCount(offset)));
                storage.refCountTree.collectBlocks(offset -> assertEquals(0, storage.getRefPersistedCount(offset)));
            }
            storage.close();
            storage.open(path.toString());
            for (var tree : storage.freeSpaceTrees.values())
                tree.collectBlocks(offset -> assertEquals(0, storage.getRefPersistedCount(offset)));
            storage.refCountTree.collectBlocks(offset -> assertEquals(0, storage.getRefPersistedCount(offset)));
        } finally {
            java.nio.file.Files.deleteIfExists(path);
        }
    }

    /**
     * Frees many blocks in a single transaction, so the ref count and free space
     * trees shrink and grow by whole levels while committing. The file must be
     * consistent after this and the following commits.
     */
    @Test
    @Tag("integration")
    void freeingManyBlocksKeepsFileConsistent(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        String path = tempDir.resolve("many-blocks.db").toString();
        var config = BTreeConfig.create(AREA, BTreeConfig.KeyType.longs(),
                BTreeConfig.ValueType.blockRef(DataStorage.BYTE_ARRAY_BLOCK_TYPE));
        int count = 5000;
        for (int transaction = 0; transaction < 5; transaction++) {
            try (var storage = new DataStorage()) {
                var root = storage.getRootRefHandle(1, config.blockType);
                storage.open(path);
                var tree = new BTree<>(storage, config, root.blockOffset);
                for (long i = 0; i < count && transaction < 2; i++) {
                    if (transaction == 0)
                        tree.put(i, storage.writeNewBlock(new DataStorage.ByteArrayBlock(new byte[1]), true));
                    else
                        tree.remove(i);
                }
                root.blockOffset = tree.rootOffset;
                storage.commit();
            }
            var checked = new DataStorage();
            checked.getRootRefHandle(1, config.blockType);
            assertEquals(List.of(), StorageCheck.check(checked, path).errors);
        }
    }

    /**
     * Verifies the byte-array value adapter serializes only the value and
     * round-trips it unchanged.
     */
    @Test
    void valueTypeRoundTripsBytes() {
        var type = BTreeConfig.BYTE_ARRAY_VALUE_TYPE;
        byte[] value = type.deserialize(key(1), type.serialize(key(1), key(257)));
        assertArrayEquals(key(257), value);
    }

    /**
     * Verifies fixed-size byte keys round-trip and reject an invalid serialized
     * size.
     */
    @Test
    void byteKeySerializerEnforcesFixedSize() {
        var serializer = BTreeConfig.KeyType.bytes(2);
        assertArrayEquals(key(257), serializer.deserialize(serializer.serialize(key(257))));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> serializer.serialize(new byte[1]));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> serializer.deserialize(java.nio.ByteBuffer.allocate(3)));
    }

    private static class MemoryStorage implements BTree.Storage {
        final Map<Long, byte[]> blocks = new HashMap<>();
        final Map<Long, Integer> references = new HashMap<>();
        final Set<Long> modified = new HashSet<>();
        BlockType<BTree.NodeBlock> nodeType;
        long nextOffset = 1;

        @Override
        public int blockSize(Area area) {
            return 64;
        }

        @Override
        public BTree.NodeBlock readBlock(long blockOffset, BlockType<BTree.NodeBlock> type) {
            nodeType = type;
            return new BTree.NodeBlock(java.util.Objects.requireNonNull(blocks.get(blockOffset)), type);
        }

        public boolean isBlockModified(long blockOffset) {
            return modified.contains(blockOffset);
        }

        public long refCount(long blockOffset) {
            return references.getOrDefault(blockOffset, 0);
        }

        public void writeBlock(long blockOffset, BTree.NodeBlock data, RefMode mode) {
            assertFalse(data.getBlockType().exclusive);
            assertTrue(modified.contains(blockOffset));
            byte[] previousData = blocks.get(blockOffset);
            updateChildReferences(data, 1);
            blocks.put(blockOffset, data.data.clone());
            updateChildReferences(blockOffset, previousData, -1);
        }

        @Override
        public long writeNewBlock(BTree.NodeBlock data) {
            assertFalse(data.getBlockType().exclusive);
            assertEquals(blockSize(data.getBlockType().area), data.data.length);
            nodeType = data.getBlockType();
            long offset = nextOffset++;
            blocks.put(offset, data.data.clone());
            references.put(offset, 1);
            modified.add(offset);
            updateChildReferences(data, 1);
            unclaimed.add(offset);
            return offset;
        }

        public void finishMutation() {
        }

        @Override
        public RefMode childRefMode(long blockOffset, RefMode mode) {
            return mode == RefMode.TRANSFER && refCount(blockOffset) > 1 ? RefMode.RETAIN : mode;
        }

        @Override
        public long replaceBlock(long blockOffset, BTree.NodeBlock data, RefMode mode) {
            if (mode != RefMode.RETAIN && isBlockModified(blockOffset) && refCount(blockOffset) <= 1) {
                writeBlock(blockOffset, data, mode);
                return blockOffset;
            }
            return writeNewBlock(data);
        }

        @Override
        public <T> T mutate(java.util.function.Supplier<T> mutation) {
            T result = mutation.get();
            finishMutation();
            return result;
        }

        final Set<Long> unclaimed = new HashSet<>();

        private void retain(long blockOffset) {
            if (blockOffset != 0) {
                Integer current = references.get(blockOffset);
                if (current == null)
                    throw new IllegalStateException("Increment of unreferenced block " + blockOffset
                            + "; allocated=" + blocks.containsKey(blockOffset));
                references.put(blockOffset, current + 1);
            }
        }

        private void release(long blockOffset) {
            if (blockOffset == 0)
                return;
            int remaining = references.get(blockOffset) - 1;
            assertTrue(remaining >= 0);
            references.put(blockOffset, remaining);
            if (remaining == 0) {
                updateChildReferences(blockOffset, blocks.get(blockOffset), -1);
                blocks.remove(blockOffset);
                references.remove(blockOffset);
                modified.remove(blockOffset);
                unclaimed.remove(blockOffset);
            }
        }

        void publishRoot(long oldOffset, long newOffset) {
            if (oldOffset == newOffset)
                return;
            if (newOffset != 0 && !unclaimed.remove(newOffset))
                retain(newOffset);
            unclaimed.remove(oldOffset);
            release(oldOffset);
        }

        void retainRoot(long blockOffset) {
            retain(blockOffset);
        }

        void releaseRoot(long blockOffset) {
            release(blockOffset);
        }

        private void updateChildReferences(long blockOffset, byte[] data, int referenceChange) {
            if (data == null)
                return;
            updateChildReferences(new BTree.NodeBlock(data, nodeType), referenceChange);
        }

        private void updateChildReferences(BTree.NodeBlock block, int referenceChange) {
            for (var reference : nodeType.getReferencedBlocks(block, null)) {
                if (referenceChange > 0)
                    retain(reference.blockOffset());
                else
                    release(reference.blockOffset());
                if (referenceChange > 0 && unclaimed.remove(reference.blockOffset()))
                    release(reference.blockOffset());
            }
        }

        @Override
        public boolean prepareFreeSpace(Area area, int blockCount) {
            return true;
        }
    }

    private static byte[] key(int value) {
        return new byte[] { (byte) (value >>> 8), (byte) value };
    }

    /**
     * Verifies SHARE copies a modified path and preserves the independent source.
     */
    @Test
    void sharePreservesTransactionLocalSource() {
        var storage = new MemoryStorage();
        var tree = new BTree<>(storage, AREA, BTreeConfig.KeyType.bytes(2), BTreeConfig.BYTE_ARRAY_VALUE_TYPE);
        for (int index = 0; index < 100; index++)
            put(storage, tree, key(index), key(index));
        long source = tree.rootOffset;
        var snapshot = new BTree<>(storage, AREA, BTreeConfig.KeyType.bytes(2), BTreeConfig.BYTE_ARRAY_VALUE_TYPE,
                source);

        tree.put(key(50), key(500), RefMode.RETAIN);
        storage.publishRoot(0, tree.rootOffset);

        assertNotEquals(source, tree.rootOffset);
        assertArrayEquals(key(50), snapshot.get(key(50)));
        assertArrayEquals(key(500), tree.get(key(50)));
        storage.releaseRoot(source);
        storage.releaseRoot(tree.rootOffset);
        assertTrue(storage.blocks.isEmpty());
    }

    /** Verifies TRANSFER switches to SHARE below a multiply owned modified root. */
    @Test
    void transferPreservesSharedTransactionLocalRoot() {
        var storage = new MemoryStorage();
        var tree = new BTree<>(storage, AREA, BTreeConfig.KeyType.bytes(2), BTreeConfig.BYTE_ARRAY_VALUE_TYPE);
        for (int index = 0; index < 100; index++)
            put(storage, tree, key(index), key(index));
        long source = tree.rootOffset;
        storage.retainRoot(source);
        var snapshot = new BTree<>(storage, AREA, BTreeConfig.KeyType.bytes(2), BTreeConfig.BYTE_ARRAY_VALUE_TYPE,
                source);

        put(storage, tree, key(50), key(500));

        assertNotEquals(source, tree.rootOffset);
        assertArrayEquals(key(50), snapshot.get(key(50)));
        assertArrayEquals(key(500), tree.get(key(50)));
        storage.releaseRoot(source);
        storage.releaseRoot(tree.rootOffset);
        assertTrue(storage.blocks.isEmpty());
    }

    /**
     * Splits, copies, empties and collapses an exclusive tree over several
     * transactions, holding its root via a root reference handle. Small META
     * blocks force leaf and internal node splits. Verifies with the storage check
     * that every replaced or removed node is freed exactly once: no space is
     * leaked or used twice, and no exclusive node has a stored reference count.
     */
    @Test
    void exclusiveMutationsFreeEveryNodeExactlyOnce() throws java.io.IOException {
        var path = java.nio.file.Files.createTempFile("exclusive-mutations", ".dat");
        try {
            var config = new BTreeConfig<>(AREA, BTreeConfig.KeyType.bytes(2), BTreeConfig.BYTE_ARRAY_VALUE_TYPE,
                    true);
            var storage = new DataStorage();
            var handle = storage.getRootRefHandle(1, config.blockType);
            storage.format(path.toString(), 64 * 1024, 512 * 1024, 64 * 1024, 512, 256, 512);
            var tree = new BTree<>(storage, config, 0);
            int count = 1000;
            for (int index = 0; index < count; index++) {
                tree.put(key(index), key(index));
                if (index % 97 == 0) {
                    handle.blockOffset = tree.rootOffset;
                    storage.commit();
                }
            }
            handle.blockOffset = tree.rootOffset;
            storage.commit();
            for (int index = 0; index < count; index++) {
                assertArrayEquals(key(index), tree.get(key(index)));
                assertFalse(tree.remove(key(count + 1)));
                assertTrue(tree.remove(key(index)));
                if (index % 89 == 0) {
                    handle.blockOffset = tree.rootOffset;
                    storage.commit();
                }
            }
            assertEquals(0, tree.rootOffset);
            handle.blockOffset = 0;
            storage.commit();

            var report = StorageCheck.check(storage, path.toString());
            assertTrue(report.isOk(), () -> report.errors.toString());
        } finally {
            java.nio.file.Files.deleteIfExists(path);
        }
    }

    private static void put(MemoryStorage storage, BTree<byte[], byte[]> tree, byte[] key, byte[] value) {
        long oldRoot = tree.rootOffset;
        tree.put(key, value);
        storage.publishRoot(oldRoot, tree.rootOffset);
    }

    private static boolean remove(MemoryStorage storage, BTree<byte[], byte[]> tree, byte[] key) {
        long oldRoot = tree.rootOffset;
        boolean result = tree.remove(key);
        storage.publishRoot(oldRoot, tree.rootOffset);
        return result;
    }

    /**
     * Replaces and removes an entry while its leaf is still transaction-modified.
     * The leaf should be reused, absent-key removal should do nothing, and the
     * final removal should reclaim the empty leaf.
     */
    @Test
    void modifiedLeafIsReusedAndReclaimedWhenEmpty() {
        MemoryStorage storage = new MemoryStorage();
        BTree<byte[], byte[]> tree = new BTree<>(storage, AREA, BTreeConfig.KeyType.bytes(2),
                BTreeConfig.BYTE_ARRAY_VALUE_TYPE);
        put(storage, tree, key(1), new byte[] { 10 });
        long root = tree.rootOffset;
        put(storage, tree, key(1), new byte[] { 20 });
        assertEquals(root, tree.rootOffset);
        assertFalse(remove(storage, tree, key(2)));
        assertTrue(remove(storage, tree, key(1)));
        assertTrue(storage.blocks.isEmpty());
    }

    /**
     * Keeps a snapshot root while mutating and deleting the live tree.
     * Copy-on-write
     * must preserve the snapshot, and recursively releasing its final reference
     * must reclaim every remaining node and leaf block.
     */
    @Test
    void copiedPathsPreserveSnapshotsAndRecursivelyReleaseAllBlocks() {
        MemoryStorage storage = new MemoryStorage();
        BTree<byte[], byte[]> tree = new BTree<>(storage, AREA, BTreeConfig.KeyType.bytes(2),
                BTreeConfig.BYTE_ARRAY_VALUE_TYPE);
        for (int index = 0; index < 100; index++)
            put(storage, tree, key(index), key(index));
        long oldRoot = tree.rootOffset;
        storage.retainRoot(oldRoot);
        storage.modified.clear();
        BTree<byte[], byte[]> snapshot = new BTree<>(storage, AREA, BTreeConfig.KeyType.bytes(2),
                BTreeConfig.BYTE_ARRAY_VALUE_TYPE,
                oldRoot);

        put(storage, tree, key(50), new byte[] { 42 });
        assertNotEquals(oldRoot, tree.rootOffset);
        assertArrayEquals(key(50), snapshot.get(key(50)));
        assertArrayEquals(new byte[] { 42 }, tree.get(key(50)));
        for (int index = 0; index < 100; index++)
            assertTrue(remove(storage, tree, key(index)));
        assertEquals(0, tree.rootOffset);
        for (int index = 0; index < 100; index++)
            assertArrayEquals(key(index), snapshot.get(key(index)));

        storage.releaseRoot(oldRoot);
        assertTrue(storage.blocks.isEmpty());
        assertTrue(storage.references.isEmpty());
    }

    /**
     * Applies deterministic random inserts and removals across simulated
     * transaction
     * boundaries. After every operation, iteration and values must match a
     * sorted-map
     * model; releasing the final root must leave no allocated blocks behind.
     */
    @Test
    void mixedMutationsAcrossTransactionsMatchSortedMapWithoutLeaks() {
        MemoryStorage storage = new MemoryStorage();
        BTree<byte[], byte[]> tree = new BTree<>(storage, AREA, BTreeConfig.KeyType.bytes(2),
                BTreeConfig.BYTE_ARRAY_VALUE_TYPE);
        Map<Integer, byte[]> expected = new TreeMap<>();
        Random random = new Random(42);
        for (int iteration = 0; iteration < 1000; iteration++) {
            if (iteration % 17 == 0)
                storage.modified.clear();
            int entryKey = random.nextInt(100);
            if (random.nextBoolean()) {
                byte[] value = key(iteration);
                put(storage, tree, key(entryKey), value);
                expected.put(entryKey, value);
            } else {
                assertEquals(expected.remove(entryKey) != null, remove(storage, tree, key(entryKey)));
            }
            List<Integer> actualKeys = new ArrayList<>();
            tree.forEach((entry, value) -> {
                int actualKey = (entry[0] & 255) * 256 + (entry[1] & 255);
                actualKeys.add(actualKey);
                assertArrayEquals(expected.get(actualKey), value);
            });
            assertEquals(new ArrayList<>(expected.keySet()), actualKeys);
        }
        if (tree.rootOffset != 0)
            storage.releaseRoot(tree.rootOffset);
        assertTrue(storage.blocks.isEmpty());
    }
}