package com.github.ruediste.p2psync.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.libp2p.discovery.MDnsDiscovery;
import com.github.ruediste.p2psync.libp2p.discovery.MDnsPeerProcess;
import com.github.ruediste.p2psync.status.SyncOverview.State;

/** Tests the hint about a device which cannot be reached, using mDNS on the loopback interface. */
@Tag("integration")
class SyncFailingIT {
    @TempDir
    Path tempDir;

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    /**
     * Announces another device of the user at a port to which connecting is not possible, as if a
     * firewall was blocking it. Then kills it, so it does not say goodbye. Verifies that the hint is
     * shown while the device answers, and that the device is just not connected anymore as soon as
     * connecting was tried again after it was killed.
     */
    @Test
    void hintRequiresThatDeviceIsPresent() throws Exception {
        TestDevices.assumeMulticastAvailable();
        try (Device device = new Device(); Device computer = new Device()) {
            device.start(tempDir.resolve("device.db").toString(), "Phone");
            computer.start(tempDir.resolve("computer.db").toString(), "Computer at home");
            var alice = device.createProfile("Alice");
            TestDevices.importAndJoin(computer, device.exportAccessKey(alice), device);
            computer.startNetwork(NetworkConfig.loopback());
            device.startNetwork(NetworkConfig.loopback());
            var status = new StatusService(device);
            var peer = computer.network().self().getPeerId();
            // the device is recognized by its ID, which it stores in the profile
            device.network().peerFound(computer.network().self());
            waitFor(() -> status.syncOverview(alice).state() == State.CONNECTED
                    && status.syncOverview(alice).lastSynchronized() != null);
            computer.stopNetwork();
            device.stopNetwork();
            device.startNetwork(new NetworkConfig("/ip4/127.0.0.1/tcp/0", true, InetAddress.getByName("127.0.0.1"),
                    Duration.ofHours(1)));
            try (var process = new MDnsPeerProcess(peer, 1, MDnsDiscovery.SERVICE_TAG_LOCAL)) {
                waitFor(() -> status.syncOverview(alice).state() == State.PROBLEM);
                long later = System.currentTimeMillis() + Duration.ofMinutes(3).toMillis();
                var hint = assertInstanceOf(StatusHint.SyncFailing.class,
                        status.hint(alice, true, true, later).orElseThrow());
                assertEquals("Computer at home", hint.device());

                process.kill();
                device.network().syncNow();
                waitFor(() -> status.syncOverview(alice).state() == State.NOT_CONNECTED);
                assertEquals(Optional.of(new StatusHint.SingleDevice()), status.hint(alice, true, true, later));
            }
        }
    }
}
