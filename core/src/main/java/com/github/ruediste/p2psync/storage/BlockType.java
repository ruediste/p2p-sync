package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.List;

import com.github.ruediste.p2psync.storage.DataStorage.Area;

public abstract class BlockType<T> implements BinarySerializer<T> {
    /**
     * If true, this block is referenced exclusively. That means there is exactly
     * one reference to this block, and ref counting is therefore
     * not necessary.
     */
    public final boolean exclusive;

    /**
     * The area in which this block is stored.
     */
    public final Area area;

    public record BlockRef(long blockOffset, BlockType<?> type) {
    }

    public abstract List<BlockRef> getReferencedBlocks(T value, DataStorage storage);

    protected BlockType(Area area, boolean exclusive) {
        this.area = area;
        this.exclusive = exclusive;
    }

    public interface BlockInstance<TSelf> {
        BlockType<TSelf> getBlockType();
    }

    public static BytesBlockType bytes(Area area, boolean exclusive) {
        return new BytesBlockType(area, exclusive);
    }

    public static <T> BlockType<T> wrap(Area area, boolean exclusive, BlockType<T> wrapped) {
        return new WrapBlockType<>(area, exclusive, wrapped);
    }

    private static class WrapBlockType<T> extends BlockType<T> {
        private final BlockType<T> wrapped;

        private WrapBlockType(Area area, boolean exclusive, BlockType<T> wrapped) {
            super(area, exclusive);
            this.wrapped = wrapped;
        }

        @Override
        public ByteBuffer serialize(T value) {
            return wrapped.serialize(value);
        }

        @Override
        public T deserialize(ByteBuffer buffer) {
            return wrapped.deserialize(buffer);
        }

        @Override
        public List<BlockRef> getReferencedBlocks(T value, DataStorage storage) {
            return wrapped.getReferencedBlocks(value, storage);
        }
    }

    private static class BytesBlockType extends BlockType<byte[]> {
        private BytesBlockType(Area area, boolean exclusive) {
            super(area, exclusive);
        }

        @Override
        public List<BlockRef> getReferencedBlocks(byte[] value, DataStorage storage) {
            return List.of();
        }

        @Override
        public ByteBuffer serialize(byte[] value) {
            return ByteBuffer.wrap(value);
        }

        @Override
        public byte[] deserialize(ByteBuffer buffer) {
            byte[] result = new byte[buffer.remaining()];
            buffer.get(result);
            return result;
        }
    }
}