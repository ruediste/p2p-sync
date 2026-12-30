package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage.ByteArrayBlock;

/**
 * The content of the files of a {@link FileTree}. It consists of segments which
 * do not overlap. Ranges without a segment are holes, which are read as zeros.
 * See {@code doc/shared-folder-storage.md}.
 *
 * <p>
 * Segments can reference the blocks of blobs, so content is copied from a
 * {@link BlobMap} without copying its data. Replacing a part of a segment only
 * shortens or splits it.
 */
final class FileContent {
    /** Segments up to this size are stored in the tree. */
    static final int INLINE_LIMIT = 2 * 1024;
    /** Adjacent inline segments are combined up to this size. */
    static final int COMBINED_INLINE_LIMIT = 4 * 1024;
    /**
     * Shorter ranges of an external extent block are copied instead of referencing
     * them, so they do not keep the whole block in use.
     */
    static final int MIN_EXTERNAL_LENGTH = 64 * 1024;
    private static final int BLOCKS_PER_SEGMENT = 16;

    /** The order defines the serialized form. */
    enum Kind {
        /** The data itself. */
        INLINE,
        /** References up to {@link #BLOCKS_PER_SEGMENT} data blocks. */
        BLOCKS,
        /** References a single {@link BlobMap.ExternalExtentBlock}. */
        EXTERNAL
    }

    /**
     * The value of a tree entry.
     *
     * @param inline the data, {@code null} for the other kinds
     * @param start  where the data starts within the referenced blocks
     * @param blocks the referenced blocks, {@code null} for {@link Kind#INLINE}
     */
    record Segment(Kind kind, byte[] inline, int start, int length, long[] blocks) {
        static Segment inline(byte[] data) {
            return new Segment(Kind.INLINE, data, 0, data.length, null);
        }

        static Segment external(long block, int start, int length) {
            return new Segment(Kind.EXTERNAL, null, start, length, new long[] { block });
        }

        byte[] serialize() {
            if (kind == Kind.INLINE)
                return ByteBuffer.allocate(1 + length).put((byte) kind.ordinal()).put(inline).array();
            var buffer = ByteBuffer.allocate(1 + 2 * Integer.BYTES + blocks.length * Long.BYTES)
                    .put((byte) kind.ordinal()).putInt(start).putInt(length);
            for (long block : blocks)
                buffer.putLong(block);
            return buffer.array();
        }

        static Segment deserialize(byte[] value) {
            var buffer = ByteBuffer.wrap(value);
            Kind kind = Kind.values()[buffer.get()];
            if (kind == Kind.INLINE)
                return inline(Arrays.copyOfRange(value, 1, value.length));
            int start = buffer.getInt();
            int length = buffer.getInt();
            long[] blocks = new long[buffer.remaining() / Long.BYTES];
            for (int i = 0; i < blocks.length; i++)
                blocks[i] = buffer.getLong();
            return new Segment(kind, null, start, length, blocks);
        }

        /** The part of the segment in the given range, which is not empty. */
        Segment slice(int from, int to, int blockSize) {
            return switch (kind) {
                case INLINE -> inline(Arrays.copyOfRange(inline, from, to));
                case EXTERNAL -> external(blocks[0], start + from, to - from);
                case BLOCKS -> {
                    int first = (start + from) / blockSize;
                    int end = (start + to - 1) / blockSize + 1;
                    yield new Segment(kind, null, start + from - first * blockSize, to - from,
                            Arrays.copyOfRange(blocks, first, end));
                }
            };
        }
    }

    /** A segment with its position in the file. */
    private record Located(long offset, Segment segment) {
        long end() {
            return offset + segment.length;
        }
    }

    private final DataStorage storage;
    private final BTree<byte[], byte[]> tree;

    FileContent(DataStorage storage, BTree<byte[], byte[]> tree) {
        this.storage = storage;
        this.tree = tree;
    }

    /** The blocks referenced by the serialized form of a segment. */
    static List<BlockRef> referencedBlocks(byte[] value) {
        var segment = Segment.deserialize(value);
        if (segment.kind == Kind.INLINE)
            return List.of();
        BlockType<?> type = segment.kind == Kind.BLOCKS ? BlobMap.SHARED_DATA_BLOCK_TYPE
                : BlobMap.ExternalExtentBlock.TYPE;
        return Arrays.stream(segment.blocks).mapToObj(block -> new BlockRef(block, type)).toList();
    }

    static int segmentLength(byte[] value) {
        return Segment.deserialize(value).length;
    }

    /** Reads a range of a segment, less at its end. */
    byte[] readSegment(byte[] value, int offset, int length) {
        var segment = Segment.deserialize(value);
        byte[] result = new byte[Math.min(length, segment.length - offset)];
        read(segment, offset, result, 0, result.length);
        return result;
    }

    /** Reads a range. Does not know the size of the file, holes contain zeros. */
    byte[] read(ShortGuid file, long offset, int length) {
        byte[] result = new byte[length];
        for (var located : segments(file, offset, offset + length)) {
            long from = Math.max(offset, located.offset);
            long to = Math.min(offset + length, located.end());
            read(located.segment, (int) (from - located.offset), result, (int) (from - offset), (int) (to - from));
        }
        return result;
    }

    private void read(Segment segment, int from, byte[] target, int targetOffset, int length) {
        if (segment.kind == Kind.INLINE) {
            System.arraycopy(segment.inline, from, target, targetOffset, length);
            return;
        }
        boolean external = segment.kind == Kind.EXTERNAL;
        long[] blocks = external ? storage.readBlock(segment.blocks[0], BlobMap.ExternalExtentBlock.TYPE).dataBlocks
                : segment.blocks;
        var type = external ? BlobMap.EXCLUSIVE_DATA_BLOCK_TYPE : BlobMap.SHARED_DATA_BLOCK_TYPE;
        int blockSize = blockSize();
        for (int position = 0; position < length;) {
            int blockPosition = segment.start + from + position;
            int offsetInBlock = blockPosition % blockSize;
            int count = Math.min(blockSize - offsetInBlock, length - position);
            System.arraycopy(storage.readBlock(blocks[blockPosition / blockSize], type).data, offsetInBlock, target,
                    targetOffset + position, count);
            position += count;
        }
    }

    /** Replaces a range by the given data. */
    void write(ShortGuid file, long offset, byte[] data) {
        if (data.length == 0)
            return;
        remove(file, offset, offset + data.length);
        put(file, offset, data);
    }

    /** Stores data in a range which is a hole. */
    private void put(ShortGuid file, long offset, byte[] data) {
        if (data.length <= INLINE_LIMIT) {
            putInline(file, offset, data);
            return;
        }
        for (int start = 0; start < data.length;) {
            int remaining = data.length - start;
            boolean external = remaining >= MIN_EXTERNAL_LENGTH;
            int maxBlocks = external ? blockSize() / Long.BYTES : BLOCKS_PER_SEGMENT;
            int length = Math.min(remaining, maxBlocks * blockSize());
            put(file, offset + start, external
                    ? Segment.external(storage.writeNewBlock(new BlobMap.ExternalExtentBlock(Arrays.copyOf(
                            writeBlocks(BlobMap.EXCLUSIVE_DATA_BLOCK_TYPE, data, start, length), maxBlocks))), 0,
                            length)
                    : new Segment(Kind.BLOCKS, null, 0, length,
                            writeBlocks(BlobMap.SHARED_DATA_BLOCK_TYPE, data, start, length)));
            start += length;
        }
    }

    private long[] writeBlocks(BlockType<ByteArrayBlock> type, byte[] data, int start, int length) {
        int blockSize = blockSize();
        long[] result = new long[(length + blockSize - 1) / blockSize];
        for (int i = 0; i < result.length; i++) {
            int from = start + i * blockSize;
            byte[] block = Arrays.copyOf(Arrays.copyOfRange(data, from, Math.min(from + blockSize, start + length)),
                    blockSize);
            // written directly, so a transaction does not keep the data in memory
            result[i] = storage.writeNewBlock(new ByteArrayBlock(type, block), true);
        }
        return result;
    }

    /** Combines the data with adjacent inline segments, as there can be many. */
    private void putInline(ShortGuid file, long offset, byte[] data) {
        for (var neighbor : segments(file, Math.max(0, offset - 1), offset + data.length + 1)) {
            if (neighbor.segment.kind != Kind.INLINE
                    || neighbor.segment.length + data.length > COMBINED_INLINE_LIMIT)
                continue;
            boolean before = neighbor.offset < offset;
            byte[] first = before ? neighbor.segment.inline : data;
            byte[] second = before ? data : neighbor.segment.inline;
            byte[] combined = Arrays.copyOf(first, first.length + second.length);
            System.arraycopy(second, 0, combined, first.length, second.length);
            tree.remove(FileTree.dataKey(file, neighbor.offset));
            data = combined;
            offset = Math.min(offset, neighbor.offset);
        }
        put(file, offset, Segment.inline(data));
    }

    private void put(ShortGuid file, long offset, Segment segment) {
        tree.put(FileTree.dataKey(file, offset), segment.serialize());
    }

    /** Moves the whole content to a file without any. */
    void move(ShortGuid from, ShortGuid to) {
        for (var located : segments(from, 0, Long.MAX_VALUE)) {
            // the blocks are always referenced
            put(to, located.offset, located.segment);
            tree.remove(FileTree.dataKey(from, located.offset));
        }
    }

    /** Makes a range a hole. */
    void remove(ShortGuid file, long from, long to) {
        for (var located : segments(file, from, to)) {
            // The parts are stored before removing the segment, so the blocks are always
            // referenced
            if (located.end() > to)
                putSlice(file, located, to, located.end());
            if (located.offset < from)
                putSlice(file, located, located.offset, from);
            else
                tree.remove(FileTree.dataKey(file, located.offset));
        }
    }

    /** Stores the part of an existing segment in the given range of the file. */
    private void putSlice(ShortGuid file, Located located, long from, long to) {
        int start = (int) (from - located.offset);
        int length = (int) (to - from);
        if (located.segment.kind == Kind.EXTERNAL && length < MIN_EXTERNAL_LENGTH) {
            byte[] data = new byte[length];
            read(located.segment, start, data, 0, length);
            // does not combine it with the neighbors, as this method is called for them
            if (length <= INLINE_LIMIT)
                put(file, from, Segment.inline(data));
            else
                put(file, from, data);
        } else
            put(file, from, located.segment.slice(start, start + length, blockSize()));
    }

    /**
     * Replaces a range by a range of a blob in the same storage. References the
     * blocks of the blob, only short ranges are copied.
     */
    <K> void copyFrom(BlobMap<K> source, K key, long sourceOffset, long length, ShortGuid file, long offset) {
        remove(file, offset, Math.addExact(offset, length));
        source.forEachRange(key, sourceOffset, length, (position, segment, whole) -> {
            long target = offset + position - sourceOffset;
            boolean reference = switch (segment.kind) {
                case INLINE -> false;
                case BLOCKS -> segment.length >= blockSize() / 2;
                // the block does not contain anything else in the second case
                case EXTERNAL -> segment.length >= MIN_EXTERNAL_LENGTH || whole;
            };
            if (reference)
                put(file, target, segment);
            else {
                byte[] data = new byte[segment.length];
                read(segment, 0, data, 0, data.length);
                put(file, target, data);
            }
        });
    }

    /** The segments overlapping with a range, in order. */
    private List<Located> segments(ShortGuid file, long from, long to) {
        var result = new ArrayList<Located>();
        var entries = tree.floorOrLowestIterator(FileTree.dataKey(file, from));
        boolean first = true;
        while (entries.hasNext()) {
            var entry = entries.next();
            if (!FileTree.isDataKey(entry.key, file)) {
                // the first entry can be the one before the content of the file
                if (!first)
                    break;
                first = false;
                continue;
            }
            first = false;
            var located = new Located(FileTree.offsetOf(entry.key), Segment.deserialize(entry.value));
            if (located.offset >= to)
                break;
            if (located.end() > from)
                result.add(located);
        }
        return result;
    }

    private int blockSize() {
        return storage.blockSize(Area.DATA);
    }
}
