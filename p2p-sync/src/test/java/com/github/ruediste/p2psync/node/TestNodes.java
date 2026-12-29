package com.github.ruediste.p2psync.node;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Assumptions;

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

    /** Skips the current test if mDNS cannot be used. */
    public static void assumeMulticastAvailable() {
        try (MulticastSocket socket = new MulticastSocket()) {
            InetAddress group = InetAddress.getByName("224.0.0.251");
            socket.joinGroup(new InetSocketAddress(group, 0), null);
            socket.leaveGroup(new InetSocketAddress(group, 0), null);
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "mDNS multicast not available in this environment: " + e);
        }
    }
}
