package com.github.ruediste.p2psync.syncunit;

import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.List;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BlockChain;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;

/**
 * Signed operation history stored directly in a B-tree. The key is the
 * operation id (big-endian Lamport clock followed by the 32-byte node hash).
 * Payloads are stored in a chain of DATA blocks and the B-tree value only keeps
 * the first block, so an operation may be arbitrarily larger than a META block
 * without making the leaf entry too large to split.
 */
public final class OperationTree {
    public static final int KEY_SIZE = Long.BYTES + 32;

    /** Marker for the chained-value format. */
    private static final int CHAINED_VALUE_MAGIC = 0xC0DE_1A75;

    private static final class OperationValue {
        final int payloadLength;
        final byte[] signature;
        final long firstPayloadBlock;

        private OperationValue(int payloadLength, byte[] signature, long firstPayloadBlock) {
            this.payloadLength = payloadLength;
            this.signature = signature;
            this.firstPayloadBlock = firstPayloadBlock;
        }

        static OperationValue chained(int payloadLength, byte[] signature, long firstPayloadBlock) {
            return new OperationValue(payloadLength, signature, firstPayloadBlock);
        }
    }

    private static final BlockType<OperationValue> VALUE_TYPE = new BlockType<>() {
        @Override
        public List<BlockRef> getReferencedBlocks(OperationValue value, DataStorage storage) {
            return BlockChain.refs(value.firstPayloadBlock);
        }

        @Override
        public ByteBuffer serialize(OperationValue value) {
            return ByteBuffer.allocate(Integer.BYTES * 3 + value.signature.length + Long.BYTES)
                    .putInt(CHAINED_VALUE_MAGIC)
                    .putInt(value.payloadLength)
                    .putInt(value.signature.length)
                    .put(value.signature)
                    .putLong(value.firstPayloadBlock)
                    .flip();
        }

        @Override
        public OperationValue deserialize(ByteBuffer buffer) {
            if (buffer.remaining() < Integer.BYTES * 3 + Long.BYTES
                    || buffer.getInt() != CHAINED_VALUE_MAGIC)
                throw new IllegalStateException("Invalid chained operation value");
            int payloadLength = buffer.getInt();
            int signatureLength = buffer.getInt();
            if (payloadLength < 0 || signatureLength < 0 || signatureLength > buffer.remaining())
                throw new IllegalStateException("Invalid operation value lengths");
            byte[] signature = new byte[signatureLength];
            buffer.get(signature);
            if (buffer.remaining() != Long.BYTES)
                throw new IllegalStateException("Invalid chained operation value");
            return OperationValue.chained(payloadLength, signature, buffer.getLong());
        }
    };

    static final BlockType<BTree.NodeBlock> BLOCK_TYPE = BTree.blockType(BTree.KeySerializer.bytes(KEY_SIZE),
            Area.META, BTree.entryType(VALUE_TYPE));

    private final DataStorage dataStorage;
    private final BTree<byte[], OperationValue> tree;

    public OperationTree(DataStorage dataStorage) {
        this(dataStorage, 0);
    }

    public OperationTree(DataStorage dataStorage, long rootOffset) {
        this.dataStorage = dataStorage;
        tree = new BTree<>(dataStorage.new BTreeStorage(Area.META), BTree.KeySerializer.bytes(KEY_SIZE),
                BTree.entryType(VALUE_TYPE), rootOffset);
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

    public void clear() {
        for (var operation : operations())
            remove(operation.id);
    }

    public void put(OperationId id, Operation operation) {
        tree.put(key(id), OperationValue.chained(operation.payload.length, operation.signature,
                BlockChain.write(dataStorage, operation.payload)));
    }

    public boolean contains(OperationId id) {
        return tree.contains(key(id));
    }

    public Operation get(OperationId id) {
        OperationValue value = tree.get(key(id));
        return value == null ? null : toOperation(id, value);
    }

    public OperationId nextIdAfter(OperationId id) {
        var entries = id == null ? tree.iterator() : tree.floorOrLowestIterator(key(id));
        while (entries.hasNext()) {
            var candidate = id(entries.next().key);
            if (id == null || candidate.compareTo(id) > 0)
                return candidate;
        }
        return null;
    }

    public OperationId lastId() {
        OperationId result = null;
        for (var entry : tree)
            result = id(entry.key);
        return result;
    }

    public boolean remove(OperationId id) {
        return tree.remove(key(id));
    }

    public Iterable<Operation> operations() {
        return () -> new Iterator<>() {
            private final Iterator<BTree.Entry<byte[], OperationValue>> entries = tree.iterator();

            @Override
            public boolean hasNext() {
                return entries.hasNext();
            }

            @Override
            public Operation next() {
                var entry = entries.next();
                return toOperation(id(entry.key), entry.value);
            }
        };
    }

    private Operation toOperation(OperationId id, OperationValue value) {
        byte[] payload = BlockChain.read(dataStorage, value.firstPayloadBlock, value.payloadLength);
        return new Operation(id, payload, value.signature);
    }

    private static byte[] key(OperationId id) {
        return ByteBuffer.allocate(KEY_SIZE)
                .putLong(id.clock)
                .put(id.nodeId.bytes())
                .array();
    }

    private static OperationId id(byte[] key) {
        if (key.length != KEY_SIZE)
            throw new IllegalArgumentException("Invalid operation key length");
        var buffer = ByteBuffer.wrap(key);
        long clock = buffer.getLong();
        byte[] nodeId = new byte[32];
        buffer.get(nodeId);
        return new OperationId(clock, NodeId.fromBytes(nodeId));
    }
}
