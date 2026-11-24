package com.github.ruediste.p2psync.syncunit;

/**
 * A segment of a signed user-stream operation as exchanged between two nodes
 * of the same user.
 */
public final class Transfer {
    public final SyncUnitId syncUnitId;
    public final OperationId id;
    public final int totalLength;
    public final int offset;
    public final byte[] bytes;
    public final byte[] signature;
    public final boolean complete;

    public Transfer(SyncUnitId syncUnitId, OperationId id, int totalLength, int offset, byte[] bytes,
            byte[] signature, boolean complete) {
        this.syncUnitId = syncUnitId;
        this.id = id;
        this.totalLength = totalLength;
        this.offset = offset;
        this.bytes = bytes;
        this.signature = signature.clone();
        this.complete = complete;
    }
}
