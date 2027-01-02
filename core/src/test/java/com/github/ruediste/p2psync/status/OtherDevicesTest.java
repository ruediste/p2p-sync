package com.github.ruediste.p2psync.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.contact.ContactCode;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
import com.github.ruediste.p2psync.status.OtherDevices.State;

/** Tests {@link StatusService#otherDevices} and {@link StatusService#syncNow}. */
class OtherDevicesTest {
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
     * Uses a profile on a single device, and adds another one which is connected, switched off,
     * and then announced in the network although it cannot be reached. Verifies that these four
     * are different states, that the device is named, also if it has not answered since the
     * network was started, and that synchronizing tells with which device it is tried. A stranger
     * in the network must not be taken for a device of the user.
     */
    @Test
    void missingSwitchedOffAndFailingAreDistinguished() throws Exception {
        try (Device device = new Device(); Device computer = new Device(); Device stranger = new Device()) {
            device.start(tempDir.resolve("device.db").toString(), "Phone");
            computer.start(tempDir.resolve("computer.db").toString(), "Computer at home");
            stranger.start(tempDir.resolve("stranger.db").toString(), "Unknown");
            stranger.createProfile("Mallory");
            var alice = device.createProfile("Alice");
            var status = device.status;
            assertEquals(State.SINGLE_DEVICE, status.otherDevices(alice).state());
            assertEquals(SyncOverview.State.SINGLE_DEVICE, status.syncOverview(alice).state());
            for (Device started : List.of(device, computer, stranger))
                started.startNetwork(NetworkConfig.loopback());
            device.network().peerFound(stranger.network().self());
            waitFor(() -> status.syncOverview(alice).unknown() == 1);
            var request = status.syncNow(alice);
            assertEquals(State.SINGLE_DEVICE, request.own().state());
            assertEquals(0, request.others());

            TestDevices.importAndJoin(computer, device.exportAccessKey(alice), device);
            var others = status.otherDevices(alice);
            assertEquals(State.NOT_REACHABLE, others.state());
            assertEquals("Computer at home", others.devices().getFirst().device().name());
            assertNull(others.devices().getFirst().owner());
            assertEquals(List.of(), status.syncNow(alice).requested());

            var info = computer.network().self();
            device.network().peerFound(info);
            waitFor(() -> status.otherDevices(alice).state() == State.CONNECTED
                    && status.syncOverview(alice).lastSynchronized() != null);
            assertEquals(1, status.otherDevices(alice).connected());
            assertEquals(1, status.syncNow(alice).requested().size());

            computer.stopNetwork();
            device.stopNetwork();
            assertEquals(State.NO_NETWORK, status.otherDevices(alice).state());
            assertEquals(State.NO_NETWORK, status.syncNow(alice).own().state());
            device.startNetwork(NetworkConfig.loopback());
            assertEquals(State.NOT_REACHABLE, status.otherDevices(alice).state());
            device.network().peerFound(info);
            waitFor(() -> status.otherDevices(alice).state() == State.FAILING);
            assertEquals(1, status.syncNow(alice).requested().size());
            device.network().peerLost(info);
            assertEquals(State.NOT_REACHABLE, status.otherDevices(alice).state());
        }
    }

    /**
     * Shares a folder with somebody else, and then uses the profile on a second device which has
     * not joined the folder. Verifies that the device of the member counts and is described with
     * its owner, whether it is connected or not, and that a folder which is not shared is only
     * on this device.
     */
    @Test
    void devicesOfMembersCountForFolders() throws Exception {
        try (Device device = new Device(); Device friend = new Device(); Device computer = new Device()) {
            device.start(tempDir.resolve("device.db").toString(), "Phone");
            friend.start(tempDir.resolve("friend.db").toString(), "Phone of Bob");
            computer.start(tempDir.resolve("computer.db").toString(), "Computer at home");
            var alice = device.createProfile("Alice");
            var bob = friend.createProfile("Bob");
            device.modify(() -> device.profileSyncUnit(alice).contacts.add(new ContactCode(bob, "Bob")));
            var folder = device.folders.create(alice, "Documents");
            var status = device.status;
            assertEquals(State.SINGLE_DEVICE, status.otherDevices(folder, alice).state());
            device.startNetwork(NetworkConfig.loopback());
            friend.startNetwork(NetworkConfig.loopback());
            device.network().peerFound(friend.network().self());
            friend.network().peerFound(device.network().self());
            device.folders.invite(alice, folder, bob, SharedUnitRole.EDITOR, "");
            waitFor(() -> !friend.read(() -> friend.profileSyncUnit(bob).messages.inbox(null, 1)).isEmpty());
            var invite = (InviteAttachment) friend.read(() -> friend.profileSyncUnit(bob).messages.inbox(null, 1))
                    .getFirst().message().attachments().getFirst();
            friend.folders.accept(bob, invite.invite());
            waitFor(() -> status.otherDevices(folder, alice).state() == State.CONNECTED);
            var other = status.otherDevices(folder, alice).devices().getFirst();
            assertEquals("Phone of Bob", other.device().name());
            assertEquals("Bob", other.owner().name());
            // the profile itself is not on the device of the member
            assertEquals(State.SINGLE_DEVICE, status.otherDevices(alice).state());
            assertEquals(1, status.syncNow(alice).others());

            var info = friend.network().self();
            friend.stopNetwork();
            device.network().peerLost(info);
            waitFor(() -> status.otherDevices(folder, alice).state() == State.NOT_REACHABLE);
            assertFalse(status.otherDevices(folder, alice).devices().getFirst().failing());

            TestDevices.importAndJoin(computer, device.exportAccessKey(alice), device);
            var second = device.folders.create(alice, "Notes");
            assertEquals(State.ONLY_HERE, status.otherDevices(second, alice).state());
        }
    }
}
