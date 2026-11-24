package com.github.ruediste.p2psync.syncunit;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.List;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.libp2p.security.CryptoUtils;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;

/**
 * Maps names to the id of the operation that currently defines them, in a
 * B-tree. It is the derived state of a replayed operation log whose entries
 * have an identity, such as the items of a todo list, without holding any
 * content in memory: names have no fixed size, so the B-tree key is their
 * SHA-256, and the value is only the {@link OperationId}. The name and the
 * content are read from the operation itself, which stays in the unit's
 * {@link OperationTree}.
 */
public final class OperationIndex {
    public static final int KEY_SIZE = 32;

    private static final BlockType<OperationId> VALUE_TYPE = new BlockType<>() {
        @Override
        public List<BlockRef> getReferencedBlocks(OperationId value, DataStorage storage) {
            return List.of();
        }

        @Override
        public ByteBuffer serialize(OperationId value) {
            return ByteBuffer.allocate(OperationTree.KEY_SIZE)
                    .putLong(value.clock)
                    .put(value.nodeId.bytes())
                    .flip();
        }

        @Override
        public OperationId deserialize(ByteBuffer buffer) {
            if (buffer.remaining() != OperationTree.KEY_SIZE)
                throw new IllegalStateException("Invalid operation index value");
            long clock = buffer.getLong();
            byte[] nodeId = new byte[32];
            buffer.get(nodeId);
            return new OperationId(clock, NodeId.fromBytes(nodeId));
        }
    };

    static final BlockType<BTree.NodeBlock> BLOCK_TYPE = BTree.blockType(BTree.KeySerializer.bytes(KEY_SIZE),
            Area.META, BTree.entryType(VALUE_TYPE));

    private final BTree<byte[], OperationId> tree;

    public OperationIndex(DataStorage dataStorage) {
        this(dataStorage, 0);
    }

    public OperationIndex(DataStorage dataStorage, long rootOffset) {
        tree = new BTree<>(dataStorage.new BTreeStorage(Area.META), BTree.KeySerializer.bytes(KEY_SIZE),
                BTree.entryType(VALUE_TYPE), rootOffset);
    }

    public long rootOffset() {
        return tree.rootOffset;
    }

    public boolean isEmpty() {
        return !tree.iterator().hasNext();
    }

    /** The operation defining the name, or null. */
    public OperationId get(String name) {
        return tree.get(key(name));
    }

    public boolean contains(String name) {
        return tree.contains(key(name));
    }

    public void put(String name, OperationId id) {
        tree.put(key(name), id);
    }

    public boolean remove(String name) {
        return tree.remove(key(name));
    }

    /** The defining operations of all names, in no particular order. */
    public Iterable<OperationId> ids() {
        return () -> new Iterator<>() {
            private final Iterator<BTree.Entry<byte[], OperationId>> entries = tree.iterator();

            @Override
            public boolean hasNext() {
                return entries.hasNext();
            }

            @Override
            public OperationId next() {
                return entries.next().value;
            }
        };
    }

    private static byte[] key(String name) {
        return CryptoUtils.sha256(name.getBytes(StandardCharsets.UTF_8));
    }
}
