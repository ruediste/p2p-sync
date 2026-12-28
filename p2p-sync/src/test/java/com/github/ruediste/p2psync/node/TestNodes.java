package com.github.ruediste.p2psync.node;

import java.util.function.BooleanSupplier;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/** Gives tests in other packages access to internals of a node. */
public final class TestNodes {
    private TestNodes() {
    }

    /** Lets modifications fail while the condition is true, before anything is written to the storage. */
    public static void failCommits(Node node, BooleanSupplier condition) {
        node.storage.beforeCommit.addListener(ignored -> {
            if (condition.getAsBoolean())
                throw new IllegalStateException("Simulated failure");
        });
    }

    /**
     * Imports a user and creates its USER sync unit without any operations, which are then
     * transferred by the test. Joining a sync unit is not implemented yet.
     */
    public static void importWithEmptySyncUnit(Node node, byte[] keyPair) {
        UserId user = node.importUserKeyPair(keyPair);
        node.modify(() -> {
            node.nodeState.syncUnits.put(UserSyncUnit.syncUnitId(user),
                    UserSyncUnit.create(node.storage, user, node.nodeState.userKey(user)));
        });
    }
}
