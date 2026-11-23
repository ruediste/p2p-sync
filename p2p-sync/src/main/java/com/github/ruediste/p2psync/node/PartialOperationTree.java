package com.github.ruediste.p2psync.node;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.proto.Sync;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

final class PartialOperationTree extends AbstractMap<String, Node.PartialOperation> {
    private final OperationTree tree;

    PartialOperationTree(OperationTree tree) {
        this.tree = tree;
    }

    @Override
    public Node.PartialOperation get(Object key) {
        if (!(key instanceof String source))
            return null;
        NodeId parsed = parseSource(source);
        if (parsed == null)
            return null;
        var stored = tree.get(new Node.OperationId(0, parsed));
        return stored == null ? null : deserialize(stored.payload);
    }

    @Override
    public Node.PartialOperation put(String source, Node.PartialOperation partial) {
        if (!source.equals(partial.id.nodeKey))
            throw new IllegalArgumentException("Partial operation source does not match its ID");
        var key = new Node.OperationId(0, partial.id.nodeId);
        var previous = get(source);
        tree.put(key, new Node.Operation(key, serialize(source, partial), new byte[0]));
        return previous;
    }

    @Override
    public Node.PartialOperation remove(Object key) {
        var previous = get(key);
        if (previous != null) {
            var source = (String) key;
            var parsed = parseSource(source);
            tree.remove(new Node.OperationId(0, parsed));
        }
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
    public Set<Entry<String, Node.PartialOperation>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public Iterator<Entry<String, Node.PartialOperation>> iterator() {
                var operations = tree.operations().iterator();
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return operations.hasNext();
                    }

                    @Override
                    public Entry<String, Node.PartialOperation> next() {
                        var partial = deserialize(operations.next().payload);
                        return Map.entry(partial.id.nodeKey, partial);
                    }
                };
            }

            @Override
            public int size() {
                return PartialOperationTree.this.size();
            }
        };
    }

    private static byte[] serialize(String source, Node.PartialOperation partial) {
        return Sync.PartialOperationStateProto.newBuilder()
                .setSourceNodeId(source)
                .setLamportClock(partial.id.clock)
                .setNodeId(ByteString.copyFrom(partial.id.nodeId.bytes()))
                .setTotalLength(partial.payload.length)
                .setReceivedBytes(ByteString.copyFrom(partial.payload, 0, partial.receivedLength))
                .setSignature(ByteString.copyFrom(partial.signature))
                .build().toByteArray();
    }

    private static Node.PartialOperation deserialize(byte[] bytes) {
        try {
            var stored = Sync.PartialOperationStateProto.parseFrom(bytes);
            int totalLength = stored.getTotalLength();
            byte[] received = stored.getReceivedBytes().toByteArray();
            if (totalLength < 0 || received.length > totalLength)
                throw new IllegalStateException("Invalid persisted partial operation");
            var id = new Node.OperationId(stored.getLamportClock(),
                    com.github.ruediste.p2psync.identity.NodeId.fromBytes(stored.getNodeId().toByteArray()));
            if (!stored.getSourceNodeId().equals(id.nodeKey))
                throw new IllegalStateException("Persisted partial operation source does not match its ID");
            var result = new Node.PartialOperation(id, totalLength, stored.getSignature().toByteArray());
            System.arraycopy(received, 0, result.payload, 0, received.length);
            result.receivedLength = received.length;
            return result;
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Invalid persisted partial operation", e);
        }
    }

    private static NodeId parseSource(String source) {
        try {
            return NodeId.fromBytes(HexFormat.of().parseHex(source));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
