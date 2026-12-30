package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;

/**
 * Verifies the whole message delivery including discovery: two devices find each
 * other using mDNS on the loopback interface, and a message sent before the
 * other device was known arrives. Runs only in the {@code it} profile.
 */
@Tag("integration")
public class MessageDeliveryIT {
    @TempDir
    Path tempDir;

    @Test
    void messageIsDeliveredToDiscoveredDevice() throws Exception {
        TestDevices.assumeMulticastAvailable();
        var config = new NetworkConfig("/ip4/127.0.0.1/tcp/0", true, InetAddress.getByName("127.0.0.1"),
                Duration.ofMinutes(1));
        try (Device a = new Device(); Device b = new Device()) {
            a.start(tempDir.resolve("a.db").toString());
            b.start(tempDir.resolve("b.db").toString());
            var alice = a.createProfile("Alice");
            var bob = b.createProfile("Bob");
            TestMessages.send(a, alice, bob, "hello");
            a.startNetwork(config);
            b.startNetwork(config);

            long deadline = System.currentTimeMillis() + 25_000;
            while (System.currentTimeMillis() < deadline
                    && a.read(() -> TestMessages.sent(a.profileSyncUnit(alice).messages, null, 1000).isEmpty()))
                Thread.sleep(50);
            assertEquals(1, a.read(() -> TestMessages.sent(a.profileSyncUnit(alice).messages, null, 1000).size()));
            assertEquals(List.of("hello"),
                    b.read(() -> b.profileSyncUnit(bob).messages.inbox(null, 1000).stream()
                            .map(m -> m.message().textPreview()).toList()));
        }
    }
}
