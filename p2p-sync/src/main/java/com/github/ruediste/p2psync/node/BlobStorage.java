package com.github.ruediste.p2psync.node;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;

import com.github.ruediste.p2psync.storage.BlockChain;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;

/**
 * Storage for the node's single replaceable state blob. The root block owns
 * the payload chain so replacing or removing the blob releases its old blocks.
 */
public class BlobStorage {
    private record BlobRoot(long length, long head) implements BlockType.BlockInstance<BlobRoot> {
        @Override
        public BlockType<BlobRoot> getBlockType() {
            return ROOT_TYPE;
        }
    }

    private static final BlockType<BlobRoot> ROOT_TYPE = new BlockType<>() {
        @Override
        public List<BlockRef> getReferencedBlocks(BlobRoot value, DataStorage storage) {
            return BlockChain.refs(value.head);
        }

        @Override
        public ByteBuffer serialize(BlobRoot value) {
            validateRoot(value.length, value.head);
            return ByteBuffer.allocate(Long.BYTES * 2)
                    .putLong(value.length)
                    .putLong(value.head)
                    .flip();
        }

        @Override
        public BlobRoot deserialize(ByteBuffer buffer) {
            if (buffer.remaining() < Long.BYTES * 2)
                throw new IllegalStateException("Invalid blob root");
            long length = buffer.getLong();
            long head = buffer.getLong();
            validateRoot(length, head);
            return new BlobRoot(length, head);
        }
    };

    private final DataStorage dataStorage;
    private final DataStorage.RootRefHandle<BlobRoot> rootHandle;
    private BlobRoot root;

    public BlobStorage(DataStorage dataStorage, int rootHandleId) {
        this.dataStorage = dataStorage;
        rootHandle = dataStorage.getRootRefHandle(rootHandleId, Area.META, ROOT_TYPE);
    }

    public void restoreRoot() {
        root = rootHandle.blockOffset == 0 ? null
                : dataStorage.readBlock(rootHandle.blockOffset, Area.META, ROOT_TYPE);
    }

    public void commit() {
        dataStorage.commit();
    }

    public Optional<byte[]> get() {
        return root == null ? Optional.empty()
                : Optional.of(BlockChain.read(dataStorage, root.head, root.length));
    }

    public void put(byte[] data) {
        long head = BlockChain.write(dataStorage, data);
        var newRoot = new BlobRoot(data.length, head);
        rootHandle.write(newRoot);
        root = newRoot;
    }

    public void remove() {
        root = null;
        rootHandle.blockOffset = 0;
    }

    private static void validateRoot(long length, long head) {
        if (length < 0 || head < 0 || (length == 0) != (head == 0))
            throw new IllegalStateException("Invalid blob root (length " + length + ", head " + head + ")");
    }
}
