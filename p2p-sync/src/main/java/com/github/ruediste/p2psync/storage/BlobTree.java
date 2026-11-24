package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

import com.github.ruediste.p2psync.storage.DataStorage.Area;

/**
 * Blobs of any size addressed by a fixed 32-byte key, kept in a B-tree. A
 * B-tree entry only holds the blob length and the head of a {@link BlockChain},
 * so replacing or removing a blob releases its blocks through the reference
 * counting of {@link DataStorage}. The root offset is owned by the caller.
 */
public final class BlobTree {
    public static final int KEY_SIZE = 32;

    private record BlobRef(long length, long head) {
    }

    private static final BlockType<BlobRef> VALUE_TYPE = new BlockType<>() {
        @Override
        public List<BlockRef> getReferencedBlocks(BlobRef value, DataStorage storage) {
            return BlockChain.refs(value.head);
        }

        @Override
        public ByteBuffer serialize(BlobRef value) {
            return ByteBuffer.allocate(Long.BYTES * 2).putLong(value.length).putLong(value.head).flip();
        }

        @Override
        public BlobRef deserialize(ByteBuffer buffer) {
            if (buffer.remaining() != Long.BYTES * 2)
                throw new IllegalStateException("Invalid blob reference");
            return new BlobRef(buffer.getLong(), buffer.getLong());
        }
    };

    /** The block type of the tree nodes, for registering a root offset. */
    public static final BlockType<BTree.NodeBlock> BLOCK_TYPE = BTree.blockType(
            BTree.KeySerializer.bytes(KEY_SIZE), Area.META, BTree.entryType(VALUE_TYPE));

    private final DataStorage dataStorage;
    private final BTree<byte[], BlobRef> tree;

    public BlobTree(DataStorage dataStorage) {
        this(dataStorage, 0);
    }

    public BlobTree(DataStorage dataStorage, long rootOffset) {
        this.dataStorage = dataStorage;
        tree = new BTree<>(dataStorage.new BTreeStorage(Area.META), BTree.KeySerializer.bytes(KEY_SIZE),
                BTree.entryType(VALUE_TYPE), rootOffset);
    }

    public long rootOffset() {
        return tree.rootOffset;
    }

    public boolean isEmpty() {
        return !tree.iterator().hasNext();
    }

    public boolean contains(byte[] key) {
        return tree.contains(key);
    }

    public Optional<byte[]> get(byte[] key) {
        BlobRef ref = tree.get(key);
        return ref == null ? Optional.empty() : Optional.of(BlockChain.read(dataStorage, ref.head, ref.length));
    }

    /** Stores the blob, replacing and releasing a previous one under the key. */
    public void put(byte[] key, byte[] data) {
        tree.put(key, new BlobRef(data.length, BlockChain.write(dataStorage, data)));
    }

    public boolean remove(byte[] key) {
        return tree.remove(key);
    }

    /** The keys in ascending order; the blobs are not read. */
    public Iterable<byte[]> keys() {
        return () -> new Iterator<>() {
            private final Iterator<BTree.Entry<byte[], BlobRef>> entries = tree.iterator();

            @Override
            public boolean hasNext() {
                return entries.hasNext();
            }

            @Override
            public byte[] next() {
                return entries.next().key;
            }
        };
    }
}
