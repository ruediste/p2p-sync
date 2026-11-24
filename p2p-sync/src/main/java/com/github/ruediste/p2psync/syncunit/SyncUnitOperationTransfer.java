package com.github.ruediste.p2psync.syncunit;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.proto.Sync;
import com.google.protobuf.ByteString;

/** A segment of a SyncUnit operation as exchanged between two nodes. */
public final class SyncUnitOperationTransfer {
    public final SyncUnitId unitId;
    public final OperationId id;
    public final int totalLength;
    public final int offset;
    public final byte[] bytes;
    public final boolean complete;

    public SyncUnitOperationTransfer(SyncUnitId unitId, OperationId id, int totalLength, int offset, byte[] bytes,
            boolean complete) {
        this.unitId = unitId;
        this.id = id;
        this.totalLength = totalLength;
        this.offset = offset;
        this.bytes = bytes.clone();
        this.complete = complete;
    }

    public Sync.RemoteSyncUnitOperationTransferProto toProto() {
        return Sync.RemoteSyncUnitOperationTransferProto.newBuilder()
                .setUnitId(ByteString.copyFrom(unitId.bytes()))
                .setLamportClock(id.clock)
                .setNodeId(ByteString.copyFrom(id.nodeId.bytes()))
                .setTotalLength(totalLength)
                .setOffset(offset)
                .setBytes(ByteString.copyFrom(bytes))
                .setComplete(complete)
                .build();
    }

    public static SyncUnitOperationTransfer fromProto(Sync.RemoteSyncUnitOperationTransferProto transfer) {
        return new SyncUnitOperationTransfer(SyncUnitId.fromBytes(transfer.getUnitId().toByteArray()),
                new OperationId(transfer.getLamportClock(), NodeId.fromBytes(transfer.getNodeId().toByteArray())),
                transfer.getTotalLength(), transfer.getOffset(), transfer.getBytes().toByteArray(),
                transfer.getComplete());
    }
}
