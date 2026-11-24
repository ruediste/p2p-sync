package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

import com.github.ruediste.p2psync.storage.DataStorage.Area;

/**
 * A byte string stored as a singly linked list of DATA blocks, so a B-tree
 * entry can own a value of any size while the entry itself stays small. Every
 * block holds the offset of its successor and one chunk of the data. The chain
 * is written back to front, which makes the head known before the owning entry
 * is written; the owner reports the head as a referenced block (see
 * {@link #refs(long)}) so the block bookkeeping of {@link DataStorage} frees
 * the whole chain together with the entry.
 */
public final class BlockChain {
    /** Per-block overhead: offset of the next block and length of the chunk. */
    private static final int HEADER_SIZE = Long.BYTES + Integer.BYTES;

    private BlockChain() {
    }

    private static final class ChainBlock implements BlockType.BlockInstance<ChainBlock> {
        final long nextOffset;
        final byte[] data;

        ChainBlock(long nextOffset, byte[] data) {
            this.nextOffset = nextOffset;
            this.data = data;
        }

        @Override
        public BlockType<ChainBlock> getBlockType() {
            return TYPE;
        }
    }

    private static final BlockType<ChainBlock> TYPE = new BlockType<>() {
        @Override
        public List<BlockRef> getReferencedBlocks(ChainBlock value, DataStorage storage) {
            return refs(value.nextOffset);
        }

        @Override
        public ByteBuffer serialize(ChainBlock value) {
            return ByteBuffer.allocate(HEADER_SIZE + value.data.length)
                    .putLong(value.nextOffset)
                    .putInt(value.data.length)
                    .put(value.data)
                    .flip();
        }

        @Override
        public ChainBlock deserialize(ByteBuffer buffer) {
            if (buffer.remaining() < HEADER_SIZE)
                throw new IllegalStateException("Invalid block chain block");
            long nextOffset = buffer.getLong();
            int length = buffer.getInt();
            if (length < 0 || length > buffer.remaining())
                throw new IllegalStateException("Invalid block chain block length");
            byte[] data = new byte[length];
            buffer.get(data);
            return new ChainBlock(nextOffset, data);
        }
    };

    /**
     * The blocks an owning entry references: the chain starting at {@code head},
     * or nothing for the empty chain (head 0).
     */
    public static List<BlockType.BlockRef> refs(long head) {
        return head == 0 ? List.of() : List.of(new BlockType.BlockRef(head, Area.DATA, TYPE));
    }

    /** Writes the data as a new chain and returns its head, 0 for empty data. */
    public static long write(DataStorage storage, byte[] data) {
        int chunkSize = storage.blockSize(Area.DATA) - HEADER_SIZE;
        if (chunkSize <= 0)
            throw new IllegalStateException("DATA block is too small for a block chain");
        long nextOffset = 0;
        for (int end = data.length; end > 0; end -= chunkSize) {
            int start = Math.max(0, end - chunkSize);
            byte[] chunk = Arrays.copyOfRange(data, start, end);
            nextOffset = storage.writeNewBlock(Area.DATA, new ChainBlock(nextOffset, chunk));
        }
        return nextOffset;
    }

    /**
     * Reads a chain of exactly {@code length} bytes. A chain that ends early,
     * runs on or contains an empty block is corrupt.
     */
    public static byte[] read(DataStorage storage, long head, long length) {
        if (length < 0 || length > Integer.MAX_VALUE)
            throw new IllegalStateException("Invalid block chain length " + length);
        byte[] result = new byte[(int) length];
        long offset = head;
        int position = 0;
        while (position < result.length) {
            if (offset == 0)
                throw new IllegalStateException("Block chain ended before the announced length");
            ChainBlock block = storage.readBlock(offset, Area.DATA, TYPE);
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
