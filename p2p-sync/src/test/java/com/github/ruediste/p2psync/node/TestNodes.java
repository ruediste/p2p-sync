package com.github.ruediste.p2psync.node;

import java.util.function.BooleanSupplier;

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
}
