package com.github.ruediste.p2psync.syncunit;

/** A signed operation payload as stored in an {@link OperationTree}. */
public final class Operation {
    public final OperationId id;
    public final byte[] payload;
    public final byte[] signature;

    public Operation(OperationId id, byte[] payload, byte[] signature) {
        this.id = id;
        this.payload = payload.clone();
        this.signature = signature.clone();
    }
}
