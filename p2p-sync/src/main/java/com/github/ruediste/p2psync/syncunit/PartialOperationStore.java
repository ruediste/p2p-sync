package com.github.ruediste.p2psync.syncunit;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;

/**
 * Unfinished operation transfers, kept in a B-tree so that no partially
 * received payload is ever held in memory. A partial is addressed by a
 * <em>slot</em>: the real operation id for SyncUnit transfers, or
 * {@link #sourceSlot(NodeId)} for user streams, which carry one operation at a
 * time per source node. The B-tree value only holds small metadata and the
 * newest segment block; every appended segment becomes one or more DATA blocks
 * linking back to the previous ones, so receiving a segment writes only the
 * new bytes. The received bytes are read back only to compare an overlap or to
 * assemble a completed operation.
 */
public final class PartialOperationStore {
    public static final int KEY_SIZE = OperationTree.KEY_SIZE;

    /** Per-block overhead: previous block offset and data length. */
    private static final int SEGMENT_HEADER_SIZE = Long.BYTES + Integer.BYTES;

    /** Metadata of one partial transfer; the received bytes stay in the storage. */
    public record Partial(OperationId id, int totalLength, int receivedLength, byte[] signature) {
    }

    private static final class SegmentBlock implements BlockType.BlockInstance<SegmentBlock> {
        final long previousOffset;
        final byte[] data;

        SegmentBlock(long previousOffset, byte[] data) {
            this.previousOffset = previousOffset;
            this.data = data;
        }

        @Override
        public BlockType<SegmentBlock> getBlockType() {
            return SEGMENT_TYPE;
        }
    }

    private static final BlockType<SegmentBlock> SEGMENT_TYPE = new BlockType<>() {
        @Override
        public List<BlockRef> getReferencedBlocks(SegmentBlock value, DataStorage storage) {
            return value.previousOffset == 0 ? List.of()
                    : List.of(new BlockRef(value.previousOffset, Area.DATA, this));
        }

        @Override
        public ByteBuffer serialize(SegmentBlock value) {
            return ByteBuffer.allocate(SEGMENT_HEADER_SIZE + value.data.length)
                    .putLong(value.previousOffset)
                    .putInt(value.data.length)
                    .put(value.data)
                    .flip();
        }

        @Override
        public SegmentBlock deserialize(ByteBuffer buffer) {
            if (buffer.remaining() < SEGMENT_HEADER_SIZE)
                throw new IllegalStateException("Invalid partial operation segment block");
            long previousOffset = buffer.getLong();
            int length = buffer.getInt();
            if (length < 0 || length > buffer.remaining())
                throw new IllegalStateException("Invalid partial operation segment length");
            byte[] data = new byte[length];
            buffer.get(data);
            return new SegmentBlock(previousOffset, data);
        }
    };

    private record PartialValue(OperationId id, int totalLength, int receivedLength, byte[] signature,
            long newestSegment) {
        Partial toPartial() {
            return new Partial(id, totalLength, receivedLength, signature.clone());
        }
    }

    private static final BlockType<PartialValue> VALUE_TYPE = new BlockType<>() {
        @Override
        public List<BlockRef> getReferencedBlocks(PartialValue value, DataStorage storage) {
            return value.newestSegment == 0 ? List.of()
                    : List.of(new BlockRef(value.newestSegment, Area.DATA, SEGMENT_TYPE));
        }

        @Override
        public ByteBuffer serialize(PartialValue value) {
            return ByteBuffer.allocate(KEY_SIZE + Integer.BYTES * 3 + value.signature.length + Long.BYTES)
                    .putLong(value.id.clock)
                    .put(value.id.nodeId.bytes())
                    .putInt(value.totalLength)
                    .putInt(value.receivedLength)
                    .putInt(value.signature.length)
                    .put(value.signature)
                    .putLong(value.newestSegment)
                    .flip();
        }

        @Override
        public PartialValue deserialize(ByteBuffer buffer) {
            if (buffer.remaining() < KEY_SIZE + Integer.BYTES * 3 + Long.BYTES)
                throw new IllegalStateException("Invalid partial operation value");
            long clock = buffer.getLong();
            byte[] nodeId = new byte[32];
            buffer.get(nodeId);
            int totalLength = buffer.getInt();
            int receivedLength = buffer.getInt();
            int signatureLength = buffer.getInt();
            if (totalLength < 0 || receivedLength < 0 || receivedLength > totalLength || signatureLength < 0
                    || signatureLength != buffer.remaining() - Long.BYTES)
                throw new IllegalStateException("Invalid partial operation value lengths");
            byte[] signature = new byte[signatureLength];
            buffer.get(signature);
            return new PartialValue(new OperationId(clock, NodeId.fromBytes(nodeId)), totalLength, receivedLength,
                    signature, buffer.getLong());
        }
    };

    static final BlockType<BTree.NodeBlock> BLOCK_TYPE = BTree.blockType(BTree.KeySerializer.bytes(KEY_SIZE),
            Area.META, BTree.entryType(VALUE_TYPE));

    private final DataStorage dataStorage;
    private final BTree<byte[], PartialValue> tree;

    public PartialOperationStore(DataStorage dataStorage) {
        this(dataStorage, 0);
    }

    public PartialOperationStore(DataStorage dataStorage, long rootOffset) {
        this.dataStorage = dataStorage;
        tree = new BTree<>(dataStorage.new BTreeStorage(Area.META), BTree.KeySerializer.bytes(KEY_SIZE),
                BTree.entryType(VALUE_TYPE), rootOffset);
    }

    /**
     * The slot of the partial transfer a user stream is receiving from the given
     * source node.
     */
    public static OperationId sourceSlot(NodeId source) {
        return new OperationId(0, source);
    }

    /**
     * The slot for a source given as hex node key, or null if the key is not a
     * valid node id (it may originate from a remote peer).
     */
    public static OperationId sourceSlot(String sourceKey) {
        try {
            return sourceSlot(NodeId.fromBytes(HexFormat.of().parseHex(sourceKey)));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public long rootOffset() {
        return tree.rootOffset;
    }

    public int size() {
        int result = 0;
        var entries = tree.iterator();
        while (entries.hasNext()) {
            entries.next();
            result++;
        }
        return result;
    }

    public boolean isEmpty() {
        return !tree.iterator().hasNext();
    }

    /** Returns the metadata of the partial in the slot, or null. */
    public Partial get(OperationId slot) {
        var value = tree.get(key(slot));
        return value == null ? null : value.toPartial();
    }

    /** Returns the metadata of all partials, ordered by slot. */
    public List<Partial> partials() {
        var result = new ArrayList<Partial>();
        for (var entry : tree)
            result.add(entry.value.toPartial());
        return result;
    }

    /**
     * Starts an empty partial in the slot, discarding any partial that was
     * stored there before.
     */
    public Partial begin(OperationId slot, OperationId id, int totalLength, byte[] signature) {
        if (totalLength < 0)
            throw new IllegalArgumentException("Invalid partial operation length");
        var value = new PartialValue(id, totalLength, 0, signature.clone(), 0);
        tree.put(key(slot), value);
        return value.toPartial();
    }

    /**
     * Appends {@code length} bytes of {@code bytes}, starting at {@code offset},
     * to the received data of the partial in the slot.
     */
    public Partial append(OperationId slot, byte[] bytes, int offset, int length) {
        var value = require(slot);
        if (offset < 0 || length < 0 || offset > bytes.length - length)
            throw new IllegalArgumentException("Invalid partial operation segment range");
        if (length > value.totalLength - value.receivedLength)
            throw new IllegalArgumentException("Partial operation data exceeds its announced length");
        if (length == 0)
            return value.toPartial();
        int chunkSize = dataStorage.blockSize(Area.DATA) - SEGMENT_HEADER_SIZE;
        if (chunkSize <= 0)
            throw new IllegalStateException("DATA block is too small for partial operation segments");
        long newest = value.newestSegment;
        for (int start = offset; start < offset + length; start += chunkSize) {
            int end = Math.min(offset + length, start + chunkSize);
            newest = dataStorage.writeNewBlock(Area.DATA, new SegmentBlock(newest, Arrays.copyOfRange(bytes, start, end)));
        }
        var updated = new PartialValue(value.id, value.totalLength, value.receivedLength + length, value.signature,
                newest);
        tree.put(key(slot), updated);
        return updated.toPartial();
    }

    /** Reads {@code count} received bytes starting at {@code from}. */
    public byte[] read(OperationId slot, int from, int count) {
        var value = require(slot);
        if (from < 0 || count < 0 || from > value.receivedLength - count)
            throw new IllegalArgumentException("Range outside the received partial operation data");
        byte[] result = new byte[count];
        readRange(value, from, result, 0, count);
        return result;
    }

    /** Returns all received bytes followed by {@code tail}. */
    public byte[] assemble(OperationId slot, byte[] tail) {
        var value = require(slot);
        byte[] result = new byte[Math.addExact(value.receivedLength, tail.length)];
        readRange(value, 0, result, 0, value.receivedLength);
        System.arraycopy(tail, 0, result, value.receivedLength, tail.length);
        return result;
    }

    /** Discards the partial in the slot; its segment blocks are released. */
    public boolean remove(OperationId slot) {
        return tree.remove(key(slot));
    }

    /**
     * Copies the received range {@code [from, from + count)} to the target. The
     * segments are linked from the newest to the oldest, so the walk starts at
     * the end and stops as soon as the range is covered.
     */
    private void readRange(PartialValue value, int from, byte[] target, int targetOffset, int count) {
        if (count == 0)
            return;
        int to = from + count;
        long offset = value.newestSegment;
        int end = value.receivedLength;
        while (end > from) {
            if (offset == 0)
                throw new IllegalStateException("Partial operation segment chain ended early");
            var block = dataStorage.readBlock(offset, Area.DATA, SEGMENT_TYPE);
            int start = end - block.data.length;
            if (start < 0)
                throw new IllegalStateException("Partial operation segments exceed the received length");
            int copyFrom = Math.max(start, from);
            int copyTo = Math.min(end, to);
            if (copyTo > copyFrom)
                System.arraycopy(block.data, copyFrom - start, target, targetOffset + copyFrom - from,
                        copyTo - copyFrom);
            end = start;
            offset = block.previousOffset;
        }
        if (from == 0 && offset != 0)
            throw new IllegalStateException("Partial operation segments are shorter than the received length");
    }

    private PartialValue require(OperationId slot) {
        var value = tree.get(key(slot));
        if (value == null)
            throw new IllegalArgumentException("Unknown partial operation");
        return value;
    }

    private static byte[] key(OperationId id) {
        return ByteBuffer.allocate(KEY_SIZE)
                .putLong(id.clock)
                .put(id.nodeId.bytes())
                .array();
    }
}
