package com.github.ruediste.p2psync.sync;

import java.nio.ByteBuffer;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BinarySerializer;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage;

/**
 * The node-local mapping between {@link NodeId}s and short node ids of one
 * sync unit, used to convert between {@link FullGuid} and {@link ShortGuid}.
 * Short node ids are allocated on demand, starting at 1, and are never removed.
 * See {@code doc/core-concepts.md}.
 */
public class ShortNodeIdMap {

    private static final BinarySerializer<Integer> INT_SERIALIZER = new BinarySerializer<>() {
        @Override
        public ByteBuffer serialize(Integer value) {
            return ByteBuffer.allocate(Integer.BYTES).putInt(0, value);
        }

        @Override
        public Integer deserialize(ByteBuffer buffer) {
            return buffer.getInt();
        }
    };

    private static final BinarySerializer<NodeId> NODE_ID_SERIALIZER = new BinarySerializer<>() {
        @Override
        public ByteBuffer serialize(NodeId value) {
            return NodeId.KEY_TYPE.serialize(value);
        }

        @Override
        public NodeId deserialize(ByteBuffer buffer) {
            return NodeId.KEY_TYPE.deserialize(buffer);
        }
    };

    public static final BTreeConfig<NodeId, Integer> forwardConfig = BTreeConfig.create(Area.META,
            NodeId.KEY_TYPE, BTreeConfig.valueType(INT_SERIALIZER));

    public static final BTreeConfig<Long, NodeId> reverseConfig = BTreeConfig.create(Area.META,
            KeyType.longs(), BTreeConfig.valueType(NODE_ID_SERIALIZER));

    public final BTree<NodeId, Integer> forward;
    public final BTree<Long, NodeId> reverse;

    /** The last allocated short node id; 0 if none was allocated yet. */
    public int lastShortNodeId;

    /** Set whenever an id is allocated. Reset by the owner after saving. */
    public boolean changed;

    public ShortNodeIdMap(DataStorage storage) {
        forward = new BTree<>(storage, forwardConfig, 0);
        reverse = new BTree<>(storage, reverseConfig, 0);
    }

    /** The short guid of the given guid, allocating a short node id if needed. */
    public ShortGuid toShort(FullGuid guid) {
        Integer shortNodeId = forward.get(guid.nodeId());
        if (shortNodeId == null) {
            shortNodeId = ++lastShortNodeId;
            forward.put(guid.nodeId(), shortNodeId);
            reverse.put((long) shortNodeId, guid.nodeId());
            changed = true;
        }
        return new ShortGuid(shortNodeId, guid.counter());
    }

    /**
     * The short guid of the given guid, or {@code null} if no short node id has
     * been allocated for its node (in which case no entity with this guid can be
     * stored).
     */
    public ShortGuid findShort(FullGuid guid) {
        Integer shortNodeId = forward.get(guid.nodeId());
        return shortNodeId == null ? null : new ShortGuid(shortNodeId, guid.counter());
    }

    /**
     * The full guid of the given short guid.
     *
     * @throws IllegalStateException if the short node id is unknown
     */
    public FullGuid toFull(ShortGuid guid) {
        NodeId nodeId = reverse.get((long) guid.shortNodeId());
        if (nodeId == null)
            throw new IllegalStateException("Unknown short node id " + guid.shortNodeId());
        return new FullGuid(nodeId, guid.counter());
    }
}
