package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.BiConsumer;

import com.github.ruediste.p2psync.storage.BlockType.BlockInstance;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;

/**
 * Service for managing B-Trees within the data storage system. The tree
 * follows the B-Tree implementation of BTRFS.
 *
 * <p/>
 * A tree is a copy-on-write B+ tree with variable sized values. Keys have a
 * fixed serialized size per tree. Internal nodes only store keys and child
 * pointers,
 * leaves
 * store the actual key/value pairs. All keys of a node are sorted in ascending
 * (unsigned lexicographic serialized-byte) order and each child pointer holds
 * the smallest key
 * reachable in the child's subtree.
 *
 * <p/>
 * Modifications copy existing tree blocks, but may overwrite blocks modified in
 * the current transaction. Blocks are managed through {@link Storage}.
 * A {@link BTree} therefore references the root of a
 * particular version of the tree; the caller is responsible for persisting the
 * root offset. Entries declare their outgoing block references through their
 * {@link BlockType}; those references are owned by the leaf blocks.
 */
public class BTree<K, V> implements Iterable<BTree.Entry<K, V>> {

    static final int HEADER_SIZE = 5; // nritems (4) + level (1)
    private static final int NODE_PTR_EXTRA = 8; // blockptr (8)

    /** Largest value that fits into a leaf block next to one item. */
    static int maxLeafValueSize(int blockSize, int keySize) {
        return blockSize - HEADER_SIZE - keySize - 2 * Integer.BYTES;
    }

    private final Storage storage;
    private final KeyType<K> keyType;
    private final ValueType<? super K, V> valueType;
    public final int keySize;
    public long rootOffset;
    private final RefMode defaultRefMode;

    public final BlockType<NodeBlock> blockType;

    public static final ValueType<Object, byte[]> BYTE_ARRAY_VALUE_TYPE = valueType(BlockType.BYTES);

    public interface ValueType<K, V> {
        ByteBuffer serialize(K key, V value);

        V deserialize(K key, ByteBuffer buffer);

        List<BlockRef> getReferencedBlocks(K key, V value, DataStorage storage);
    }

    public static <V> ValueType<Object, V> valueType(BlockType<V> blockType) {
        return new ValueType<>() {
            @Override
            public ByteBuffer serialize(Object key, V value) {
                return blockType.serialize(value);
            }

            @Override
            public V deserialize(Object key, ByteBuffer buffer) {
                return blockType.deserialize(buffer);
            }

            @Override
            public List<BlockRef> getReferencedBlocks(Object key, V value, DataStorage storage) {
                return blockType.getReferencedBlocks(value, storage);
            }
        };
    }

    public interface KeyType<T> extends BinarySerializer<T> {
        int keySize();

        static KeyType<byte[]> bytes(int size) {
            if (size <= 0)
                throw new IllegalArgumentException("Key size must be positive");
            return new ByteArrayKeySerializer(size);
        }

        static KeyType<Long> longs() {
            return new LongKeySerializer();
        }
    }

    private record LongKeySerializer() implements KeyType<Long> {
        @Override
        public int keySize() {
            return Long.BYTES;
        }

        @Override
        public ByteBuffer serialize(Long value) {
            ByteBuffer buffer = ByteBuffer.allocate(Long.BYTES);
            buffer.putLong(value);
            buffer.flip();
            return buffer;
        }

        @Override
        public Long deserialize(ByteBuffer buffer) {
            if (buffer.remaining() != Long.BYTES)
                throw new IllegalArgumentException("Expected " + Long.BYTES + " key bytes, got " + buffer.remaining());
            return buffer.getLong();
        }
    }

    private record ByteArrayKeySerializer(int keySize) implements KeyType<byte[]> {
        @Override
        public ByteBuffer serialize(byte[] value) {
            if (value.length != keySize)
                throw new IllegalArgumentException("Expected " + keySize + " key bytes, got " + value.length);
            return ByteBuffer.wrap(value);
        }

        @Override
        public byte[] deserialize(ByteBuffer buffer) {
            if (buffer.remaining() != keySize)
                throw new IllegalArgumentException("Expected " + keySize + " key bytes, got " + buffer.remaining());
            byte[] result = new byte[keySize];
            buffer.get(result);
            return result;
        }
    }

    public static final class NodeBlock implements BlockInstance<NodeBlock> {
        final byte[] data;
        private final BlockType<NodeBlock> type;

        NodeBlock(byte[] data, BlockType<NodeBlock> type) {
            this.data = data.clone();
            this.type = type;
        }

        @Override
        public BlockType<NodeBlock> getBlockType() {
            return type;
        }
    }

    /**
     * @param usedBytes bytes occupied by header, items and (for leaves) values
     */
    record NodeInfo(int level, int itemCount, long usedBytes) {
    }

    /** Node block type, identifiable so tools can inspect tree structure. */
    abstract static class NodeBlockType extends BlockType<NodeBlock> {
        final int keySize;

        NodeBlockType(int keySize) {
            this.keySize = keySize;
        }

        NodeInfo nodeInfo(byte[] data) {
            ByteBuffer buffer = BTree.wrap(data);
            int itemCount = buffer.getInt(0);
            int level = level(data);
            long used = HEADER_SIZE;
            if (level == 0) {
                for (int index = 0; index < itemCount; index++)
                    used += keySize + 8 + buffer.getInt(HEADER_SIZE + index * (keySize + 8) + keySize + 4);
            } else
                used += (long) itemCount * (keySize + NODE_PTR_EXTRA);
            return new NodeInfo(level, itemCount, used);
        }
    }

    public static <K, V> BlockType<NodeBlock> blockType(KeyType<K> keySerializer,
            DataStorage.Area area, ValueType<? super K, V> valueType) {
        int keySize = keySerializer.keySize();
        return new NodeBlockType(keySize) {
            @Override
            public List<BlockRef> getReferencedBlocks(NodeBlock value, DataStorage storage) {
                if (value.data.length < HEADER_SIZE)
                    throw new IllegalArgumentException("B-tree block is shorter than its header");
                ByteBuffer buffer = BTree.wrap(value.data);
                int itemCount = buffer.getInt();
                int level = Byte.toUnsignedInt(buffer.get());
                if (itemCount < 0)
                    throw new IllegalArgumentException("Negative B-tree item count");
                if (level == 0) {
                    int itemSize = keySize + 8;
                    if (HEADER_SIZE + (long) itemCount * itemSize > value.data.length)
                        throw new IllegalArgumentException("B-tree leaf items exceed block size");
                    List<BlockRef> references = new ArrayList<>();
                    for (int index = 0; index < itemCount; index++) {
                        int itemOffset = HEADER_SIZE + index * itemSize;
                        int dataOffset = buffer.getInt(itemOffset + keySize);
                        int dataSize = buffer.getInt(itemOffset + keySize + 4);
                        K itemKey = keySerializer.deserialize(ByteBuffer.wrap(value.data, itemOffset, keySize).slice());
                        V itemValue = valueType
                                .deserialize(itemKey, ByteBuffer.wrap(value.data, dataOffset, dataSize).slice());
                        references.addAll(valueType.getReferencedBlocks(itemKey, itemValue, storage));
                    }
                    return references;
                }
                int pointerSize = keySize + NODE_PTR_EXTRA;
                if (HEADER_SIZE + (long) itemCount * pointerSize > value.data.length)
                    throw new IllegalArgumentException("B-tree node pointers exceed block size");
                List<BlockRef> references = new ArrayList<>(itemCount);
                for (int index = 0; index < itemCount; index++) {
                    int offset = HEADER_SIZE + index * pointerSize + keySize;
                    long childOffset = buffer.getLong(offset);
                    if (childOffset != 0)
                        references.add(new BlockRef(childOffset, area, this));
                }
                return references;
            }

            @Override
            public ByteBuffer serialize(NodeBlock value) {
                return ByteBuffer.wrap(value.data);
            }

            @Override
            public NodeBlock deserialize(ByteBuffer buffer) {
                byte[] data = new byte[buffer.remaining()];
                buffer.get(data);
                return new NodeBlock(data, this);
            }

        };
    }

    public interface Storage {
        int blockSize();

        DataStorage.Area area();

        NodeBlock readBlock(long blockOffset, BlockType<NodeBlock> type);

        /** Replace a block according to its transaction state and ownership policy. */
        long replaceBlock(long blockOffset, NodeBlock data, RefMode mode);

        /** Allocate and write a new block; its parent supplies its reference. */
        long writeNewBlock(NodeBlock data, RefMode mode);

        RefMode childRefMode(long blockOffset, RefMode mode);

        /**
         * Retire a node without releasing child ownership transferred to its
         * replacement. Always called within
         * {@link #mutate(java.util.function.Supplier)}.
         */
        void retireExclusiveBlock(long blockOffset);

        /**
         * Publish replacement pointers inside the callback before reclamation runs.
         * Only required for MetaFreeTree
         */
        default <T> T mutate(java.util.function.Supplier<T> mutation) {
            return mutation.get();
        }

        /**
         * Ensure that there is enough free space to write the specified number of
         * blocks.
         * Returns true if there was enough space, false if the tree might have
         * changed.
         */
        boolean prepareFreeSpace(int blockCount);
    }

    /**
     * Constructs a new empty BTree.
     *
     * @param entryType serializes payloads from full entries; deserialization
     *                  returns
     *                  entries with a null key, which the tree restores separately
     */
    public BTree(Storage storage, KeyType<K> keySerializer, ValueType<? super K, V> valueType) {
        this(storage, keySerializer, valueType, 0);
    }

    /**
     * Constructs a new BTree for an existing tree. If the rootOffset is zero, the
     * tree is considered empty. The caller must persist or retain the root
     * reference.
     *
     * @param entryType serializes payloads from full entries; deserialization
     *                  returns
     *                  entries with a null key, which the tree restores separately
     */
    public BTree(Storage storage, KeyType<K> keyType, ValueType<? super K, V> valueType, long rootOffset) {
        this(storage, keyType, valueType, rootOffset, RefMode.TRANSFER);
    }

    public BTree(Storage storage, KeyType<K> keyType, ValueType<? super K, V> valueType,
            long rootOffset, RefMode defaultRefMode) {
        this.storage = storage;
        this.defaultRefMode = java.util.Objects.requireNonNull(defaultRefMode);
        this.keyType = java.util.Objects.requireNonNull(keyType);
        this.valueType = java.util.Objects.requireNonNull(valueType);
        this.keySize = keyType.keySize();
        this.blockType = blockType(keyType, storage.area(), valueType);
        this.rootOffset = rootOffset;
    }

    public static class Entry<K, V> {
        public final K key;
        public final V value;

        public Entry(K key, V value) {
            this.key = key;
            this.value = value;
        }
    }

    private static class SerializedEntry {
        public final byte[] key;
        public final byte[] value;

        public SerializedEntry(byte[] key, byte[] value) {
            this.key = key;
            this.value = value;
        }
    }

    // ------------------------------------------------------------------
    // Lookup
    // ------------------------------------------------------------------

    /** Returns the value associated with {@code key}, or {@code null}. */
    public V get(K key) {
        byte[] value = getSerialized(serializeKey(key));
        return value == null ? null : valueType.deserialize(key, ByteBuffer.wrap(value));
    }

    private byte[] getSerialized(byte[] key) {
        checkKeyLength(key);
        long off = rootOffset;
        while (off != 0) {
            byte[] block = readBlock(off);
            if (level(block) == 0) {
                int idx = leafSearch(block, keySize, key);
                if (idx < 0)
                    return null;
                return leafValue(block, keySize, idx);
            }
            List<Ptr> ptrs = parseNode(block, keySize);
            off = ptrs.get(findChild(ptrs, key)).blockptr;
        }
        return null;
    }

    public boolean contains(K key) {
        return getSerialized(serializeKey(key)) != null;
    }

    // ------------------------------------------------------------------
    // Insert / update
    // ------------------------------------------------------------------

    /**
     * Insert or replace the value for {@code key}. The tree's root offset is
     * updated in place.
     */
    public void put(K key, V value) {
        put(key, value, defaultRefMode);
    }

    /**
     * Mutates using the supplied ownership policy. The caller publishes the new
     * root and retains/releases counted root references; SHARE preserves the old
     * root even when its blocks are transaction-local.
     */
    public void put(K key, V value, RefMode mode) {
        storage.mutate(() -> {
            putSerialized(serializeKey(key), bytes(valueType.serialize(key, value)), mode);
            return null;
        });
    }

    private void putSerialized(byte[] key, byte[] value, RefMode mode) {
        checkKeyLength(key);

        prepareSpaceForWrite();

        if (rootOffset == 0) {
            List<SerializedEntry> entries = new ArrayList<>();
            entries.add(new SerializedEntry(key.clone(), value.clone()));
            rootOffset = writeNewBlock(serializeLeaf(entries), mode);
            return;
        }
        int rootLevel = level(readBlock(rootOffset));
        Result res = insertInto(rootOffset, key, value, mode);
        if (res.splitOffset != 0) {
            // the root was split, so we need to create a new root node
            List<Ptr> ptrs = new ArrayList<>();
            ptrs.add(new Ptr(res.firstKey, res.newOffset));
            ptrs.add(new Ptr(res.splitKey, res.splitOffset));
            rootOffset = writeNewBlock(serializeNode(ptrs, rootLevel + 1), mode);
        } else {
            rootOffset = res.newOffset;
        }
    }

    private void prepareSpaceForWrite() {
        while (true) {
            int required = getWorstCaseBlocksForWrite();
            if (storage.prepareFreeSpace(required))
                break;
        }
    }

    public int getWorstCaseBlocksForWrite() {
        int required;
        if (rootOffset == 0)
            required = 1;
        else {
            int h = level(readBlock(rootOffset)) + 1;
            // worst case: split every block along the path into two blocks, and add a new
            // root
            required = 2 * h + 1;
        }
        return required;
    }

    private static class Result {
        long newOffset;
        byte[] firstKey;
        long splitOffset;
        byte[] splitKey;
    }

    private Result insertInto(long offset, byte[] key, byte[] value, RefMode mode) {
        byte[] block = readBlock(offset);
        Result res = new Result();
        if (level(block) == 0) {
            List<SerializedEntry> entries = parseLeaf(block, keySize);
            int idx = searchEntries(entries, key);
            if (idx >= 0) {
                entries.set(idx, new SerializedEntry(entries.get(idx).key, value.clone()));
            } else {
                int ins = -(idx + 1);
                entries.add(ins, new SerializedEntry(key.clone(), value.clone()));
            }

            if (fitsLeaf(entries)) {
                res.newOffset = replaceBlock(offset, serializeLeaf(entries), mode);
                res.firstKey = entries.get(0).key;
            } else {
                int k = chooseLeafSplit(entries);
                List<SerializedEntry> left = new ArrayList<>(entries.subList(0, k));
                List<SerializedEntry> right = new ArrayList<>(entries.subList(k, entries.size()));
                // Acquire the right leaf's counted value references before replacing the left,
                // otherwise moved values could transiently lose their last reference.
                res.splitOffset = writeNewBlock(serializeLeaf(right), mode);
                res.newOffset = replaceBlock(offset, serializeLeaf(left), mode);
                res.firstKey = left.get(0).key;
                res.splitKey = right.get(0).key;
            }
            return res;
        }

        List<Ptr> ptrs = parseNode(block, keySize);
        int child = findChild(ptrs, key);
        Result childRes = insertInto(ptrs.get(child).blockptr, key, value, storage.childRefMode(offset, mode));
        ptrs.get(child).blockptr = childRes.newOffset;
        ptrs.get(child).key = childRes.firstKey;
        if (childRes.splitOffset != 0) {
            ptrs.add(child + 1,
                    new Ptr(childRes.splitKey, childRes.splitOffset));
        }

        if (fitsNode(ptrs)) {
            res.newOffset = replaceBlock(offset, serializeNode(ptrs, level(block)), mode);
            res.firstKey = ptrs.get(0).key;
        } else {
            int mid = ptrs.size() / 2;
            List<Ptr> left = new ArrayList<>(ptrs.subList(0, mid));
            List<Ptr> right = new ArrayList<>(ptrs.subList(mid, ptrs.size()));
            res.splitOffset = writeNewBlock(serializeNode(right, level(block)), mode);
            res.newOffset = replaceBlock(offset, serializeNode(left, level(block)), mode);
            res.firstKey = left.get(0).key;
            res.splitKey = right.get(0).key;
        }
        return res;
    }

    // ------------------------------------------------------------------
    // Delete
    // ------------------------------------------------------------------

    /** Remove {@code key} if present. Returns true if an entry was removed. */
    public boolean remove(K key) {
        return remove(key, defaultRefMode);
    }

    /**
     * Removes an entry using the same root ownership contract as
     * {@link #put(Object, Object, RefMode)}.
     */
    public boolean remove(K key, RefMode mode) {
        return storage.mutate(() -> removeSerialized(serializeKey(key), java.util.Objects.requireNonNull(mode)));
    }

    private boolean removeSerialized(byte[] key, RefMode mode) {
        checkKeyLength(key);
        if (rootOffset == 0)
            return false;

        prepareSpaceForWrite();

        Result res = removeFrom(rootOffset, key, mode);
        if (res == null)
            return false;
        rootOffset = res.newOffset;

        // Collapse a root node that is left with a single child.
        while (rootOffset != 0) {
            byte[] block = readBlock(rootOffset);
            if (level(block) == 0)
                break;
            List<Ptr> ptrs = parseNode(block, keySize);
            if (ptrs.size() != 1)
                break;
            long child = ptrs.get(0).blockptr;
            // Promote the child by transferring its structural ownership, not by freeing
            // it.
            // Counted roots instead follow the caller's incoming-reference update.
            if (mode == RefMode.EXCLUSIVE)
                storage.retireExclusiveBlock(rootOffset);
            rootOffset = child;
        }
        return true;
    }

    /**
     * Remove and return the first entry if present. Returns an empty Optional if
     * the tree is empty.
     */
    public Optional<Entry<K, V>> removeFirst() {
        return removeFirst(defaultRefMode);
    }

    public Optional<Entry<K, V>> removeFirst(RefMode mode) {
        Iterator<Entry<K, V>> iterator = iterator();
        if (!iterator.hasNext())
            return Optional.empty();
        Entry<K, V> first = iterator.next();
        remove(first.key, mode);
        return Optional.of(first);
    }

    /**
     * Removes {@code key} from the subtree rooted at {@code offset} using
     * copy-on-write. Returns {@code null} if the key is absent; otherwise returns
     * the replacement subtree root and its first key.
     */
    private Result removeFrom(long offset, byte[] key, RefMode mode) {
        byte[] block = readBlock(offset);
        Result res = new Result();
        if (level(block) == 0) {
            List<SerializedEntry> entries = parseLeaf(block, keySize);
            int idx = searchEntries(entries, key);
            if (idx < 0)
                return null;
            entries.remove(idx);
            if (entries.isEmpty()) {
                // There is no replacement leaf to retire this uncounted block implicitly.
                if (mode == RefMode.EXCLUSIVE)
                    storage.retireExclusiveBlock(offset);
                res.newOffset = 0;
                return res;
            }
            res.newOffset = replaceBlock(offset, serializeLeaf(entries), mode);
            res.firstKey = entries.get(0).key;
            return res;
        }

        List<Ptr> ptrs = parseNode(block, keySize);
        int child = findChild(ptrs, key);
        if (!containsInSubtree(ptrs.get(child).blockptr, key))
            return null;
        Result childRes = removeFrom(ptrs.get(child).blockptr, key, storage.childRefMode(offset, mode));
        if (childRes == null)
            return null;
        if (childRes.newOffset == 0) {
            ptrs.remove(child);
        } else {
            ptrs.get(child).blockptr = childRes.newOffset;
            ptrs.get(child).key = childRes.firstKey;
        }
        if (ptrs.isEmpty()) {
            // Descendants were already retired while unwinding; retire only this empty
            // node.
            if (mode == RefMode.EXCLUSIVE)
                storage.retireExclusiveBlock(offset);
            res.newOffset = 0;
            return res;
        }
        res.newOffset = replaceBlock(offset, serializeNode(ptrs, level(block)), mode);
        res.firstKey = ptrs.get(0).key;
        return res;
    }

    // ------------------------------------------------------------------
    // Iteration
    // ------------------------------------------------------------------

    public void forEach(BiConsumer<K, V> consumer) {
        if (rootOffset != 0)
            walk(rootOffset, consumer);
    }

    @Override
    public Iterator<Entry<K, V>> iterator() {
        if (rootOffset == 0)
            return Collections.emptyIterator();

        List<Frame> path = new ArrayList<>();
        long offset = rootOffset;
        byte[] block = readBlock(offset);
        while (level(block) != 0) {
            List<Ptr> ptrs = parseNode(block, keySize);
            path.add(new Frame(ptrs, 0));
            offset = ptrs.get(0).blockptr;
            block = readBlock(offset);
        }

        List<SerializedEntry> entries = parseLeaf(block, keySize);
        return entries.isEmpty() ? Collections.emptyIterator()
                : new BTreeIterator(new Position(path, entries, 0));
    }

    /**
     * Invoke {@code consumer} for the offset of every block (nodes and leaves)
     * that makes up the given tree.
     */
    public void collectBlocks(java.util.function.LongConsumer consumer) {
        if (rootOffset != 0)
            collectBlocks(rootOffset, consumer);
    }

    private void collectBlocks(long offset, java.util.function.LongConsumer consumer) {
        consumer.accept(offset);
        byte[] block = readBlock(offset);
        if (level(block) == 0)
            return;
        for (Ptr p : parseNode(block, keySize))
            collectBlocks(p.blockptr, consumer);
    }

    private void walk(long offset, BiConsumer<K, V> consumer) {
        byte[] block = readBlock(offset);
        if (level(block) == 0) {
            List<SerializedEntry> entries = parseLeaf(block, keySize);
            for (SerializedEntry entry : entries) {
                Entry<K, V> decoded = deserializeEntry(entry);
                consumer.accept(decoded.key, decoded.value);
            }
            return;
        }
        for (Ptr p : parseNode(block, keySize))
            walk(p.blockptr, consumer);
    }

    /**
     * Returns an iterator whose first entry has the greatest key less than or
     * equal to {@code key}, followed by all entries with greater keys in
     * ascending unsigned lexicographic order. If no
     * stored key is less than or equal to {@code key}, the iterator starts at the
     * lowest key.
     *
     * @param key key to find the floor of; must serialize to {@link #keySize} bytes
     * @return the floor entry and all subsequent entries, or an empty iterator
     */
    public Iterator<Entry<K, V>> floorOrLowestIterator(K key) {
        return floorIterator(serializeKey(key), true);
    }

    /**
     * Returns an iterator whose first entry has the greatest key less than or
     * equal to {@code key}, followed by all entries with greater keys in
     * ascending unsigned lexicographic order. Returns an empty iterator if no
     * stored key is less than or equal to {@code key}.
     *
     * @param key key to find the floor of; must serialize to {@link #keySize} bytes
     * @return the floor entry and all subsequent entries, or an empty iterator
     */
    public Iterator<Entry<K, V>> floorIterator(K key) {
        return floorIterator(serializeKey(key), false);
    }

    /**
     * Returns entries in the half-open serialized-key range
     * {@code [fromInclusive, toExclusive)}. Keys are ordered by their serialized
     * unsigned lexicographic representation. Returns an empty iterator when the
     * range is empty or reversed.
     *
     * @param fromInclusive first included key
     * @param toExclusive   first excluded key
     * @return entries in the requested key range
     */
    public Iterator<Entry<K, V>> rangeIterator(K fromInclusive, K toExclusive) {
        byte[] start = serializeKey(fromInclusive);
        byte[] end = serializeKey(toExclusive);
        if (compare(start, end) >= 0)
            return Collections.emptyIterator();

        Position position = floorPosition(start, true);
        return position == null ? Collections.emptyIterator() : new BTreeIterator(position, start, end);
    }

    private Iterator<Entry<K, V>> floorIterator(byte[] key, boolean returnLowestIfNotFound) {
        Position position = floorPosition(key, returnLowestIfNotFound);
        return position == null ? Collections.emptyIterator() : new BTreeIterator(position);
    }

    private Position floorPosition(byte[] key, boolean returnLowestIfNotFound) {
        checkKeyLength(key);
        if (rootOffset == 0)
            return null;

        List<Frame> path = new ArrayList<>();
        long offset = rootOffset;
        byte[] block = readBlock(offset);
        while (level(block) != 0) {
            List<Ptr> ptrs = parseNode(block, keySize);
            int childIndex = findChild(ptrs, key);
            path.add(new Frame(ptrs, childIndex));
            offset = ptrs.get(childIndex).blockptr;
            block = readBlock(offset);
        }

        List<SerializedEntry> entries = parseLeaf(block, keySize);
        int search = searchEntries(entries, key);
        int entryIndex = search >= 0 ? search : -search - 2;
        if (entryIndex < 0)
            if (returnLowestIfNotFound) {
                entryIndex = 0;
            } else {
                return null;
            }
        return new Position(path, entries, entryIndex);
    }

    private static class Frame {
        final List<Ptr> ptrs;
        int childIndex;

        Frame(List<Ptr> ptrs, int childIndex) {
            this.ptrs = ptrs;
            this.childIndex = childIndex;
        }
    }

    private static class Position {
        final List<Frame> path;
        final List<SerializedEntry> entries;
        final int entryIndex;

        Position(List<Frame> path, List<SerializedEntry> entries, int entryIndex) {
            this.path = path;
            this.entries = entries;
            this.entryIndex = entryIndex;
        }
    }

    private class BTreeIterator implements Iterator<Entry<K, V>> {
        private Position position;
        private final byte[] startInclusive;
        private final byte[] endExclusive;

        BTreeIterator(Position position) {
            this(position, null, null);
        }

        BTreeIterator(Position position, byte[] startInclusive, byte[] endExclusive) {
            this.position = position;
            this.startInclusive = startInclusive;
            this.endExclusive = endExclusive;
        }

        @Override
        public boolean hasNext() {
            prepareNext();
            return position != null;
        }

        @Override
        public Entry<K, V> next() {
            if (!hasNext())
                throw new NoSuchElementException();
            Entry<K, V> result = deserializeEntry(position.entries.get(position.entryIndex));
            position = nextPosition(position);
            return result;
        }

        private void prepareNext() {
            while (position != null) {
                byte[] key = position.entries.get(position.entryIndex).key;
                if (startInclusive != null && compare(key, startInclusive) < 0) {
                    position = nextPosition(position);
                    continue;
                }
                if (endExclusive != null && compare(key, endExclusive) >= 0)
                    position = null;
                return;
            }
        }
    }

    /**
     * Advances to the next entry in key order: consume the rest of this leaf,
     * otherwise climb until a parent has an unvisited child, then descend through
     * that child's first-child pointers to its leftmost leaf.
     */
    private Position nextPosition(Position position) {
        if (position.entryIndex + 1 < position.entries.size())
            return new Position(position.path, position.entries, position.entryIndex + 1);

        List<Frame> path = position.path;
        for (int i = path.size() - 1; i >= 0; i--) {
            Frame frame = path.get(i);
            if (frame.childIndex + 1 >= frame.ptrs.size())
                continue;

            // Discard exhausted descendants and move to this parent's next child.
            frame.childIndex++;
            while (path.size() > i + 1)
                path.remove(path.size() - 1);
            long offset = frame.ptrs.get(frame.childIndex).blockptr;
            byte[] block = readBlock(offset);
            // The next entry is in the leftmost leaf of the selected subtree.
            while (level(block) != 0) {
                List<Ptr> ptrs = parseNode(block, keySize);
                path.add(new Frame(ptrs, 0));
                offset = ptrs.get(0).blockptr;
                block = readBlock(offset);
            }
            return new Position(path, parseLeaf(block, keySize), 0);
        }

        return null;
    }

    // ------------------------------------------------------------------
    // Block layout
    // ------------------------------------------------------------------

    private static void writeHeader(ByteBuffer bb, int nritems, int level) {
        bb.putInt(nritems);
        bb.put((byte) level);
    }

    private static int nritems(byte[] block) {
        return wrap(block).getInt(0);
    }

    private static int level(byte[] block) {
        return block[4] & 0xff;
    }

    private boolean fitsLeaf(List<SerializedEntry> entries) {
        long used = (long) entries.size() * (keySize + 8);
        for (SerializedEntry e : entries)
            used += e.value.length;
        return used <= storage.blockSize() - HEADER_SIZE;
    }

    private boolean fitsNode(List<Ptr> ptrs) {
        return (long) ptrs.size() * (keySize + NODE_PTR_EXTRA) <= storage.blockSize() - HEADER_SIZE;
    }

    private int chooseLeafSplit(List<SerializedEntry> entries) {
        // Among boundaries where both nonempty leaves fit, minimize the difference
        // in serialized bytes (keys, item offsets/sizes, and values), not entry counts.
        int capacity = storage.blockSize() - HEADER_SIZE;
        long totalUsed = 0;
        for (SerializedEntry entry : entries)
            totalUsed += (long) entry.value.length + keySize + 8;
        long leftUsed = 0;
        long bestDifference = Long.MAX_VALUE;
        int splitIndex = -1;
        for (int index = 1; index < entries.size(); index++) {
            leftUsed += (long) entries.get(index - 1).value.length + keySize + 8;
            long rightUsed = totalUsed - leftUsed;
            long difference = Math.abs(leftUsed - rightUsed);
            if (leftUsed <= capacity && rightUsed <= capacity && difference < bestDifference) {
                splitIndex = index;
                bestDifference = difference;
            }
        }
        if (splitIndex < 0)
            throw new IllegalArgumentException("Leaf entries cannot fit in two blocks");
        return splitIndex;
    }

    private byte[] serializeLeaf(List<SerializedEntry> entries) {
        int blockSize = storage.blockSize();
        byte[] buf = new byte[blockSize];
        ByteBuffer bb = wrap(buf);
        writeHeader(bb, entries.size(), 0);
        int itemSize = keySize + 8;
        int dataEnd = blockSize;
        for (int i = entries.size() - 1; i >= 0; i--) {
            SerializedEntry e = entries.get(i);
            dataEnd -= e.value.length;
            System.arraycopy(e.value, 0, buf, dataEnd, e.value.length);
            int itemOff = HEADER_SIZE + i * itemSize;
            System.arraycopy(e.key, 0, buf, itemOff, keySize);
            bb.putInt(itemOff + keySize, dataEnd);
            bb.putInt(itemOff + keySize + 4, e.value.length);
        }
        return buf;
    }

    private byte[] serializeNode(List<Ptr> ptrs, int level) {
        int blockSize = storage.blockSize();
        byte[] buf = new byte[blockSize];
        ByteBuffer bb = wrap(buf);
        writeHeader(bb, ptrs.size(), level);
        int ptrSize = keySize + NODE_PTR_EXTRA;
        for (int i = 0; i < ptrs.size(); i++) {
            Ptr p = ptrs.get(i);
            int off = HEADER_SIZE + i * ptrSize;
            System.arraycopy(p.key, 0, buf, off, keySize);
            bb.putLong(off + keySize, p.blockptr);
        }
        return buf;
    }

    private long replaceBlock(long offset, byte[] data, RefMode mode) {
        return storage.replaceBlock(offset, new NodeBlock(data, blockType), mode);
    }

    private byte[] readBlock(long offset) {
        return storage.readBlock(offset, blockType).data;
    }

    private long writeNewBlock(byte[] data, RefMode mode) {
        return storage.writeNewBlock(new NodeBlock(data, blockType), mode);
    }

    private boolean containsInSubtree(long offset, byte[] key) {
        byte[] block = readBlock(offset);
        while (level(block) != 0) {
            List<Ptr> pointers = parseNode(block, keySize);
            block = readBlock(pointers.get(findChild(pointers, key)).blockptr);
        }
        return leafSearch(block, keySize, key) >= 0;
    }

    // ------------------------------------------------------------------
    // Parsing / search
    // ------------------------------------------------------------------

    private static class Ptr {
        byte[] key;
        long blockptr;

        Ptr(byte[] key, long blockptr) {
            this.key = key;
            this.blockptr = blockptr;
        }
    }

    private List<SerializedEntry> parseLeaf(byte[] block, int keySize) {
        int n = nritems(block);
        int itemSize = keySize + 8;
        List<SerializedEntry> result = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int off = HEADER_SIZE + i * itemSize;
            byte[] key = new byte[keySize];
            System.arraycopy(block, off, key, 0, keySize);
            ByteBuffer bb = wrap(block);
            int dataOff = bb.getInt(off + keySize);
            int size = bb.getInt(off + keySize + 4);
            byte[] value = new byte[size];
            System.arraycopy(block, dataOff, value, 0, size);
            result.add(new SerializedEntry(key, value));
        }
        return result;
    }

    private byte[] leafValue(byte[] block, int keySize, int idx) {
        int off = HEADER_SIZE + idx * (keySize + 8);
        ByteBuffer bb = wrap(block);
        int dataOff = bb.getInt(off + keySize);
        int size = bb.getInt(off + keySize + 4);
        byte[] value = new byte[size];
        System.arraycopy(block, dataOff, value, 0, size);
        return value;
    }

    private List<Ptr> parseNode(byte[] block, int keySize) {
        int n = nritems(block);
        int ptrSize = keySize + NODE_PTR_EXTRA;
        List<Ptr> result = new ArrayList<>(n);
        ByteBuffer bb = wrap(block);
        for (int i = 0; i < n; i++) {
            int off = HEADER_SIZE + i * ptrSize;
            byte[] key = new byte[keySize];
            System.arraycopy(block, off, key, 0, keySize);
            long blockptr = bb.getLong(off + keySize);
            result.add(new Ptr(key, blockptr));
        }
        return result;
    }

    /**
     * Returns the index of {@code key} if present, otherwise {@code -(insertion
     * point) - 1}.
     */
    private int leafSearch(byte[] block, int keySize, byte[] key) {
        int n = nritems(block);
        int itemSize = keySize + 8;
        int low = 0;
        int high = n - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int c = compare(block, HEADER_SIZE + mid * itemSize, key, 0, keySize);
            if (c < 0)
                low = mid + 1;
            else if (c > 0)
                high = mid - 1;
            else
                return mid;
        }
        return -(low + 1);
    }

    /**
     * Searches the key-sorted entries for {@code key} using unsigned
     * lexicographic ordering. Returns its index if found, or
     * {@code -(insertion point) - 1} if absent.
     */
    private int searchEntries(List<SerializedEntry> entries, byte[] key) {
        int low = 0;
        int high = entries.size() - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int c = compare(entries.get(mid).key, key);
            if (c < 0)
                low = mid + 1;
            else if (c > 0)
                high = mid - 1;
            else
                return mid;
        }
        return -(low + 1);
    }

    /**
     * Returns the child whose lower-bound key is the greatest one not greater
     * than {@code key}, or the first child if {@code key} precedes all bounds.
     * 
     * @param ptrs the list of child pointers
     * @param key  the key to search for
     * @return the index of the child to follow
     */
    private int findChild(List<Ptr> ptrs, byte[] key) {
        int low = 0;
        int high = ptrs.size() - 1;
        int result = 0;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int c = compare(ptrs.get(mid).key, key);
            if (c <= 0) {
                result = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        return result;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    public static int compare(byte[] a, int aOff, byte[] b, int bOff, int len) {
        for (int i = 0; i < len; i++) {
            int x = (a[aOff + i] & 0xff);
            int y = (b[bOff + i] & 0xff);
            if (x != y)
                return x - y;
        }
        return 0;
    }

    public static int compare(byte[] a, byte[] b) {
        return compare(a, 0, b, 0, Math.min(a.length, b.length));
    }

    private void checkKeyLength(byte[] key) {
        if (key.length != keySize)
            throw new IllegalArgumentException(
                    "key must be " + keySize + " bytes, got " + key.length);
    }

    private byte[] serializeKey(K key) {
        byte[] result = bytes(keyType.serialize(key));
        checkKeyLength(result);
        return result;
    }

    private Entry<K, V> deserializeEntry(SerializedEntry entry) {
        var key = keyType.deserialize(ByteBuffer.wrap(entry.key));
        return new Entry<>(key,
                valueType.deserialize(key, ByteBuffer.wrap(entry.value)));
    }

    private static byte[] bytes(ByteBuffer buffer) {
        byte[] result = new byte[buffer.remaining()];
        buffer.get(result);
        return result;
    }

    private static ByteBuffer wrap(byte[] buf) {
        return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
    }

}
