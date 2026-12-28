package com.github.ruediste.p2psync.sync;

public class OperationBasedSyncUnit extends SyncUnit {

    public OperationBasedSyncUnit(SyncUnitType type) {
        super(type);
    }
    // all persistent:
    // - operations (OperationList), including the receive states
    // - snapshotTree
    // - currentState

}
