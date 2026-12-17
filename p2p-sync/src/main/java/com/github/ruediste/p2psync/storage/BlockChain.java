package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage.Area;

/**
 * A byte string stored as a singly linked list of DATA blocks, so a B-tree
 * entry can own a value of any size while the entry itself stays small. Every
 * block holds the offset of its successor and one chunk of the data. The head
 * block additionally stores the total chain length, so reading does not need a
 * separately supplied length. The chain is written back to front, which makes
 * the head known before the owning entry is written; the owner reports the head
 * as a referenced block (see {@link #refs(long)}) so the block bookkeeping of
 * {@link DataStorage} frees the whole chain together with the entry.
 */
public final class BlockChain {
    /** Per-block overhead: offset of the next block and length of the chunk. */
    private static final int BLOCK_HEADER_SIZE = Long.BYTES + Integer.BYTES;
    /** Additional head overhead: total length of the chain. */
    private static final int HEAD_LENGTH_SIZE = Integer.BYTES;
    private static final int MAX_HEADER_SIZE = BLOCK_HEADER_SIZE + HEAD_LENGTH_SIZE;

    private BlockChain() {
    }

    public static final class ChainBlock implements BlockType.BlockInstance<ChainBlock> {
        final long nextOffset;
        /** Total bytes in the chain for the head block, -1 for other blocks. */
        final int totalLength;
        final byte[] data;

        ChainBlock(long nextOffset, int totalLength, byte[] data) {
            this.nextOffset = nextOffset;
            this.totalLength = totalLength;
            this.data = data;
        }

        boolean isHead() {
            return totalLength >= 0;
        }

        @Override
        public BlockType<ChainBlock> getBlockType() {
            return isHead() ? TYPE : NEXT_TYPE;
        }
    }

    /** The head block type, used by the owner to reference the chain. */
    public static final BlockType<ChainBlock> TYPE = new BlockType<>() {
        @Override
        public List<BlockRef> getReferencedBlocks(ChainBlock value, DataStorage storage) {
            return nextRefs(value.nextOffset);
        }

        @Override
        public ByteBuffer serialize(ChainBlock value) {
            return serializeBlock(value, true);
        }

        @Override
        public ChainBlock deserialize(ByteBuffer buffer) {
            return deserializeBlock(buffer, true);
        }
    };

    /** The type of all blocks following the head. */
    static final BlockType<ChainBlock> NEXT_TYPE = new BlockType<>() {
        @Override
        public List<BlockRef> getReferencedBlocks(ChainBlock value, DataStorage storage) {
            return nextRefs(value.nextOffset);
        }

        @Override
        public ByteBuffer serialize(ChainBlock value) {
            return serializeBlock(value, false);
        }

        @Override
        public ChainBlock deserialize(ByteBuffer buffer) {
            return deserializeBlock(buffer, false);
        }
    };

    private static ByteBuffer serializeBlock(ChainBlock value, boolean head) {
        ByteBuffer buffer = ByteBuffer.allocate((head ? MAX_HEADER_SIZE : BLOCK_HEADER_SIZE) + value.data.length)
                .putLong(value.nextOffset)
                .putInt(value.data.length);
        if (head)
            buffer.putInt(value.totalLength);
        return buffer.put(value.data).flip();
    }

    private static ChainBlock deserializeBlock(ByteBuffer buffer, boolean head) {
        if (buffer.remaining() < (head ? MAX_HEADER_SIZE : BLOCK_HEADER_SIZE))
            throw new IllegalStateException("Invalid block chain block");
        long nextOffset = buffer.getLong();
        int length = buffer.getInt();
        int totalLength = -1;
        if (head) {
            totalLength = buffer.getInt();
            if (totalLength < length)
                throw new IllegalStateException("Invalid block chain head length");
        }
        if (length < 0 || length > buffer.remaining())
            throw new IllegalStateException("Invalid block chain block length");
        byte[] data = new byte[length];
        buffer.get(data);
        return new ChainBlock(nextOffset, totalLength, data);
    }

    private static List<BlockRef> nextRefs(long nextOffset) {
        return nextOffset == 0 ? List.of() : List.of(new BlockRef(nextOffset, Area.DATA, NEXT_TYPE));
    }

    /**
     * The blocks an owning entry references: the chain starting at {@code head},
     * or nothing for the empty chain (head 0).
     */
    public static List<BlockType.BlockRef> refs(long head) {
        return head == 0 ? List.of() : List.of(new BlockType.BlockRef(head, Area.DATA, TYPE));
    }

    /** Writes the data as a new chain and returns its head, 0 for empty data. */
    public static long write(DataStorage storage, byte[] data) {
        int chunkSize = storage.blockSize(Area.DATA) - BLOCK_HEADER_SIZE;
        if (chunkSize <= 0)
            throw new IllegalStateException("DATA block is too small for a block chain");
        long nextOffset = 0;
        for (int end = data.length; end > 0; end -= chunkSize) {
            int start = Math.max(0, end - chunkSize);
            if (start == 0) {
                // We reached the beginning of the data, this will be the head block.
                // Recalculate the start to ensure the head block has enough space for the
                // header. If there is not enough space, this will be written as normal block
                // and the few remaining bytes will be stored in the header.
                start = Math.max(0, end - (storage.blockSize(Area.DATA) - MAX_HEADER_SIZE));
            }
            byte[] chunk = Arrays.copyOfRange(data, start, end);
            int totalLength = start == 0 ? data.length : -1;
            nextOffset = storage.writeNewBlock(Area.DATA,
                    new ChainBlock(nextOffset, totalLength, chunk));
        }
        return nextOffset;
    }

    /**
     * Reads a chain starting at {@code head}, using the total length recorded in
     * the head block. A chain that ends early, runs on, or contains an empty block
     * is corrupt.
     */
    public static byte[] read(DataStorage storage, long head) {
        if (head == 0)
            return new byte[0];
        ChainBlock headBlock = storage.readBlock(head, Area.DATA, TYPE);
        if (!headBlock.isHead())
            throw new IllegalStateException("Block chain head does not record a total length");
        byte[] result = new byte[headBlock.totalLength];
        long offset = head;
        int position = 0;
        ChainBlock block = headBlock;
        while (position < result.length) {
            if (offset == 0)
                throw new IllegalStateException("Block chain ended before the announced length");
            if (position > 0)
                block = storage.readBlock(offset, Area.DATA, NEXT_TYPE);
            if (block.data.length == 0)
                throw new IllegalStateException("Block chain contains an empty block");
            if (block.data.length > result.length - position)
                throw new IllegalStateException("Block chain is longer than the announced length");
            System.arraycopy(block.data, 0, result, position, block.data.length);
            position += block.data.length;
            offset = block.nextOffset;
        }
        if (offset != 0)
            throw new IllegalStateException("Block chain is longer than the announced length");
        return result;
    }
}
