package com.github.ruediste.p2psync.syncunit;

import com.github.ruediste.p2psync.identity.NodeId;

/**
 * Identifies an operation by the Lamport clock and the node that created it.
 * The order is the clock first, then the node ID.
 */
public final class OperationId implements Comparable<OperationId> {
    public final long clock;
    public final NodeId nodeId;
    public final String nodeKey;

    public OperationId(long clock, NodeId nodeId) {
        this.clock = clock;
        this.nodeId = nodeId;
        this.nodeKey = nodeId.hex();
    }

    /** Key addressing this operation in the offset maps of transfer requests. */
    public String offsetKey() {
        return nodeKey + ":" + clock;
    }

    @Override
    public int compareTo(OperationId other) {
        int result = Long.compare(clock, other.clock);
        return result != 0 ? result : nodeId.compareTo(other.nodeId);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof OperationId other && clock == other.clock
                && nodeId.equals(other.nodeId);
    }

    @Override
    public int hashCode() {
        return 31 * Long.hashCode(clock) + nodeId.hashCode();
    }
}
