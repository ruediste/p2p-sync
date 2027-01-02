package com.github.ruediste.p2psync.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import com.github.ruediste.p2psync.reception.ReceptionWarning;
import com.github.ruediste.p2psync.status.SyncOverview.DeviceSync;
import com.github.ruediste.p2psync.status.SyncOverview.State;
import com.github.ruediste.p2psync.sync.SyncProblem;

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
     * the data, and that there is no hint until it has been missing the changes for a week.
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
            waitFor(() -> device.reception.overview(alice, now).devices().get(1).lastUpdated() != null);

            var info = other.network().self();
            other.close();
            device.network().peerLost(info);
            device.modify(() -> device.profileSyncUnit(alice).contacts
                    .create(ContactProto.newBuilder().setFirstName("Bob").build()));
            assertEquals(Optional.empty(), status.hint(alice, true, true, now));
            var hint = assertInstanceOf(StatusHint.MissingChanges.class,
                    status.hint(alice, true, true, later).orElseThrow());
            assertInstanceOf(ReceptionWarning.OutdatedDevice.class, hint.warning());
            assertEquals("Computer at home", hint.warning().device());
        }
    }

    /**
     * Uses a profile on two devices, and follows what one of them reports about the other:
     * connected, connected to a stranger as well, not connected after the other one has been
     * switched off, and a problem if it is still announced in the network but cannot be
     * reached. Verifies that a device which is only switched off is not a problem, that the hint
     * names the device if the problem remains for some time, and that the problem disappears once synchronizing works again. Also restarts the network while the
     * other one cannot be reached, and verifies that it is still recognized.
     */
    @Test
    void synchronizationIsDescribed() throws Exception {
        try (Device device = new Device(); Device computer = new Device(); Device stranger = new Device()) {
            device.start(tempDir.resolve("device.db").toString(), "Phone");
            computer.start(tempDir.resolve("computer.db").toString(), "Computer at home");
            stranger.start(tempDir.resolve("stranger.db").toString(), "Unknown");
            var alice = device.createProfile("Alice");
            var status = new StatusService(device);
            TestDevices.importAndJoin(computer, device.exportAccessKey(alice), device);
            var overview = status.syncOverview(alice);
            assertEquals(State.NOT_CONNECTED, overview.state());
            assertEquals(List.of(true, false), overview.devices().stream().map(DeviceSync::connected).toList());

            for (Device started : List.of(device, computer, stranger))
                started.startNetwork(NetworkConfig.loopback());
            var info = computer.network().self();
            device.network().peerFound(info);
            device.network().peerFound(stranger.network().self());
            waitFor(() -> status.syncOverview(alice).state() == State.CONNECTED
                    && status.syncOverview(alice).unknown() == 1);
            overview = status.syncOverview(alice);
            assertEquals(1, overview.connectedDevices());
            assertNotNull(overview.lastSynchronized());
            assertEquals(List.of(), overview.others());

            computer.stopNetwork();
            waitFor(() -> status.syncOverview(alice).state() == State.NOT_CONNECTED);
            assertNull(status.syncOverview(alice).devices().get(1).problem());

            device.network().syncNow();
            waitFor(() -> status.syncOverview(alice).state() == State.PROBLEM);
            var problem = status.syncOverview(alice).devices().get(1).problem();
            assertEquals(SyncProblem.Kind.UNREACHABLE, problem.kind());
            assertNotNull(problem.nextAttempt());
            // the hint only appears if it keeps failing
            long now = System.currentTimeMillis();
            long later = now + Duration.ofMinutes(3).toMillis();
            assertEquals(Optional.of(new StatusHint.SingleDevice()), status.hint(alice, true, true, now));
            var failing = assertInstanceOf(StatusHint.SyncFailing.class,
                    status.hint(alice, true, true, later).orElseThrow());
            assertEquals("Computer at home", failing.device());
            assertEquals(SyncProblem.Kind.UNREACHABLE, failing.problem().kind());

            // it has not answered since, but the profile contains its device ID
            device.stopNetwork();
            device.startNetwork(NetworkConfig.loopback());
            device.network().peerFound(info);
            waitFor(() -> status.syncOverview(alice).state() == State.PROBLEM);
            assertNotNull(status.syncOverview(alice).devices().get(1).problem());
            assertEquals(List.of(), status.syncOverview(alice).unknownProblems());

            // no longer announced
            device.network().peerLost(info);
            assertEquals(State.NOT_CONNECTED, status.syncOverview(alice).state());
            assertEquals(Optional.of(new StatusHint.SingleDevice()), status.hint(alice, true, true, later));

            computer.startNetwork(NetworkConfig.loopback());
            device.network().peerFound(computer.network().self());
            waitFor(() -> status.syncOverview(alice).state() == State.CONNECTED);
            assertNull(status.syncOverview(alice).devices().get(1).problem());
        }
    }
}
