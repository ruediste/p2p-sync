package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.message.MessageBox;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;

/**
 * Tests devices leaving a sync unit, and removing lost ones, with devices connected
 * over loopback TCP.
 */
public class ParticipantRemovalTest {
    @TempDir
    Path tempDir;

    private final Map<String, Device> devices = new LinkedHashMap<>();
    private ProfileId alice;
    private byte[] aliceAccessKey;

    @AfterEach
    void tearDown() {
        devices.values().forEach(Device::close);
        for (String name : devices.keySet()) {
            var storage = new DataStorage();
            new DeviceState(storage); // registers the root handles required by the check
            var report = StorageCheck.check(storage, file(name));
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private String file(String name) {
        return tempDir.resolve(name + ".db").toString();
    }

    /** Starts a device, or restarts it. */
    private Device restart(String name) {
        Device previous = devices.get(name);
        if (previous != null)
            previous.close();
        Device device = new Device();
        devices.put(name, device);
        device.start(file(name));
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    /**
     * Starts a device hosting alice, which joins using the source. The first one
     * creates the profile.
     */
    private Device start(String name, Device source) {
        Device device = restart(name);
        if (source == null) {
            alice = device.createProfile("Alice");
            aliceAccessKey = device.exportAccessKey(alice);
        } else {
            device.importAccessKey(aliceAccessKey);
            sync(device, source);
            assertTrue(device.hasProfileSyncUnit(alice));
        }
        return device;
    }

    private static Connection connect(Device device, Device peer) {
        device.network().peerFound(peer.network().self());
        return device.network().connect(peer.network().self().getPeerId());
    }

    private static void sync(Device target, Device source) {
        assertTrue(target.network().sync.retrieveAll(connect(target, source), () -> false));
        assertNull(target.blockedBy());
    }

    private static void acknowledge(Device device) {
        device.network().sync.acknowledgeAll();
    }

    /**
     * Exchanges operations and acknowledgments between all devices until nothing
     * changes anymore.
     */
    private void settle(Device... devices) {
        for (int i = 0; i < 20; i++) {
            var before = clocks(devices);
            for (Device target : devices) {
                for (Device source : devices) {
                    if (source != target)
                        sync(target, source);
                }
                acknowledge(target);
            }
            if (before.equals(clocks(devices)))
                return;
        }
        throw new AssertionError("The devices still exchange operations");
    }

    private Map<ParticipantId, Map<ParticipantId, Long>> clocks(Device... devices) {
        var result = new HashMap<ParticipantId, Map<ParticipantId, Long>>();
        for (Device device : devices)
            device.read(() -> result.put(participantId(device), unit(device).receivedClocks()));
        return result;
    }

    private ProfileSyncUnit unit(Device device) {
        return device.findAnyProfileSyncUnit(alice);
    }

    private ParticipantId participantId(Device device) {
        return unit(device).participantId;
    }

    private void remove(Device device, ParticipantId removed) {
        device.modify(() -> unit(device).removeParticipant(removed, alice));
    }

    private void createContact(Device device, String name) {
        device.modify(() -> unit(device).contacts.create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private List<String> contacts(Device device) {
        return device.read(() -> unit(device).contacts.list().stream().map(c -> c.data().getFirstName()).sorted()
                .toList());
    }

    private List<ParticipantId> activeParticipants(Device device) {
        return device.read(() -> unit(device).participantStore.active());
    }

    private String describeDevices(Device device) {
        return device.read(() -> TestSyncUnits.describeDevices(unit(device)));
    }

    private void assertSame(Device... devices) {
        for (Device device : devices) {
            assertEquals(contacts(devices[0]), contacts(device));
            assertEquals(describeDevices(devices[0]), describeDevices(device));
            assertEquals(devices.length, activeParticipants(device).size());
        }
    }

    // ------------------------------------------------------------------
    // Leaving
    // ------------------------------------------------------------------

    /**
     * A device leaves after creating a contact. Verifies that it cannot record
     * anything anymore, that the profile is only removed once a notification shows
     * that
     * another device has received everything, also after a restart, that the others
     * do
     * not wait for it anymore, and that it can join again.
     */
    @Test
    void leavingDevicePassesOnItsChanges() {
        Device a = start("a", null);
        Device b = start("b", a);
        Device c = start("c", a);
        createContact(c, "last");
        c.modify(() -> unit(c).leave());
        assertFalse(c.hasProfileSyncUnit(alice));
        assertThrows(IllegalStateException.class, () -> c.profileSyncUnit(alice));
        notifyClocks(c, a);
        assertTrue(c.findAnyProfileSyncUnit(alice) != null);

        Device c2 = restart("c");
        sync(a, c2);
        notifyClocks(c2, a);
        assertNull(c2.findAnyProfileSyncUnit(alice));
        assertTrue(c2.profileConfigurations().isEmpty());
        settle(a, b);
        assertEquals(List.of("last"), contacts(b));
        assertSame(a, b);
        a.network().sync.truncateAll();
        assertTrue(a.read(() -> TestSyncUnits.operations(unit(a)).size()) < 5);

        c2.importAccessKey(aliceAccessKey);
        sync(c2, b);
        settle(a, b, c2);
        assertSame(a, b, c2);
    }

    /** Tells a device what another one has received. */
    private void notifyClocks(Device device, Device peer) {
        var clocks = peer.read(() -> unit(peer).receivedClocks());
        device.network().sync.removeAfterLeaving(UnitChangedProto.newBuilder()
                .setUnitId(ProfileSyncUnit.syncUnitId(alice).toProto())
                .addAllClocks(AuthorClocksHelper.toProto(clocks)).build());
    }

    // ------------------------------------------------------------------
    // Removing
    // ------------------------------------------------------------------

    /**
     * A lost device has sent an operation to one of the others only. Verifies that
     * the
     * removal is completed once both others have confirmed it, that both have the
     * operation then, and that operations are removed from the log without waiting
     * for the lost device.
     */
    @Test
    void operationsOfRemovedDeviceReachAllOthers() {
        Device a = start("a", null);
        Device b = start("b", a);
        Device lost = start("lost", a);
        settle(a, b, lost);
        createContact(lost, "1");
        sync(a, lost);
        createContact(lost, "2");
        sync(b, lost);
        ParticipantId removed = participantId(lost);
        lost.close();
        createContact(a, "a");

        remove(a, removed);
        assertEquals(List.of(removed), a.read(() -> unit(a).participantStore.removing()));
        acknowledge(a);
        sync(b, a);
        sync(a, b);
        // b has not confirmed yet
        assertEquals(List.of(removed), a.read(() -> unit(a).participantStore.removing()));
        settle(a, b);
        assertEquals(List.of(), a.read(() -> unit(a).participantStore.removing()));
        assertEquals(List.of("1", "2", "a"), contacts(a));
        assertSame(a, b);
        for (Device device : List.of(a, b)) {
            device.network().sync.truncateAll();
            assertTrue(device.read(() -> TestSyncUnits.operations(unit(device)).size()) < 5);
        }
    }

    /**
     * A removed device returns with changes nobody has received, among them a message
     * with a file, and one which only one of the others has received. Verifies that
     * it neither passes on operations to a device knowing the removal, nor receives
     * any, but joins again with a new participant id, also if it is restarted before
     * this has been completed. In the end, all devices have the change another device
     * has received and the one made after joining, but not the others.
     */
    @Test
    void newChangesOfReturningDeviceAreDropped() throws Exception {
        Device a = start("a", null);
        Device b = start("b", a);
        Device c = start("c", a);
        createContact(c, "received");
        sync(b, c);
        createContact(c, "new");
        Path file = Files.write(tempDir.resolve("file"), new byte[100_000]);
        var message = TestMessages.send(c, alice, alice, "text", List.of(file));
        ParticipantId previous = participantId(c);
        remove(a, previous);
        sync(a, c);
        assertEquals(List.of(), contacts(a));

        c.network().sync.retrieveAll(connect(c, a), () -> false);
        assertNotEquals(previous, participantId(c));
        Device c2 = restart("c");
        settle(a, b, c2);
        assertEquals(List.of("received"), contacts(a));
        createContact(c2, "after");
        settle(a, b, c2);
        assertEquals(List.of("after", "received"), contacts(a));
        assertSame(a, b, c2);
        for (Device device : List.of(a, b, c2))
            assertFalse(device.read(() -> unit(device).messages.contains(MessageBox.INBOX, message.key())));
    }

    /**
     * Two devices remove each other without being connected. Verifies that only the
     * one whose removal is later joins again, and that only its changes are lost.
     */
    @Test
    void devicesRemoveEachOther() {
        Device a = start("a", null);
        Device b = start("b", a);
        settle(a, b);
        ParticipantId participantA = participantId(a);
        ParticipantId participantB = participantId(b);
        createContact(b, "b1");
        remove(a, participantB);
        remove(b, participantA);
        createContact(a, "a");
        createContact(b, "b2");
        acknowledge(a);
        acknowledge(b);
        sync(a, b);
        assertEquals(participantA, participantId(a));
        sync(b, a);
        assertNotEquals(participantB, participantId(b));
        settle(a, b);
        assertEquals(List.of("a"), contacts(a));
        assertSame(a, b);
    }

    /**
     * Two devices remove each other, and a third one receives both operations.
     * Verifies that only the first one takes effect.
     */
    @Test
    void onlyFirstOfMutualRemovalsTakesEffect() {
        Device a = start("a", null);
        Device b = start("b", a);
        Device c = start("c", a);
        settle(a, b, c);
        ParticipantId participantA = participantId(a);
        ParticipantId participantB = participantId(b);
        createContact(b, "b"); // so its removal is later
        remove(a, participantB);
        remove(b, participantA);
        sync(c, b);
        sync(c, a);
        assertTrue(activeParticipants(c).contains(participantId(c)));
        settle(a, b, c);
        assertEquals(participantA, participantId(a));
        assertNotEquals(participantB, participantId(b));
        assertEquals(List.of("b"), contacts(a));
        assertSame(a, b, c);
    }

    /**
     * While a device is being removed, a second one is lost, which has confirmed the
     * removal and received an operation of the first one nobody else has. Verifies
     * that the first removal is only completed after removing the second one too,
     * and
     * that the remaining devices have the same state.
     */
    @Test
    void secondDeviceIsLostDuringRemoval() {
        Device a = start("a", null);
        Device b = start("b", a);
        Device c = start("c", a);
        Device d = start("d", a);
        settle(a, b, c, d);
        createContact(d, "only c");
        sync(c, d);
        ParticipantId participantC = participantId(c);
        ParticipantId participantD = participantId(d);
        d.close();
        remove(a, participantD);
        sync(c, a);
        acknowledge(c);
        c.close();
        settle(a, b);
        assertEquals(List.of(participantD), a.read(() -> unit(a).participantStore.removing()));
        remove(b, participantC);
        settle(a, b);
        assertEquals(List.of(), a.read(() -> unit(a).participantStore.removing()));
        assertEquals(List.of(), contacts(a));
        assertSame(a, b);
    }

    /**
     * A device which does not know about its removal adds another one. Verifies that
     * both join again, and that changes made afterwards reach all devices.
     */
    @Test
    void deviceAddedByRemovedOneJoinsAgain() {
        Device a = start("a", null);
        Device b = start("b", a);
        settle(a, b);
        remove(a, participantId(b));
        acknowledge(a);
        Device c = start("c", b);
        ParticipantId previous = participantId(c);
        createContact(c, "c");
        sync(a, c);
        assertEquals(List.of(), contacts(a));
        sync(c, a);
        assertNotEquals(previous, participantId(c));
        settle(a, b, c);
        assertEquals(List.of(), contacts(a));
        createContact(c, "after");
        settle(a, b, c);
        assertEquals(List.of("after"), contacts(a));
        assertSame(a, b, c);
    }

    /**
     * Four devices randomly create contacts, exchange operations, acknowledge them,
     * remove each other and restart. Verifies that in the end all devices are active
     * and have the same state, that no contact exists twice, and that contacts
     * created afterwards on each device reach all others.
     */
    @Tag("integration") // takes longer than a second
    @ParameterizedTest
    @ValueSource(longs = { 1, 2 })
    void randomRemovalsConverge(long seedOffset) {
        long seed = Long.getLong("seed", 0) + seedOffset;
        var random = new Random(seed);
        var names = List.of("a", "b", "c", "d");
        Device first = start("a", null);
        for (String name : names.subList(1, names.size()))
            start(name, first);
        settle(devices.values().toArray(Device[]::new));
        var created = new ArrayList<String>();
        for (int i = 0; i < 120; i++) {
            String name = names.get(random.nextInt(names.size()));
            Device device = devices.get(name);
            switch (random.nextInt(12)) {
                case 0, 1, 2, 3, 4 -> {
                    Device source = devices.get(names.get(random.nextInt(names.size())));
                    if (source != device)
                        sync(device, source);
                }
                case 5, 6 -> acknowledge(device);
                case 7 -> {
                    if (random.nextInt(4) == 0)
                        restart(name);
                }
                case 8 -> {
                    if (random.nextInt(3) > 0 || !device.hasProfileSyncUnit(alice))
                        continue;
                    var others = activeParticipants(device).stream()
                            .filter(author -> !author.equals(participantId(device))).toList();
                    if (!others.isEmpty() && activeParticipants(device).contains(participantId(device))) {
                        remove(device, others.get(random.nextInt(others.size())));
                    }
                }
                default -> {
                    if (device.hasProfileSyncUnit(alice)) {
                        createContact(device, "" + i);
                        created.add("" + i);
                    }
                }
            }
        }
        var all = devices.values().toArray(Device[]::new);
        settle(all);
        // changes nobody has received before a removal are lost
        var remaining = contacts(all[0]);
        assertEquals(remaining.stream().distinct().toList(), remaining);
        assertTrue(created.containsAll(remaining));
        for (String name : names)
            createContact(devices.get(name), "after " + name);
        settle(all);
        assertEquals(Stream.concat(remaining.stream(), names.stream().map(name -> "after " + name)).sorted().toList(),
                contacts(all[0]));
        // devices which have joined again remain listed, but are not active
        for (Device device : all) {
            assertEquals(contacts(all[0]), contacts(device));
            assertEquals(describeDevices(all[0]), describeDevices(device));
            assertTrue(activeParticipants(device).contains(participantId(device)));
        }
    }
}
