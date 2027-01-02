package com.github.ruediste.p2psync.reception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Reception.ReceivedUntilProto;
import com.github.ruediste.p2psync.proto.Reception.ReceptionRowProto;
import com.github.ruediste.p2psync.proto.Reception.ReceptionTableProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.TestSyncUnits;
import com.google.protobuf.ByteString;

/**
 * Updating, exchanging and storing the {@link ReceptionTables}. The devices a and c only ever
 * connect to b. Transfers are only made explicitly.
 */
class ReceptionTest {
    @TempDir
    Path tempDir;
    private final List<Device> devices = new ArrayList<>();
    private Device a;
    private Device b;
    private Device c;
    private ProfileId alice;
    private FullGuid profileUnit;

    @BeforeEach
    void setUp() throws Exception {
        a = start("a");
        b = start("b");
        c = start("c");
        alice = b.createProfile("Alice");
        profileUnit = ProfileSyncUnit.syncUnitId(alice);
        a.importAccessKey(b.exportAccessKey(alice));
        c.importAccessKey(b.exportAccessKey(alice));
        // also merges the relationships
        for (int i = 0; i < 2; i++) {
            sync(a, b);
            sync(c, b);
            sync(b, a);
            sync(b, c);
        }
    }

    @AfterEach
    void tearDown() {
        for (Device device : devices) {
            if (device.isClosed())
                continue;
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
        device.start(tempDir.resolve(name + ".db").toString(), name);
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    private static Connection connect(Device device, Device other) {
        device.network().peerFound(other.network().self());
        return device.network().connect(other.network().self().getPeerId());
    }

    /** One step of a cycle. Each one is made at a different time. */
    private static void sync(Device target, Device source) throws InterruptedException {
        Thread.sleep(3);
        var connection = connect(target, source);
        assertTrue(TestSyncUnits.retrieveAll(target, connection));
        target.network().exchangeReception(connection);
        Thread.sleep(3);
    }

    private static ParticipantId participant(Device device, FullGuid unit) {
        return device.read(() -> device.findAnyUnit(unit).participantId);
    }

    /** What a device knows about the changes of an author received by a receiver, 0 if nothing. */
    private long time(Device device, FullGuid unit, Device receiver, Device author) {
        var until = device.read(() -> device.profileSyncUnit(alice).reception.receivedUntil(unit,
                participant(receiver, unit), participant(author, unit)));
        return until == null ? 0 : until;
    }

    private static List<ReceptionTableProto> tables(Device device, ProfileId profile) {
        return device.read(() -> device.profileSyncUnit(profile).reception.all());
    }

    /**
     * Synchronizes a and c with b without any changes. Verifies that a knows afterwards when c
     * was updated, that the times of c only advance with the transfers made by c, and that the
     * times of a only include what b had from c.
     */
    @Test
    void timesSpreadWithoutDirectConnection() throws Exception {
        sync(b, c);
        long fromC = time(b, profileUnit, b, c);
        long before = System.currentTimeMillis();
        sync(a, b);
        assertTrue(time(a, profileUnit, a, b) >= before);
        assertEquals(fromC, time(a, profileUnit, a, c));
        long previous = time(a, profileUnit, c, b);
        assertTrue(previous > 0 && previous < before);

        long second = System.currentTimeMillis();
        sync(c, b);
        assertEquals(previous, time(a, profileUnit, c, b));
        sync(a, b);
        assertTrue(time(a, profileUnit, c, b) >= second);
        // the answer of a reached b without retrieving from a
        assertEquals(time(a, profileUnit, a, b), time(b, profileUnit, a, b));
        assertTrue(a.network().connections().stream().noneMatch(connection -> connection.secureSession().getRemoteId()
                .equals(c.network().self().getPeerId())));
    }

    /**
     * Creates a folder on b which only c downloads. Verifies that a, which does not have it,
     * knows how current it is on c.
     */
    @Test
    void unitsOfOtherDevicesAreIncluded() throws Exception {
        a.folders.setOnlySelected(true);
        var folder = b.folders.create(alice, "folder");
        // c learns about the folder, joins it, and records this
        for (int i = 0; i < 4; i++) {
            sync(b, c);
            sync(c, b);
        }
        sync(a, b);
        assertNull(a.read(() -> a.findAnyUnit(folder)));
        var until = time(a, folder, c, b);
        assertTrue(until > 0);
        assertEquals(time(c, folder, c, b), until);
    }

    /**
     * Lets b retrieve a contact created by c while it is sending its operations to a. Verifies
     * that the row sent at the start does not include it, so a does not claim to have it.
     */
    @Test
    void rowIsTakenAtTheStart() throws Exception {
        long before = time(b, profileUnit, b, c);
        createContact(c);
        var rows = new ArrayList<ReceivedUntilProto>();
        respond(b, Set.of(alice), rows, () -> {
            try {
                sync(b, c);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(time(b, profileUnit, b, c) > before);
        a.read(() -> {
            a.profileSyncUnit(alice).reception.received(profileUnit, participant(a, profileUnit), rows.get(0));
            return null;
        });
        assertEquals(before, time(a, profileUnit, a, c));
        assertTrue(time(a, profileUnit, a, b) > 0);
    }

    private static void createContact(ProfileSyncUnit unit) {
        unit.contacts.create(ContactProto.newBuilder().setFirstName("Bob").build());
    }

    private void createContact(Device device) {
        device.modify(() -> createContact(device.profileSyncUnit(alice)));
    }

    /** Collects the rows sent when starting a transfer. */
    private void respond(Device device, Set<ProfileId> proven, List<ReceivedUntilProto> rows, Runnable whileSending) {
        TestSyncUnits.respond(device, SyncRequestProto.newBuilder().setUnitId(profileUnit.toProto()).build(), proven,
                response -> {
                    if (response.hasStart()) {
                        rows.addAll(response.getStart().getReceivedUntilList());
                        whileSending.run();
                    }
                });
    }

    /**
     * Interrupts a transfer, and has another one rejected as the device has been removed.
     * Verifies that neither of them advances the row of the device.
     */
    @Test
    void incompleteTransfersDoNotCount() throws Exception {
        long before = time(a, profileUnit, a, b);
        createContact(b);
        var failing = new AtomicInteger(1);
        var connection = connect(a, b);
        TestDevices.failCommits(a, () -> {
            if (failing.getAndDecrement() == 1)
                connection.close();
            return false;
        });
        for (int i = 0; i < 20; i++)
            createContact(b);
        // large enough to be written in several steps
        b.drafts.create(alice, alice, "x".repeat(5_000_000));
        assertThrows(RuntimeException.class, () -> a.network().sync.retrieve(connection, profileUnit));
        assertEquals(before, time(a, profileUnit, a, b));
        sync(a, b);
        long completed = time(a, profileUnit, a, b);
        assertTrue(completed > before);

        b.modify(() -> b.profileSyncUnit(alice).removeParticipant(participant(a, profileUnit), alice));
        a.network().sync.retrieve(connect(a, b), profileUnit);
        assertEquals(completed, time(a, profileUnit, a, b));
    }

    /**
     * Requests the operations as somebody who has not proven to host the profile, and asks a
     * device of another person for the tables. Verifies that nothing is sent. Also verifies that
     * the tables of one profile do not contain the units of another one on the same device.
     */
    @Test
    void othersReceiveNothing() throws Exception {
        var rows = new ArrayList<ReceivedUntilProto>();
        respond(b, Set.of(), rows, () -> {
        });
        assertEquals(List.of(), rows);
        respond(b, Set.of(alice), rows, () -> {
        });
        assertEquals(List.of(alice.toProto()), rows.stream().map(ReceivedUntilProto::getProfileId).toList());

        var stranger = start("stranger");
        var bob = stranger.createProfile("Bob");
        var connection = connect(b, stranger);
        var protocol = new ReceptionProtocol(new ReceptionService(b), b.network().profileProofs);
        assertThrows(IllegalStateException.class, () -> protocol.exchange(connection, alice, tables(b, alice)));
        protocol.close();
        // the stranger does not check anything, but b does
        var malicious = new ReceptionProtocol(new ReceptionService(stranger), stranger.network().profileProofs);
        assertThrows(IllegalStateException.class,
                () -> malicious.exchange(connect(stranger, b), alice, List.of()));
        malicious.close();

        stranger.importAccessKey(b.exportAccessKey(alice));
        for (int i = 0; i < 2; i++) {
            sync(stranger, b);
            sync(b, stranger);
        }
        var bobsUnit = ProfileSyncUnit.syncUnitId(bob);
        assertFalse(tables(stranger, alice).stream().anyMatch(table -> table.getUnitId().equals(bobsUnit.toProto())));
        assertFalse(tables(stranger, bob).stream()
                .anyMatch(table -> table.getUnitId().equals(profileUnit.toProto())));
    }

    /**
     * Removes c, which then joins again. Verifies that the entries about it disappear, are not
     * brought back by a, which does not know about the removal yet, and that it is known by its
     * new participant id afterwards.
     */
    @Test
    void removedDevicesDisappear() throws Exception {
        sync(a, b);
        var removed = participant(c, profileUnit);
        var removedBytes = ByteString.copyFrom(removed.bytes());
        assertTrue(contains(a, removedBytes));
        b.modify(() -> b.profileSyncUnit(alice).removeParticipant(removed, alice));
        assertFalse(contains(b, removedBytes));
        b.network().exchangeReception(connect(b, a));
        assertFalse(contains(b, removedBytes));
        assertTrue(contains(a, removedBytes));
        sync(a, b);
        assertFalse(contains(a, removedBytes));

        for (int i = 0; i < 3; i++) {
            sync(c, b);
            sync(b, c);
        }
        sync(a, b);
        assertFalse(removed.equals(participant(c, profileUnit)));
        assertTrue(time(a, profileUnit, c, b) > 0);
    }

    private boolean contains(Device device, ByteString participant) {
        return tables(device, alice).stream().anyMatch(table -> table.getParticipantIdsList().contains(participant));
    }

    /**
     * Exchanges the tables repeatedly. Verifies that this neither triggers the event which
     * causes notifications nor records operations. After restarting the device, which writes
     * the tables, they are available again.
     */
    @Test
    void tablesAreStoredButDoNotCauseNotifications() throws Exception {
        var changes = new AtomicInteger();
        a.changed.addListener(ignored -> changes.incrementAndGet());
        b.changed.addListener(ignored -> changes.incrementAndGet());
        var clocks = b.read(() -> b.profileSyncUnit(alice).receivedClocks());
        long before = time(b, profileUnit, a, a);
        for (int i = 0; i < 3; i++) {
            Thread.sleep(2);
            a.network().exchangeReception(connect(a, b));
        }
        assertTrue(time(b, profileUnit, a, a) > before);
        assertEquals(0, changes.get());
        assertEquals(clocks, b.read(() -> b.profileSyncUnit(alice).receivedClocks()));

        long until = time(b, profileUnit, c, b);
        assertTrue(until > 0);
        var participantC = participant(c, profileUnit);
        b.close();
        var restarted = new Device();
        devices.add(restarted);
        restarted.start(tempDir.resolve("b.db").toString(), "b");
        assertEquals(until, restarted.read(() -> restarted.profileSyncUnit(alice).reception.receivedUntil(profileUnit,
                participantC, restarted.profileSyncUnit(alice).participantId)));
    }

    /**
     * Merges tables directly: with times of clocks which differ by years, in both orders, with
     * entries about an unknown device, and malformed ones. Verifies that only the times of the
     * same author are compared, and that the others have no effect at all.
     */
    @Test
    void tablesAreMerged() {
        var tables = b.profileSyncUnit(alice).reception;
        var idB = participant(b, profileUnit);
        var idC = participant(c, profileUnit);
        var unknown = ParticipantId.generate();
        long future = System.currentTimeMillis() + 1_000_000_000L;
        long past = b.read(() -> tables.receivedUntil(profileUnit, idC, idB));
        var valid = table(List.of(idB, idC, unknown),
                Map.of(1, List.of(past - 1, future, future), 2, List.of(future, future, future)));
        b.read(() -> {
            tables.merge(List.of(valid));
            tables.merge(List.of(table(List.of(idB, idC), Map.of(1, List.of(0L, future - 1)))));
            return null;
        });
        assertEquals(past, b.read(() -> tables.receivedUntil(profileUnit, idC, idB)));
        assertEquals(future, b.read(() -> tables.receivedUntil(profileUnit, idC, idC)));
        assertNull(b.read(() -> tables.receivedUntil(profileUnit, unknown, idB)));
        assertNull(b.read(() -> tables.receivedUntil(profileUnit, idC, unknown)));

        var later = table(List.of(idB, idC), Map.of(1, List.of(future, future)));
        for (var malformed : List.of(
                table(List.of(idB, idC), Map.of(1, List.of(future))),
                table(List.of(idB, idC), Map.of(2, List.of(future, future))),
                later.toBuilder().addParticipantIds(ByteString.copyFromUtf8("x")).build()))
            assertThrows(IllegalArgumentException.class, () -> b.read(() -> {
                tables.merge(List.of(later, malformed));
                return null;
            }));
        assertEquals(past, b.read(() -> tables.receivedUntil(profileUnit, idC, idB)));
        assertNotNull(new ReceptionService(b).merge(alice, List.of(later.toBuilder().clearUnitId().build())));
    }

    private ReceptionTableProto table(List<ParticipantId> participants, Map<Integer, List<Long>> rows) {
        var result = ReceptionTableProto.newBuilder().setUnitId(profileUnit.toProto());
        participants.forEach(participant -> result.addParticipantIds(ByteString.copyFrom(participant.bytes())));
        rows.forEach((index, times) -> result
                .addRows(ReceptionRowProto.newBuilder().setParticipant(index).addAllReceivedUntilMillis(times)));
        return result.build();
    }
}
