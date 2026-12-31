package com.github.ruediste.p2psync.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.contact.ContactCode;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;

class StatusServiceTest {
    @TempDir
    Path tempDir;

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    /**
     * Uses a profile on a single device. Verifies that the most important hint is
     * chosen: the network first, then the permission, then the single device. Also
     * verifies that there is no such hint for a profile whose data is not available
     * yet, as it is on another device.
     */
    @Test
    void mostImportantHintIsChosen() {
        try (Device device = new Device(); Device joining = new Device()) {
            device.start(tempDir.resolve("device.db").toString());
            var alice = device.createProfile("Alice");
            var status = new StatusService(device);
            assertEquals(Optional.of(new StatusHint.NoNetwork()), status.hint(alice, false, false, 0));
            assertEquals(Optional.of(new StatusHint.MissingPermission()), status.hint(alice, true, false, 0));
            assertEquals(Optional.of(new StatusHint.SingleDevice()), status.hint(alice, true, true, 0));
            assertEquals(1, status.devices(alice).size());

            joining.start(tempDir.resolve("joining.db").toString());
            joining.importAccessKey(device.exportAccessKey(alice));
            assertEquals(Optional.empty(), new StatusService(joining).hint(alice, true, true, 0));
        }
    }

    /**
     * Connects a device with another one of the user, with the one of a contact and with
     * the one of a stranger. Verifies that the first is described by the name of the device,
     * the contact by its name once a message is delivered, and that the stranger is omitted.
     */
    @Test
    void connectedDevicesAreNamed() throws Exception {
        try (Device device = new Device(); Device computer = new Device(); Device friend = new Device();
                Device stranger = new Device()) {
            device.start(tempDir.resolve("device.db").toString(), "Phone");
            computer.start(tempDir.resolve("computer.db").toString(), "Computer at home");
            friend.start(tempDir.resolve("friend.db").toString(), "Phone of Bob");
            stranger.start(tempDir.resolve("stranger.db").toString(), "Unknown");
            stranger.createProfile("Mallory");
            var alice = device.createProfile("Alice");
            var bob = friend.createProfile("Bob");
            var status = new StatusService(device);
            assertEquals(List.of(), status.connected());
            TestDevices.importAndJoin(computer, device.exportAccessKey(alice), device);
            device.modify(() -> device.profileSyncUnit(alice).contacts.add(new ContactCode(bob, "Bob")));
            for (Device started : List.of(device, computer, friend, stranger))
                started.startNetwork(NetworkConfig.loopback());
            for (Device other : List.of(computer, friend, stranger))
                device.network().peerFound(other.network().self());
            waitFor(() -> device.network().connections().size() >= 3);
            waitFor(() -> status.connected().equals(List.of("Computer at home")));
            TestMessages.send(device, alice, bob, "Hi");
            waitFor(() -> status.connected().equals(List.of("Bob", "Computer at home")));
        }
    }

    /**
     * Uses a profile on two devices, and changes something while the other one is not
     * available. Verifies that the other device only counts after confirming that it has
     * the data, that there is no hint as long as nothing is missing, however
     * long ago, and that the hint about the change only appears after a week.
     */
    @Test
    void outdatedDeviceIsReported() throws Exception {
        try (Device device = new Device(); Device other = new Device()) {
            device.start(tempDir.resolve("device.db").toString(), "Phone");
            var alice = device.createProfile("Alice");
            device.startNetwork(NetworkConfig.loopback());
            other.start(tempDir.resolve("other.db").toString(), "Computer at home");
            other.importAccessKey(device.exportAccessKey(alice));
            other.startNetwork(NetworkConfig.loopback());
            device.network().peerFound(other.network().self());
            other.network().peerFound(device.network().self());
            var status = new StatusService(device);
            waitFor(() -> status.devices(alice).size() == 2);
            assertTrue(status.devices(alice).get(0).local());
            waitFor(() -> other.hasProfileSyncUnit(alice));
            assertEquals(Optional.of(new StatusHint.SingleDevice()), status.hint(alice, true, true, 0));
            // normally happens after a while
            other.modify(() -> other.profileSyncUnit(alice).acknowledge(System.currentTimeMillis()));
            waitFor(() -> status.devices(alice).get(1).acknowledgedMillis() != 0
                    && !status.devices(alice).get(1).behind());
            long now = System.currentTimeMillis();
            long later = now + Duration.ofDays(8).toMillis();
            assertEquals(Optional.empty(), status.hint(alice, true, true, later));

            other.close();
            device.modify(() -> device.profileSyncUnit(alice).contacts
                    .create(ContactProto.newBuilder().setFirstName("Bob").build()));
            assertEquals(Optional.empty(), status.hint(alice, true, true, now));
            var hint = assertInstanceOf(StatusHint.OutdatedDevice.class,
                    status.hint(alice, true, true, later).orElseThrow());
            assertEquals("Computer at home", hint.name());
        }
    }
}
