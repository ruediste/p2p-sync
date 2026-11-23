package com.github.ruediste.p2psync.node;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import com.github.ruediste.p2psync.proto.Sync;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

final class PartialSyncUnitOperationTree
        extends AbstractMap<Node.OperationId, Node.PartialSyncUnitOperation> {
    private final OperationTree tree;

    PartialSyncUnitOperationTree(OperationTree tree) {
        this.tree = tree;
    }

    @Override
    public Node.PartialSyncUnitOperation get(Object key) {
        if (!(key instanceof Node.OperationId id))
            return null;
        var stored = tree.get(id);
        return stored == null ? null : deserialize(stored.payload);
    }

    @Override
    public Node.PartialSyncUnitOperation put(Node.OperationId id, Node.PartialSyncUnitOperation partial) {
        if (!id.equals(partial.id))
            throw new IllegalArgumentException("Partial SyncUnit operation ID does not match its key");
        var previous = get(id);
        tree.put(id, new Node.Operation(id, serialize(partial), new byte[0]));
        return previous;
    }

    @Override
    public Node.PartialSyncUnitOperation remove(Object key) {
        if (!(key instanceof Node.OperationId))
            return null;
        var previous = get(key);
        if (previous != null)
            tree.remove((Node.OperationId) key);
        return previous;
    }

    @Override
    public void clear() {
        tree.clear();
    }

    @Override
    public int size() {
        return tree.size();
    }

    long rootOffset() {
        return tree.rootOffset();
    }

    @Override
    public Set<Entry<Node.OperationId, Node.PartialSyncUnitOperation>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<Node.OperationId, Node.PartialSyncUnitOperation>> iterator() {
                var operations = tree.operations().iterator();
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return operations.hasNext();
                    }

                    @Override
                    public Entry<Node.OperationId, Node.PartialSyncUnitOperation> next() {
                        var operation = operations.next();
                        return Map.entry(operation.id, deserialize(operation.payload));
                    }
                };
            }

            @Override
            public int size() {
                return PartialSyncUnitOperationTree.this.size();
            }
        };
    }

    private static byte[] serialize(Node.PartialSyncUnitOperation partial) {
        return Sync.PartialSyncUnitOperationStateProto.newBuilder()
                .setUnitId(ByteString.copyFrom(partial.unitId.bytes()))
                .setLamportClock(partial.id.clock)
                .setNodeId(ByteString.copyFrom(partial.id.nodeId.bytes()))
                .setTotalLength(partial.payload.length)
                .setReceivedBytes(ByteString.copyFrom(partial.payload, 0, partial.receivedLength))
                .build().toByteArray();
    }

    private static Node.PartialSyncUnitOperation deserialize(byte[] bytes) {
        try {
            var stored = Sync.PartialSyncUnitOperationStateProto.parseFrom(bytes);
            byte[] received = stored.getReceivedBytes().toByteArray();
            if (stored.getTotalLength() < 0 || received.length > stored.getTotalLength())
                throw new IllegalStateException("Invalid persisted partial SyncUnit operation");
            var unitId = SyncUnitId.fromBytes(stored.getUnitId().toByteArray());
            var id = new Node.OperationId(stored.getLamportClock(),
                    com.github.ruediste.p2psync.identity.NodeId.fromBytes(stored.getNodeId().toByteArray()));
            var result = new Node.PartialSyncUnitOperation(unitId, id, stored.getTotalLength());
            System.arraycopy(received, 0, result.payload, 0, received.length);
            result.receivedLength = received.length;
            return result;
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Invalid persisted partial SyncUnit operation", e);
        }
    }
}
