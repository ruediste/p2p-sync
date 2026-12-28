package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.node.NetworkConfig;
import com.github.ruediste.p2psync.node.Node;

/**
 * Verifies the whole message delivery including discovery: two nodes find each
 * other using mDNS on the loopback interface, and a message sent before the
 * other node was known arrives. Runs only in the {@code it} profile.
 */
@Tag("integration")
public class MessageDeliveryIT {
    @TempDir
    Path tempDir;

    @Test
    void messageIsDeliveredToDiscoveredNode() throws Exception {
        assumeMulticastAvailable();
        var config = new NetworkConfig("/ip4/127.0.0.1/tcp/0", true, InetAddress.getByName("127.0.0.1"));
        try (Node a = new Node(); Node b = new Node()) {
            a.start(tempDir.resolve("a.db").toString());
            b.start(tempDir.resolve("b.db").toString());
            var alice = a.createUser("Alice");
            var bob = b.createUser("Bob");
            TestMessages.send(a, alice, bob, "hello");
            a.startNetwork(config);
            b.startNetwork(config);

            long deadline = System.currentTimeMillis() + 25_000;
            while (System.currentTimeMillis() < deadline
                    && a.read(() -> a.userSyncUnit(alice).messages.sent(null, 1000).isEmpty()))
                Thread.sleep(50);
            assertEquals(1, a.read(() -> a.userSyncUnit(alice).messages.sent(null, 1000).size()));
            assertEquals(List.of("hello"),
                    b.read(() -> b.userSyncUnit(bob).messages.inbox(null, 1000).stream().map(m -> m.message().textPreview()).toList()));
        }
    }

    private static void assumeMulticastAvailable() {
        try (MulticastSocket socket = new MulticastSocket()) {
            InetAddress group = InetAddress.getByName("224.0.0.251");
            socket.joinGroup(new InetSocketAddress(group, 0), null);
            socket.leaveGroup(new InetSocketAddress(group, 0), null);
        } catch (Exception e) {
            Assumptions.assumeTrue(false, "mDNS multicast not available in this environment: " + e);
        }
    }
}
