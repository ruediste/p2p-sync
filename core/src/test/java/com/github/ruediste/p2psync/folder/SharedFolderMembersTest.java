package com.github.ruediste.p2psync.folder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.proto.Sharing.SharedUnitMemberSetOperationProto;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo.State;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;

/**
 * Tests sharing a folder with other profiles. Each has a device of its own, which
 * synchronize automatically while they are connected.
 */
@Tag("integration") // takes longer than a second
class SharedFolderMembersTest {
    @TempDir
    Path tempDir;

    private final List<Device> devices = new ArrayList<>();
    private Device a;
    private Device b;
    private Device c;
    private ProfileId alice;
    private ProfileId bob;
    private ProfileId carol;
    private FullGuid folder;

    @BeforeEach
    void setUp() {
        a = start("a");
        b = start("b");
        c = start("c");
        alice = a.createProfile("Alice");
        bob = b.createProfile("Bob");
        carol = c.createProfile("Carol");
        folder = a.folders.create(alice, "Documents");
        connect();
    }

    @AfterEach
    void tearDown() {
        for (Device device : devices) {
            assertNull(device.haltedBy());
            String path = device.databaseFile().toString();
            device.close();
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, path);
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private Device start(String name) {
        var device = new Device();
        devices.add(device);
        device.start(tempDir.resolve(name + ".db").toString());
        startNetwork(device);
        return device;
    }

    private static void startNetwork(Device device) {
        device.startNetwork(NetworkConfig.loopback().withLogMaintenanceDelay(Duration.ofMillis(100)));
    }

    private void connect() {
        for (Device device : devices) {
            for (Device other : devices) {
                if (device != other && device.network() != null && other.network() != null)
                    device.network().peerFound(other.network().self());
            }
        }
    }

    private void disconnect() {
        devices.forEach(Device::stopNetwork);
    }

    private void reconnect(Device... connected) {
        for (Device device : connected)
            startNetwork(device);
        connect();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    private void accept(Device device, ProfileId profile) throws InterruptedException {
        waitFor(() -> invite(device, profile) != null);
        device.folders.accept(profile, invite(device, profile));
    }

    /** The latest invitation received, {@code null} if there is none. */
    private static SharedUnitInvitation invite(Device device, ProfileId profile) {
        return device.read(() -> device.profileSyncUnit(profile).messages.inbox(null, 10)).stream()
                .flatMap(message -> message.message().attachments().stream())
                .filter(InviteAttachment.class::isInstance).map(attachment -> ((InviteAttachment) attachment).invite())
                .findFirst().orElse(null);
    }

    private void join(Device device, ProfileId profile, SharedUnitRole role) throws InterruptedException {
        a.folders.invite(alice, folder, profile, role, "");
        accept(device, profile);
        waitFor(() -> state(device, profile) == State.AVAILABLE);
    }

    private State state(Device device, ProfileId profile) {
        return device.folders.list(profile).stream().filter(info -> info.id().equals(folder)).findFirst()
                .map(SharedUnitInfo::state).orElse(null);
    }

    private SharedUnitRole role(Device device, ProfileId profile) {
        return device.read(() -> {
            var unit = device.findFolder(folder);
            return unit == null ? null : unit.members.role(profile);
        });
    }

    private List<String> names(Device device) {
        return device.read(() -> {
            var unit = device.findFolder(folder);
            return unit == null ? List.of()
                    : unit.files.list(SharedFolderStore.ROOT, -1, 100).stream().map(SharedFolderEntry::name).sorted()
                    .toList();
        });
    }

    private void createDirectory(Device device, ProfileId profile, String name) {
        device.modify(() -> device.findFolder(folder).files.createDirectory(profile, SharedFolderStore.ROOT, name));
    }

    /**
     * Invites two profiles as editor and viewer. Verifies that both get the files
     * under
     * the name of the inviter, that the changes of the editor arrive at all, and
     * that the viewer can change neither files nor members. After changing the
     * roles,
     * the changes of the former viewer are accepted, those of the former editor are
     * not.
     */
    @Test
    void rolesLimitChanges() throws Exception {
        createDirectory(a, alice, "1");
        join(b, bob, SharedUnitRole.EDITOR);
        join(c, carol, SharedUnitRole.VIEWER);
        assertEquals("Documents", c.folders.list(carol).getFirst().label());
        assertEquals(List.of("1"), names(c));
        createDirectory(b, bob, "2");
        for (Device device : devices)
            waitFor(() -> names(device).equals(List.of("1", "2")));
        waitUntilKnown();
        assertThrows(IllegalStateException.class, () -> createDirectory(c, carol, "3"));
        assertThrows(IllegalArgumentException.class, () -> c.folders.setRole(carol, folder, carol,
                SharedUnitRole.EDITOR));
        assertThrows(IllegalArgumentException.class, () -> b.folders.removeMember(bob, folder, carol));
        assertThrows(IllegalArgumentException.class, () -> a.folders.setRole(alice, folder, alice,
                SharedUnitRole.VIEWER));

        // pretends to be allowed to make a change
        c.modify(() -> c.findFolder(folder)
                .record(SharedFolderOperations.create(new FullGuid(c.findFolder(folder).participantId, 1),
                        SharedFolderStore.ROOT, "forged", true, false, 1, null, null), carol, null));
        c.modify(() -> c.findFolder(folder).recordSetMember(carol, SharedUnitMemberSetOperationProto
                .newBuilder().setProfileId(carol.toProto()).setRole(SharedUnitRole.MANAGER.toProto()).build()));
        assertEquals(List.of("1", "2"), names(c));
        // otherwise, the changes above could get a later timestamp than the new role
        var clocks = c.read(() -> c.findFolder(folder).receivedClocks());
        waitFor(() -> clocks.entrySet().stream().allMatch(entry -> a
                .read(() -> a.findFolder(folder).receivedClock(entry.getKey())) >= entry.getValue()));

        a.folders.setRole(alice, folder, carol, SharedUnitRole.EDITOR);
        a.folders.setRole(alice, folder, bob, SharedUnitRole.VIEWER);
        waitFor(() -> role(c, carol) == SharedUnitRole.EDITOR && role(b, bob) == SharedUnitRole.VIEWER);
        assertThrows(IllegalStateException.class, () -> createDirectory(b, bob, "4"));
        createDirectory(c, carol, "5");
        for (Device device : devices)
            waitFor(() -> names(device).equals(List.of("1", "2", "5")));
        assertEquals(3, a.folders.members(alice, folder).size());
        for (var member : a.folders.members(alice, folder))
            assertEquals(1, member.devices().size());
    }

    /**
     * Joins while the device of the inviting profile is not available. Verifies that the
     * folder is retrieved from another member.
     */
    @Test
    void joiningFromAnotherMember() throws Exception {
        createDirectory(a, alice, "1");
        join(b, bob, SharedUnitRole.EDITOR);
        a.folders.invite(alice, folder, carol, SharedUnitRole.EDITOR, "");
        waitFor(() -> invite(c, carol) != null && role(b, carol) != null);
        a.stopNetwork();
        accept(c, carol);
        waitFor(() -> state(c, carol) == State.AVAILABLE);
        assertEquals(List.of("1"), names(c));
        reconnect(a);
        createDirectory(c, carol, "2");
        waitFor(() -> names(a).equals(List.of("1", "2")));
    }

    /**
     * Two devices of the same profile accept the same invitation. Verifies that the
     * folder
     * is available on both, and that it is only in the list once.
     */
    @Test
    void acceptingOnTwoDevices() throws Exception {
        Device b2 = start("b2");
        b2.importAccessKey(b.exportAccessKey(bob));
        connect();
        waitFor(() -> b2.hasProfileSyncUnit(bob));
        a.folders.invite(alice, folder, bob, SharedUnitRole.EDITOR, "");
        accept(b, bob);
        accept(b2, bob);
        waitFor(() -> state(b, bob) == State.AVAILABLE && state(b2, bob) == State.AVAILABLE);
        assertEquals(1, b2.folders.list(bob).size());
        createDirectory(b2, bob, "1");
        waitFor(() -> names(a).equals(List.of("1")));
        waitFor(() -> a.folders.members(alice, folder).stream()
                .anyMatch(member -> member.profile().equals(bob) && member.devices().size() == 2));
    }

    /**
     * Removes a member while its device is offline and changes files. Verifies that
     * the
     * device keeps its files read-only, and does not get further changes, and that
     * the
     * others do not wait for it. After being invited again, the copy is only
     * replaced once the user agrees, also after a restart. Then the device has the
     * current files, and the changes made while offline are lost.
     */
    @Test
    void memberIsRemovedAndReturns() throws Exception {
        createDirectory(a, alice, "1");
        join(b, bob, SharedUnitRole.EDITOR);
        join(c, carol, SharedUnitRole.EDITOR);
        disconnect();
        createDirectory(b, bob, "offline");
        a.folders.removeMember(alice, folder, bob);
        createDirectory(a, alice, "2");
        reconnect(a, b, c);
        waitFor(() -> state(b, bob) == State.EXCLUDED);
        waitFor(() -> names(c).equals(List.of("1", "2")));
        assertEquals(List.of("1", "offline"), names(b));
        assertEquals(List.of("1", "2"), names(a));
        assertThrows(IllegalStateException.class, () -> createDirectory(b, bob, "3"));
        waitFor(() -> a.read(() -> a.findFolder(folder).participants()).size() == 2);
        assertEquals(List.of(), b.folders.members(bob, folder));
        assertFalse(b.folders.isAccepted(bob, invite(b, bob)));

        a.folders.invite(alice, folder, bob, SharedUnitRole.EDITOR, "");
        syncUntil(b, () -> state(b, bob) == State.REPLACEABLE);
        assertEquals(List.of("1", "offline"), names(b));
        assertFalse(b.folders.isAccepted(bob, invite(b, bob)));
        assertTrue(b.folders.needsReplacementConfirmation(folder));
        String path = b.databaseFile().toString();
        b.close();
        devices.remove(b);
        b = new Device();
        devices.add(b);
        b.start(path);
        assertEquals(State.REPLACEABLE, state(b, bob));
        assertEquals(List.of("1", "offline"), names(b));
        reconnect(b);

        b.folders.replaceCopy(folder);
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        createDirectory(b, bob, "3");
        for (Device device : devices)
            waitFor(() -> names(device).equals(List.of("1", "2", "3")));
    }

    /**
     * Removes a device, but not its profile, twice. Verifies that it joins again without
     * asking if its changes have been received. Otherwise, it keeps its files
     * read-only until the user agrees, also if it contacts the others several times
     * and after the removal has been completed.
     */
    @Test
    void removedDeviceAsksBeforeLosingChanges() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        join(c, carol, SharedUnitRole.EDITOR);
        createDirectory(b, bob, "1");
        for (Device device : devices)
            waitFor(() -> names(device).equals(List.of("1")));
        waitUntilKnown();
        var first = participantId(b);
        disconnect();
        removeParticipant(first);
        reconnect(a, b, c);
        syncUntil(b, () -> {
            var current = participantId(b);
            return current != null && !current.equals(first) && state(b, bob) == State.AVAILABLE;
        });
        assertEquals(List.of("1"), names(b));
        waitUntilKnown();

        var second = participantId(b);
        disconnect();
        createDirectory(b, bob, "offline");
        removeParticipant(second);
        createDirectory(a, alice, "2");
        reconnect(a, b, c);
        syncUntil(b, () -> state(b, bob) == State.REPLACEABLE);
        syncUntil(b, () -> !hasOperations(b));
        for (int i = 0; i < 5; i++) {
            b.network().syncCtrl.syncNow();
            Thread.sleep(100);
        }
        assertEquals(State.REPLACEABLE, state(b, bob));
        assertEquals(second, participantId(b));
        assertEquals(List.of("1", "offline"), names(b));
        assertThrows(IllegalStateException.class, () -> createDirectory(b, bob, "3"));

        b.folders.replaceCopy(folder);
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        createDirectory(b, bob, "3");
        for (Device device : devices)
            waitFor(() -> names(device).equals(List.of("1", "2", "3")));
    }

    /**
     * Removes a device which can afterwards only reach a member who did not invite
     * its profile. Verifies that it joins again using the device of this member, which it
     * only knows from its previous copy of the folder.
     */
    @Test
    void removedDeviceJoinsAgainUsingOtherMember() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        join(c, carol, SharedUnitRole.EDITOR);
        createDirectory(b, bob, "1");
        for (Device device : devices)
            waitFor(() -> names(device).equals(List.of("1")));
        waitUntilKnown();
        var previous = participantId(b);
        disconnect();
        removeParticipant(previous);
        reconnect(a, c);
        waitFor(() -> c.read(() -> c.findFolder(folder).participants().stream()
                .noneMatch(device -> device.id().equals(previous) && !device.removing())));
        a.stopNetwork();
        reconnect(b);
        syncUntil(b, () -> {
            var current = participantId(b);
            return current != null && !current.equals(previous) && state(b, bob) == State.AVAILABLE;
        });
        assertEquals(List.of("1"), names(b));
    }

    /**
     * A manager removes the device of a member, while another one removes this
     * manager. The device of the member only learns about the latter, and is then
     * rejected by the device of the removed manager, which it does not accept as
     * supplier. Verifies that it does not wait for this device, but joins again using
     * the one of the remaining manager.
     */
    @Test
    void removedDeviceJoinsAgainAfterRejectionByRemovedMember() throws Exception {
        // the invitation of Carol must not contain Bob, as he would be accepted then
        join(c, carol, SharedUnitRole.EDITOR);
        join(b, bob, SharedUnitRole.MANAGER);
        // stays offline afterwards, so the removal of Bob is not completed and his
        // device is still asked
        Device d = start("d");
        ProfileId dave = d.createProfile("Dave");
        connect();
        join(d, dave, SharedUnitRole.VIEWER);
        waitUntilKnown();
        var previous = participantId(c);
        disconnect();
        b.modify(() -> b.findFolder(folder).removeParticipant(previous, bob));
        // the removal of Bob gets a later timestamp, so both are effective
        for (int i = 0; i < 20; i++)
            createDirectory(a, alice, "a" + i);
        a.folders.removeMember(alice, folder, bob);
        reconnect(a, c);
        waitFor(() -> role(c, bob) == null);
        a.stopNetwork();
        assertEquals(previous, participantId(c));

        // only answers requests, otherwise it could learn about the removal of Bob first
        b.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        connect();
        syncUntil(c, () -> state(c, carol) == State.JOINING);
        assertFalse(c.read(() -> c.findAnyUnit(folder).supplyingProfiles().contains(bob)));
        // the device of Bob rejects the one of Carol until it learns that he was removed
        b.stopNetwork();
        reconnect(a, b);
        syncUntil(b, () -> state(b, bob) == State.EXCLUDED);
        syncUntil(c, () -> state(c, carol) == State.AVAILABLE);
        assertEquals(names(a), names(c));
        createDirectory(c, carol, "c");
        waitFor(() -> names(a).contains("c"));
        // the previous participant is removed as well
        waitFor(() -> a.read(() -> a.findFolder(folder).participants()).stream()
                .noneMatch(participant -> participant.id().equals(previous) && !participant.removing()));
    }

    /**
     * Removes a member and adds the profile again while the device is offline, so it
     * never learns that the profile was not a member. Verifies that it still asks
     * before its changes are lost.
     */
    @Test
    void deviceOfflineDuringRemovalAndInvitationAsks() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        waitFor(() -> a.read(() -> a.findFolder(folder).participants().size()) == 2);
        disconnect();
        createDirectory(b, bob, "offline");
        a.folders.removeMember(alice, folder, bob);
        a.folders.invite(alice, folder, bob, SharedUnitRole.EDITOR, "");
        reconnect(a, b);
        syncUntil(b, () -> state(b, bob) == State.REPLACEABLE);
        assertEquals(List.of("offline"), names(b));
        b.folders.replaceCopy(folder);
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        assertEquals(List.of(), names(b));
    }

    /** {@code null} while the folder is not available, also while joining it again. */
    private ParticipantId participantId(Device device) {
        return device.read(() -> {
            var unit = device.findFolder(folder);
            return unit == null ? null : unit.participantId;
        });
    }

    private void removeParticipant(ParticipantId author) {
        a.modify(() -> a.findFolder(folder).removeParticipant(author, alice));
    }

    /** Synchronizes repeatedly, as an excluded device is not notified. */
    private static void syncUntil(Device device, BooleanSupplier condition) throws InterruptedException {
        waitFor(() -> {
            device.network().syncCtrl.syncNow();
            return condition.getAsBoolean();
        });
    }

    /**
     * Waits until each device knows all others. A removal does not have to be
     * confirmed by those which are not known.
     */
    private void waitUntilKnown() throws InterruptedException {
        for (Device device : devices)
            waitFor(() -> device.read(() -> device.findFolder(folder).participants().size()) == devices.size());
    }

    private boolean hasOperations(Device device) {
        return device.read(() -> device.findFolder(folder).operations.log.higherKey(null) != null);
    }

    /**
     * Removes a member while another one is offline. Verifies that the excluded
     * device
     * keeps its operations until all others have confirmed the removal, and only
     * the current state afterwards. As all its changes have been published, it
     * joins again without asking after the next invitation.
     */
    @Test
    void historyIsRemovedOnceRemovalIsCompleted() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        join(c, carol, SharedUnitRole.EDITOR);
        createDirectory(b, bob, "1");
        for (Device device : devices)
            waitFor(() -> names(device).equals(List.of("1")));
        waitUntilKnown();
        c.stopNetwork();
        a.folders.removeMember(alice, folder, bob);
        syncUntil(b, () -> state(b, bob) == State.EXCLUDED);
        for (int i = 0; i < 5; i++) {
            b.network().syncCtrl.syncNow();
            Thread.sleep(100);
        }
        assertTrue(hasOperations(b));
        reconnect(c);
        syncUntil(b, () -> !hasOperations(b));
        assertEquals(List.of("1"), names(b));
        assertEquals(State.EXCLUDED, state(b, bob));
        assertFalse(b.folders.needsReplacementConfirmation(folder));

        createDirectory(a, alice, "2");
        a.folders.invite(alice, folder, bob, SharedUnitRole.EDITOR, "");
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        assertEquals(List.of("1", "2"), names(b));
    }

    /**
     * A manager removes a member after having been removed by a third one, without
     * knowing it. Verifies that the device of the member is excluded at first, but
     * takes part again after it has received the earlier removal, including its
     * change nobody has received.
     */
    @Test
    void earlierRemovalCancelsExclusion() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        join(c, carol, SharedUnitRole.MANAGER);
        waitUntilKnown();
        disconnect();
        c.folders.removeMember(carol, folder, alice);
        // the second removal gets a later timestamp
        for (int i = 0; i < 20; i++)
            createDirectory(a, alice, "a" + i);
        a.folders.removeMember(alice, folder, bob);
        createDirectory(b, bob, "b");
        reconnect(a, b);
        syncUntil(b, () -> state(b, bob) == State.EXCLUDED);
        a.stopNetwork();
        reconnect(c);
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        waitFor(() -> names(c).equals(List.of("b")));
        createDirectory(b, bob, "c");
        waitFor(() -> names(c).equals(List.of("b", "c")));
    }

    /**
     * Two managers remove each other while they are not connected. Verifies that
     * only
     * the first removal has an effect, on all devices.
     */
    @Test
    void managersRemoveEachOther() throws Exception {
        join(b, bob, SharedUnitRole.MANAGER);
        join(c, carol, SharedUnitRole.VIEWER);
        waitUntilKnown();
        disconnect();
        a.folders.removeMember(alice, folder, bob);
        b.folders.removeMember(bob, folder, alice);
        reconnect(a, b, c);
        waitFor(() -> {
            // the excluded one is not notified, but finds out in its next cycle
            a.network().syncCtrl.syncNow();
            b.network().syncCtrl.syncNow();
            return state(a, alice) == State.EXCLUDED || state(b, bob) == State.EXCLUDED;
        });
        boolean aliceRemains = state(b, bob) == State.EXCLUDED;
        Device remaining = aliceRemains ? a : b;
        ProfileId manager = aliceRemains ? alice : bob;
        ProfileId removed = aliceRemains ? bob : alice;
        for (Device device : List.of(remaining, c))
            waitFor(() -> role(device, removed) == null && role(device, manager) == SharedUnitRole.MANAGER);
        createDirectory(remaining, manager, "1");
        waitFor(() -> names(c).equals(List.of("1")));
        assertEquals(State.AVAILABLE, state(remaining, manager));
    }

    /**
     * A member removes the folder. Verifies that it disappears from the device, and
     * that the profile is not a member anymore. The only manager cannot do so while
     * there are others.
     */
    @Test
    void memberLeaves() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        join(c, carol, SharedUnitRole.EDITOR);
        assertThrows(IllegalArgumentException.class, () -> a.folders.remove(alice, folder));
        b.folders.remove(bob, folder);
        waitFor(() -> b.read(() -> b.allFolders().findAny().isEmpty()));
        for (Device device : List.of(a, c))
            waitFor(() -> role(device, bob) == null);
        a.folders.setRole(alice, folder, carol, SharedUnitRole.MANAGER);
        waitFor(() -> role(c, carol) == SharedUnitRole.MANAGER);
        a.folders.remove(alice, folder);
        waitFor(() -> role(c, alice) == null);
        waitFor(() -> a.read(() -> a.allFolders().findAny().isEmpty()));
        createDirectory(c, carol, "1");
        assertEquals(List.of("1"), names(c));
    }

    /**
     * Two members use the same device. Verifies that both can change files there.
     * After
     * one of them has been removed, the other one still gets changes, and only the
     * removed one does not see the folder anymore.
     */
    @Test
    void twoMembersOnOneDevice() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        var dave = b.createProfile("Dave");
        a.folders.invite(alice, folder, dave, SharedUnitRole.EDITOR, "");
        accept(b, dave);
        waitFor(() -> b.read(() -> b.findFolder(folder).canWrite(dave)));
        createDirectory(b, dave, "dave");
        createDirectory(b, bob, "bob");
        waitFor(() -> names(a).equals(List.of("bob", "dave")));
        a.folders.removeMember(alice, folder, bob);
        waitFor(() -> state(b, bob) == State.EXCLUDED);
        createDirectory(a, alice, "a");
        waitFor(() -> names(b).equals(List.of("a", "bob", "dave")));
        createDirectory(b, dave, "x");
        waitFor(() -> names(a).equals(List.of("a", "bob", "dave", "x")));
        assertEquals(State.AVAILABLE, state(b, dave));
        assertThrows(IllegalStateException.class, () -> createDirectory(b, bob, "y"));
        b.folders.remove(dave, folder);
        waitFor(() -> role(a, dave) == null);
    }
}
