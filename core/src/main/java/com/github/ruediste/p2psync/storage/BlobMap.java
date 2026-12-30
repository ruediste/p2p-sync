package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.BTreeConfig.ValueType;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage.ByteArrayBlock;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * Maps keys to blobs of any size, stored in a single {@link BTree}. Ranges of a
 * blob can be read and written without loading the whole blob. Blobs can be
 * copied to other keys and maps by reference. See {@code doc/data-storage.md}.
 *
 * <p>
 * Depending on its size, the data of a blob is stored in the tree itself, in
 * data blocks referenced by the tree, or in data blocks referenced by
 * {@link ExternalExtentBlock}s. The keys have to implement
 * {@link Object#equals(Object)}.
 */
public final class BlobMap<K> implements Iterable<K> {
    /** Blobs below this size are stored in the tree. */
    static final int INLINE_LIMIT = 2 * 1024;
    /**
     * Blobs below this size, but not inline, are stored in blocks referenced by the
     * tree directly.
     */
    static final int EXTENT_LIMIT = 512 * 1024;
    /** Maximum number of blocks referenced by an entry of the tree. */
    static final int REFS_PER_ENTRY = 16;

    /** The order defines the serialized form. */
    enum EntryType {
        INLINE, EXTENT, EXTERNAL_EXTENT
    }

    /**
     * The key of a tree entry.
     *
     * @param type   the ordinal of the {@link EntryType}
     * @param offset offset of the first byte covered by the entry
     */
    record EntryKey<K>(K blobKey, int type, long offset) {
    }

    /**
     * The value of a tree entry.
     *
     * @param inline     the data of an inline blob, {@code null} for other types
     * @param blobLength the length of the blob, only used by the entry at offset 0
     * @param blocks     the referenced blocks, {@code null} for inline blobs
     */
    record EntryValue(byte[] inline, long blobLength, long[] blocks) {
    }

    /**
     * References the data blocks of a consecutive range of a blob, which it owns
     * exclusively.
     */
    static final class ExternalExtentBlock implements BlockType.BlockInstance<ExternalExtentBlock> {
        static final BlockType<ExternalExtentBlock> TYPE = new BlockType<>(Area.DATA, false) {
            @Override
            public List<BlockRef> getReferencedBlocks(ExternalExtentBlock value, DataStorage storage) {
                return refs(value.dataBlocks, EXCLUSIVE_DATA_BLOCK_TYPE);
            }

            @Override
            public ByteBuffer serialize(ExternalExtentBlock value) {
                return putLongs(ByteBuffer.allocate(value.dataBlocks.length * Long.BYTES), value.dataBlocks).flip();
            }

            @Override
            public ExternalExtentBlock deserialize(ByteBuffer buffer) {
                return new ExternalExtentBlock(getLongs(buffer));
            }
        };

        /** The offsets of the data blocks, 0 after the end of the blob. */
        final long[] dataBlocks;

        ExternalExtentBlock(long[] dataBlocks) {
            this.dataBlocks = dataBlocks;
        }

        @Override
        public BlockType<ExternalExtentBlock> getBlockType() {
            return TYPE;
        }
    }

    /** Data blocks referenced by the tree. They can be shared between blobs. */
    static final BlockType<ByteArrayBlock> SHARED_DATA_BLOCK_TYPE = DataStorage.byteArrayBlockType(Area.DATA);
    /** Data blocks referenced by an {@link ExternalExtentBlock}. */
    static final BlockType<ByteArrayBlock> EXCLUSIVE_DATA_BLOCK_TYPE = DataStorage.byteArrayBlockType(Area.DATA,
            true);

    private final DataStorage storage;

    /** The configuration of the tree containing the blobs. */
    public static class Config<K> extends BTreeConfig<EntryKey<K>, EntryValue> {
        public Config(Area area, KeyType<K> keyType) {
            super(area, new EntryKeyType<>(keyType), new EntryValueType<K>(), false);
        }
    }

    private final BTree<EntryKey<K>, EntryValue> tree;

    public BlobMap(DataStorage storage, Config<K> config) {
        this.storage = Objects.requireNonNull(storage);
        this.tree = new BTree<>(storage, config, 0);
    }

    public long rootOffset() {
        return tree.rootOffset;
    }

    public void setRootOffset(long rootOffset) {
        tree.rootOffset = rootOffset;
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    public boolean contains(K key) {
        return find(key) != null;
    }

    /**
     * The length of a blob in bytes.
     *
     * @throws NoSuchElementException if there is no such blob
     */
    public long length(K key) {
        return existing(key).length;
    }

    /**
     * Reads a range of a blob. The result is shorter than requested if the blob
     * ends within the range.
     *
     * @throws NoSuchElementException if there is no such blob
     */
    public byte[] read(K key, long offset, int length) {
        if (offset < 0 || length < 0)
            throw new IllegalArgumentException("Negative offset or length");
        return read(key, existing(key), offset, length);
    }

    /**
     * Reads the object stored by {@link #write(Object, MessageLite)}, or returns
     * {@code null} if there is no such blob.
     */
    public <T extends MessageLite> T read(K key, Parser<T> parser) {
        Blob blob = find(key);
        if (blob == null)
            return null;
        try {
            return parser.parseFrom(read(key, blob, 0, Math.toIntExact(blob.length)));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Invalid stored object", e);
        }
    }

    private byte[] read(K key, Blob blob, long offset, int length) {
        byte[] result = new byte[(int) Math.max(0, Math.min(length, blob.length - offset))];
        if (blob.type == EntryType.INLINE) {
            System.arraycopy(blob.first.inline, (int) Math.min(offset, blob.length), result, 0, result.length);
            return result;
        }
        int blockSize = blockSize();
        long entrySpan = entrySpan(blob.type);
        EntryValue entry = null;
        long entryStart = -1;
        ExternalExtentBlock external = null;
        long externalOffset = 0;
        for (int position = 0; position < result.length;) {
            long blobPosition = offset + position;
            long start = blobPosition - blobPosition % entrySpan;
            if (start != entryStart) {
                entry = entry(key, blob, start);
                entryStart = start;
            }
            long blockIndex = (blobPosition - start) / blockSize;
            long dataBlock;
            BlockType<ByteArrayBlock> type;
            if (blob.type == EntryType.EXTENT) {
                dataBlock = entry.blocks[(int) blockIndex];
                type = SHARED_DATA_BLOCK_TYPE;
            } else {
                long offsetInEntry = entry.blocks[(int) (blockIndex / refsPerExternalBlock())];
                if (offsetInEntry != externalOffset) {
                    external = storage.readBlock(offsetInEntry, ExternalExtentBlock.TYPE);
                    externalOffset = offsetInEntry;
                }
                dataBlock = external.dataBlocks[(int) (blockIndex % refsPerExternalBlock())];
                type = EXCLUSIVE_DATA_BLOCK_TYPE;
            }
            int offsetInBlock = (int) (blobPosition % blockSize);
            int count = Math.min(blockSize - offsetInBlock, result.length - position);
            System.arraycopy(storage.readBlock(dataBlock, type).data, offsetInBlock, result, position, count);
            position += count;
        }
        return result;
    }

    /** See {@link #forEachRange}. */
    interface RangeVisitor {
        /**
         * @param offset  of the range within the blob
         * @param segment references the data of the range
         * @param whole   whether the range contains all data of the referenced blocks
         */
        void visit(long offset, FileContent.Segment segment, boolean whole);
    }

    /**
     * Visits the ranges of a blob which are contiguous in the storage, in order.
     * The
     * range requested has to be within the blob. This map must not be modified by
     * the visitor.
     */
    void forEachRange(K key, long offset, long length, RangeVisitor visitor) {
        Blob blob = existing(key);
        long end = offset + length;
        if (blob.type == EntryType.INLINE) {
            if (length > 0)
                visitor.visit(offset,
                        FileContent.Segment.inline(Arrays.copyOfRange(blob.first.inline, (int) offset, (int) end)),
                        length == blob.length);
            return;
        }
        long entrySpan = entrySpan(blob.type);
        // the range referenced by a single segment
        int span = (int) (blob.type == EntryType.EXTENT ? entrySpan : entrySpan / REFS_PER_ENTRY);
        while (offset < end) {
            long spanStart = offset - offset % span;
            long spanEnd = Math.min(spanStart + span, blob.length);
            int count = (int) (Math.min(end, spanEnd) - offset);
            long entryStart = offset - offset % entrySpan;
            EntryValue entry = entry(key, blob, entryStart);
            int start = (int) (offset - spanStart);
            var segment = blob.type == EntryType.EXTENT
                    ? new FileContent.Segment(FileContent.Kind.BLOCKS, null, 0, (int) (spanEnd - spanStart),
                            entry.blocks).slice(start, start + count, blockSize())
                    : FileContent.Segment.external(entry.blocks[(int) ((spanStart - entryStart) / span)], start,
                            count);
            visitor.visit(offset, segment, offset == spanStart && offset + count == spanEnd);
            offset += count;
        }
    }

    // ------------------------------------------------------------------
    // Writing
    // ------------------------------------------------------------------

    /** See {@link #write(Object, long, byte[], long)}. */
    public void write(K key, long offset, byte[] data) {
        write(key, offset, data, 0);
    }

    /**
     * Writes a range of a blob, extending it if necessary. The remaining data is
     * not changed. Creates the blob if it does not exist.
     *
     * @param offset         at most the current length of the blob, as a blob has
     *                       no holes
     * @param expectedLength the expected final length of the blob, 0 if unknown. It
     *                       avoids moving the data while the blob grows.
     */
    public void write(K key, long offset, byte[] data, long expectedLength) {
        Blob blob = find(key);
        long oldLength = blob == null ? 0 : blob.length;
        if (offset < 0 || offset > oldLength)
            throw new IllegalArgumentException("Offset " + offset + " is not within the blob of length " + oldLength);
        long newLength = Math.max(oldLength, Math.addExact(offset, data.length));

        EntryType type = type(Math.max(newLength, expectedLength));
        if (blob != null && blob.type.compareTo(type) >= 0)
            type = blob.type; // blobs never shrink
        else if (blob != null) {
            // Too large for the current type. All types but the last one are small
            // enough to be loaded into memory.
            byte[] existing = read(key, blob, 0, Math.toIntExact(oldLength));
            remove(key);
            blob = null;
            if (offset < oldLength) {
                byte[] merged = Arrays.copyOf(existing, (int) Math.max(oldLength, offset + data.length));
                System.arraycopy(data, 0, merged, (int) offset, data.length);
                data = merged;
                offset = 0;
            } else if (oldLength > 0) {
                writeBlocks(key, null, type, 0, existing, oldLength);
                blob = find(key);
            }
        }

        if (type == EntryType.INLINE) {
            byte[] inline = blob == null ? new byte[(int) newLength]
                    : Arrays.copyOf(blob.first.inline, (int) newLength);
            System.arraycopy(data, 0, inline, (int) offset, data.length);
            tree.put(key(key, type, 0), new EntryValue(inline, newLength, null));
        } else
            writeBlocks(key, blob, type, offset, data, newLength);
    }

    /** Replaces the whole blob by the serialized object. */
    public void write(K key, MessageLite object) {
        remove(key);
        write(key, 0, object.toByteArray());
    }

    /** @param blob the existing blob, which has the given type, or {@code null} */
    private void writeBlocks(K key, Blob blob, EntryType type, long offset, byte[] data, long newLength) {
        long oldLength = blob == null ? 0 : blob.length;
        // the first entry contains the length, the others only have to be written if
        // their data changes
        if (offset >= entrySpan(type) && newLength != oldLength || blob == null && data.length == 0)
            tree.put(key(key, type, 0),
                    new EntryValue(null, newLength, blob == null ? new long[0] : blob.first.blocks));

        long entrySpan = entrySpan(type);
        long end = offset + data.length;
        for (long start = offset - offset % entrySpan; start < end; start += entrySpan) {
            var entryKey = key(key, type, start);
            EntryValue existing = tree.get(entryKey);
            long blockSpan = entrySpan / REFS_PER_ENTRY;
            int blockCount = (int) Math.min(REFS_PER_ENTRY, ceilDiv(newLength - start, blockSpan));
            long[] blocks = existing == null ? new long[blockCount] : Arrays.copyOf(existing.blocks, blockCount);
            RefMode mode = existing == null ? RefMode.TRANSFER : tree.entryRefMode(entryKey);
            for (int i = 0; i < blockCount; i++) {
                long blockStart = start + i * blockSpan;
                if (blockStart >= end || blockStart + blockSpan <= offset)
                    continue;
                blocks[i] = type == EntryType.EXTENT
                        ? writeDataBlock(SHARED_DATA_BLOCK_TYPE, blocks[i], blockStart, offset, data)
                        : writeExternalBlock(blocks[i], mode, blockStart, offset, data);
            }
            tree.put(entryKey, new EntryValue(null, start == 0 ? newLength : 0, blocks));
        }
    }

    private long writeExternalBlock(long existingOffset, RefMode mode, long blockStart, long offset, byte[] data) {
        long[] dataBlocks = existingOffset == 0 ? new long[refsPerExternalBlock()]
                : storage.readBlock(existingOffset, ExternalExtentBlock.TYPE).dataBlocks;
        // The data blocks are owned exclusively. If the old version of this block
        // remains in use, the new one needs its own copies.
        boolean copy = existingOffset != 0 && storage.childRefMode(existingOffset, mode) == RefMode.RETAIN;
        int blockSize = blockSize();
        for (int i = 0; i < dataBlocks.length; i++) {
            long dataStart = blockStart + (long) i * blockSize;
            if (dataStart < offset + data.length && dataStart + blockSize > offset)
                dataBlocks[i] = writeDataBlock(EXCLUSIVE_DATA_BLOCK_TYPE, dataBlocks[i], dataStart, offset, data);
            else if (copy && dataBlocks[i] != 0)
                dataBlocks[i] = storage.writeNewBlock(new ByteArrayBlock(EXCLUSIVE_DATA_BLOCK_TYPE,
                        storage.readBlock(dataBlocks[i], EXCLUSIVE_DATA_BLOCK_TYPE).data), true);
        }
        var block = new ExternalExtentBlock(dataBlocks);
        return copy || existingOffset == 0 ? storage.writeNewBlock(block)
                : storage.replaceBlock(existingOffset, block, RefMode.TRANSFER);
    }

    /**
     * Writes a new version of a data block, containing the part of {@code data}
     * overlapping with it. The caller replaces the reference to the old version.
     *
     * @param blockStart offset of the block within the blob
     * @param offset     offset of the data within the blob
     */
    private long writeDataBlock(BlockType<ByteArrayBlock> type, long existingOffset, long blockStart, long offset,
            byte[] data) {
        int blockSize = blockSize();
        int from = (int) Math.max(0, offset - blockStart);
        int to = (int) Math.min(blockSize, offset + data.length - blockStart);
        byte[] bytes = existingOffset == 0 || from == 0 && to == blockSize ? new byte[blockSize]
                : storage.readBlock(existingOffset, type).data;
        System.arraycopy(data, (int) (blockStart + from - offset), bytes, from, to - from);
        // written directly, so a transaction does not keep the data in memory
        return storage.writeNewBlock(new ByteArrayBlock(type, bytes), true);
    }

    /** Removes a blob. Returns false if there is no such blob. */
    public boolean remove(K key) {
        var keys = new ArrayList<EntryKey<K>>();
        entries(key).forEachRemaining(entry -> keys.add(entry.key));
        keys.forEach(tree::remove);
        return !keys.isEmpty();
    }

    /**
     * Copies a blob to this map, replacing the blob of the target key. The data of
     * larger blobs is shared, not copied.
     *
     * @param source a map in the same storage, can be this map
     * @throws NoSuchElementException if the source does not contain the blob
     */
    @SuppressWarnings("unlikely-arg-type")
    public <S> void copyFrom(BlobMap<S> source, S sourceKey, K targetKey) {
        if (source.storage != storage)
            throw new IllegalArgumentException("The maps are not in the same storage");
        source.existing(sourceKey);
        if (source == this && sourceKey.equals(targetKey))
            return;
        var entries = new ArrayList<BTree.Entry<EntryKey<S>, EntryValue>>();
        source.entries(sourceKey).forEachRemaining(entries::add);
        remove(targetKey);
        for (var entry : entries)
            tree.put(new EntryKey<>(targetKey, entry.key.type, entry.key.offset), entry.value);
    }

    // ------------------------------------------------------------------
    // Iteration
    // ------------------------------------------------------------------

    /**
     * The keys of all blobs in ascending order. The map must not be modified while
     * iterating.
     */
    @Override
    public Iterator<K> iterator() {
        return keys(tree.iterator());
    }

    /**
     * The keys starting at the given one in ascending order, see
     * {@link #iterator()}.
     */
    public Iterator<K> iterator(K fromInclusive) {
        var entries = tree.floorOrLowestIterator(key(fromInclusive, EntryType.INLINE, 0));
        KeyType<EntryKey<K>> keyType = tree.config.keyType;
        ByteBuffer from = keyType.serialize(key(fromInclusive, EntryType.INLINE, 0));
        // the first entry can be the one before the requested key
        return keys(new FilterIterator<>(entries,
                entry -> BTree.compare(keyType.serialize(entry.key).array(), from.array()) >= 0));
    }

    /**
     * The greatest key less than the given one, or the last key if {@code key} is
     * {@code null}. Returns {@code null} if there is none.
     */
    public K lowerKey(K key) {
        var entry = key == null ? tree.lastEntry() : tree.lowerEntry(key(key, EntryType.INLINE, 0));
        return entry == null ? null : entry.key.blobKey;
    }

    private Iterator<K> keys(Iterator<BTree.Entry<EntryKey<K>, EntryValue>> entries) {
        // every blob has exactly one entry at offset 0
        var first = new FilterIterator<>(entries, entry -> entry.key.offset == 0);
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return first.hasNext();
            }

            @Override
            public K next() {
                return first.next().key.blobKey;
            }
        };
    }

    private static final class FilterIterator<T> implements Iterator<T> {
        private final Iterator<T> iterator;
        private final java.util.function.Predicate<T> filter;
        private T next;

        FilterIterator(Iterator<T> iterator, java.util.function.Predicate<T> filter) {
            this.iterator = iterator;
            this.filter = filter;
        }

        @Override
        public boolean hasNext() {
            while (next == null && iterator.hasNext()) {
                T candidate = iterator.next();
                if (filter.test(candidate))
                    next = candidate;
            }
            return next != null;
        }

        @Override
        public T next() {
            if (!hasNext())
                throw new NoSuchElementException();
            T result = next;
            next = null;
            return result;
        }
    }

    // ------------------------------------------------------------------
    // Entries
    // ------------------------------------------------------------------

    /** @param first the entry at offset 0 */
    private record Blob(EntryType type, long length, EntryValue first) {
    }

    /** The given blob, {@code null} if it does not exist. */
    private Blob find(K key) {
        Objects.requireNonNull(key, "key");
        for (EntryType type : EntryType.values()) {
            EntryValue first = tree.get(key(key, type, 0));
            if (first != null)
                return new Blob(type, first.blobLength, first);
        }
        return null;
    }

    private Blob existing(K key) {
        Blob blob = find(key);
        if (blob == null)
            throw new NoSuchElementException("No blob with key " + key);
        return blob;
    }

    /** The type and size of the storage used for a blob of the given length. */
    private static EntryType type(long length) {
        return length < INLINE_LIMIT ? EntryType.INLINE
                : length < EXTENT_LIMIT ? EntryType.EXTENT : EntryType.EXTERNAL_EXTENT;
    }

    private EntryValue entry(K key, Blob blob, long start) {
        EntryValue entry = start == 0 ? blob.first : tree.get(key(key, blob.type, start));
        if (entry == null)
            throw new IllegalStateException("Missing entry at offset " + start + " of blob " + key);
        return entry;
    }

    private Iterator<BTree.Entry<EntryKey<K>, EntryValue>> entries(K key) {
        return tree.rangeIterator(key(key, EntryType.INLINE, 0), new EntryKey<>(key, EntryType.values().length, 0));
    }

    private static <K> EntryKey<K> key(K key, EntryType type, long offset) {
        return new EntryKey<>(key, type.ordinal(), offset);
    }

    private int blockSize() {
        return storage.blockSize(Area.DATA);
    }

    private int refsPerExternalBlock() {
        return blockSize() / Long.BYTES;
    }

    /** The number of bytes covered by an entry. */
    private long entrySpan(EntryType type) {
        long span = (long) REFS_PER_ENTRY * blockSize();
        return type == EntryType.EXTENT ? span : span * refsPerExternalBlock();
    }

    private static long ceilDiv(long a, long b) {
        return (a + b - 1) / b;
    }

    private static List<BlockRef> refs(long[] offsets, BlockType<?> type) {
        return Arrays.stream(offsets).filter(offset -> offset != 0).mapToObj(offset -> new BlockRef(offset, type))
                .toList();
    }

    private static ByteBuffer putLongs(ByteBuffer buffer, long[] values) {
        for (long value : values)
            buffer.putLong(value);
        return buffer;
    }

    private static long[] getLongs(ByteBuffer buffer) {
        long[] result = new long[buffer.remaining() / Long.BYTES];
        for (int i = 0; i < result.length; i++)
            result[i] = buffer.getLong();
        return result;
    }

    private record EntryKeyType<K>(KeyType<K> blobKeyType) implements KeyType<EntryKey<K>> {
        @Override
        public int keySize() {
            return blobKeyType.keySize() + 1 + Long.BYTES;
        }

        @Override
        public ByteBuffer serialize(EntryKey<K> value) {
            return ByteBuffer.allocate(keySize()).put(blobKeyType.serialize(value.blobKey)).put((byte) value.type)
                    .putLong(value.offset).flip();
        }

        @Override
        public EntryKey<K> deserialize(ByteBuffer buffer) {
            byte[] blobKey = new byte[blobKeyType.keySize()];
            buffer.get(blobKey);
            return new EntryKey<>(blobKeyType.deserialize(ByteBuffer.wrap(blobKey)), buffer.get(), buffer.getLong());
        }
    }

    private static final class EntryValueType<K> implements ValueType<EntryKey<K>, EntryValue> {
        @Override
        public ByteBuffer serialize(EntryKey<K> key, EntryValue value) {
            if (key.type == EntryType.INLINE.ordinal())
                return ByteBuffer.wrap(value.inline);
            ByteBuffer buffer = ByteBuffer.allocate((1 + value.blocks.length) * Long.BYTES);
            if (key.offset == 0)
                buffer.putLong(value.blobLength);
            return putLongs(buffer, value.blocks).flip();
        }

        @Override
        public EntryValue deserialize(EntryKey<K> key, ByteBuffer buffer) {
            if (key.type == EntryType.INLINE.ordinal()) {
                byte[] data = new byte[buffer.remaining()];
                buffer.get(data);
                return new EntryValue(data, data.length, null);
            }
            long blobLength = key.offset == 0 ? buffer.getLong() : 0;
            return new EntryValue(null, blobLength, getLongs(buffer));
        }

        @Override
        public List<BlockRef> getReferencedBlocks(EntryKey<K> key, EntryValue value, DataStorage storage) {
            if (value.blocks == null)
                return List.of();
            return refs(value.blocks, key.type == EntryType.EXTENT.ordinal() ? SHARED_DATA_BLOCK_TYPE
                    : ExternalExtentBlock.TYPE);
        }
    }
}
