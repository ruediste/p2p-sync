package com.github.ruediste.p2psync.node;

public class OperationBasedSyncUnit extends SyncUnit {

    public OperationBasedSyncUnit(SyncUnitType type) {
        super(type);
    }
    // all persistent:
    // - operationTree
    // - snapshotTree
    // - stagingTree
    // - currentState

}
