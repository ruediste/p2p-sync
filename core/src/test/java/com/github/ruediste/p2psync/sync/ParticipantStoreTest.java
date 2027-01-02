package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Unit.AcknowledgeOperationProto;
import com.github.ruediste.p2psync.proto.Unit.AuthorClockProto;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantAddOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantRenameOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantStatusProto;
import com.github.ruediste.p2psync.proto.Unit.UnitOperationProto;
import com.google.protobuf.ByteString;

/**
 * Tests the active devices of a sync unit and their acknowledgments, without
 * network. That the state does not depend on the order of arrival is tested by
 * {@code MergeTest}, and when acknowledgments are authored by
 * {@link SyncAppCtrlTest}.
 */
public class ParticipantStoreTest {
    @TempDir
    Path tempDir;

    private final List<Device> devices = new ArrayList<>();
    private ProfileId alice;
    private byte[] aliceAccessKey;

    @AfterEach
    void tearDown() {
        devices.forEach(Device::close);
    }

    private Device start(String name) {
        Device device = new Device();
        device.start(tempDir.resolve(name + ".db").toString());
        devices.add(device);
        if (alice == null) {
            alice = device.createProfile("Alice");
            aliceAccessKey = device.exportAccessKey(alice);
        } else
            TestDevices.importAndJoin(device, aliceAccessKey, devices.get(0));
        return device;
    }

    private ProfileSyncUnit unit(Device device) {
        return device.profileSyncUnit(alice);
    }

    private void createContact(Device device, String name) {
        device.modify(() -> unit(device).contacts.create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private void sync(Device target, Device source) {
        target.modify(() -> {
            TestSyncUnits.transfer(unit(source), unit(target), Integer.MAX_VALUE);
            TestSyncUnits.merge(unit(target));
        });
    }

    /** Returns whether there was something to acknowledge. */
    private boolean acknowledge(Device device, long time) {
        return device.modify(() -> {
            boolean needed = unit(device).needsAcknowledgment();
            if (needed)
                unit(device).acknowledge(time);
            return needed;
        });
    }

    private AcknowledgeOperationProto lastAcknowledgment(Device device) throws Exception {
        var data = unit(device).operations.get(TestSyncUnits.operations(unit(device)).getLast()).getData();
        return UnitOperationProto.parseFrom(data).getCommon().getAcknowledge();
    }

    /**
     * Creates a profile and imports it on another device. Verifies that the first device
     * is active on its own at first, and that both are known to each other with
     * their names after joining, also after a restart. A device which has not been
     * added cannot complete joining.
     */
    @Test
    void joiningDeviceIsAdded() {
        Device a = start("a");
        ParticipantId participantA = unit(a).participantId;
        assertEquals(List.of(participantA), unit(a).participantStore.active());
        Device notAdded = new Device();
        devices.add(notAdded);
        notAdded.start(tempDir.resolve("notAdded.db").toString());
        notAdded.importAccessKey(aliceAccessKey);
        assertThrows(IllegalStateException.class,
                () -> notAdded.modify(() -> notAdded.findAnyProfileSyncUnit(alice).completeJoining()));

        Device b = start("b");
        ParticipantId participantB = unit(b).participantId;
        assertTrue(unit(a).participantStore.isActive(participantB));
        sync(a, b); // the units of b
        assertEquals(TestSyncUnits.describeDevices(unit(a)), TestSyncUnits.describeDevices(unit(b)));

        a.close();
        Device a2 = new Device();
        devices.add(a2);
        a2.start(tempDir.resolve("a.db").toString());
        assertEquals(TestSyncUnits.describeDevices(unit(b)), TestSyncUnits.describeDevices(unit(a2)));
        var added = unit(a2).participantStore.entries.get(participantB);
        assertEquals(ParticipantStatusProto.PARTICIPANT_ACTIVE, added.getStatus());
        assertEquals(b.name(), added.getName());
    }

    /**
     * Three devices exchange operations and acknowledge them until nobody has to
     * acknowledge anything. Verifies that this ends after each device has authored
     * one acknowledgment per exchange, that only changed clocks are contained, and
     * that
     * operations which are not merged are not acknowledged yet.
     */
    @Test
    void acknowledgmentsEnd() throws Exception {
        Device a = start("a");
        assertFalse(acknowledge(a, 1)); // no other devices
        Device b = start("b");
        Device c = start("c");
        exchangeAll();
        assertTrue(acknowledge(a, 10)); // the others have recorded their units
        assertTrue(acknowledge(b, 10));
        assertTrue(acknowledge(c, 10));
        exchangeAll();
        for (Device device : devices)
            assertFalse(acknowledge(device, 11));

        createContact(a, "Bob");
        long changed = unit(a).receivedClock(unit(a).participantId);
        b.modify(() -> TestSyncUnits.transfer(unit(a), unit(b), Integer.MAX_VALUE));
        assertFalse(acknowledge(b, 12)); // not merged
        sync(b, a);
        assertTrue(acknowledge(b, 13));
        // includes the acknowledgment of c, which was received before
        assertEquals(Map.of(unit(a).participantId, changed, unit(c).participantId,
                unit(b).receivedClock(unit(c).participantId)),
                AuthorClocksHelper.fromProto(lastAcknowledgment(b).getClocksList()));
        createContact(a, "Carol");
        long last = unit(a).receivedClock(unit(a).participantId);
        sync(b, a);
        assertTrue(acknowledge(b, 13));
        assertEquals(Map.of(unit(a).participantId, last),
                AuthorClocksHelper.fromProto(lastAcknowledgment(b).getClocksList()));
        exchangeAll();
        assertFalse(acknowledge(a, 14)); // only received an acknowledgment
        assertTrue(acknowledge(c, 15));
        exchangeAll();
        for (Device device : devices) {
            assertFalse(acknowledge(device, 16));
            var active = unit(device).participantStore;
            assertEquals(last, active.acknowledged(unit(b).participantId, unit(a).participantId));
            assertEquals(last, active.acknowledged(unit(c).participantId, unit(a).participantId));
            assertEquals(13, active.entries.get(unit(b).participantId).getAcknowledgedAtMillis());
            assertEquals(TestSyncUnits.describeDevices(unit(a)), TestSyncUnits.describeDevices(unit(device)));
        }
    }

    private void exchangeAll() {
        for (Device target : devices)
            for (Device source : devices)
                if (source != target)
                    sync(target, source);
    }

    /**
     * Merges a contact created by a device without the operation adding this device.
     * Verifies that it is ignored and does not have to be acknowledged, but does
     * not prevent merging later operations.
     */
    @Test
    void operationsOfUnknownDevicesAreIgnored() {
        Device a = start("a");
        Device b = start("b");
        Device c = new Device();
        c.start(tempDir.resolve("c.db").toString());
        devices.add(c);
        TestDevices.importAndJoin(c, aliceAccessKey, b); // not known to a
        createContact(c, "Bob");
        var timestamp = TestSyncUnits.operations(unit(c)).getLast();
        a.modify(() -> {
            TestSyncUnits.transfer(unit(c), unit(a), timestamp);
            assertTrue(TestSyncUnits.completeReceive(unit(a), timestamp));
            assertTrue(TestSyncUnits.merge(unit(a)));
        });
        assertEquals(List.of(), unit(a).contacts.list());
        assertFalse(acknowledge(a, 1));
        createContact(a, "Carol");
        assertEquals(1, unit(a).contacts.list().size());
    }

    /**
     * Applies malformed operations and those which are not allowed. Verifies that
     * they neither fail nor change the devices or acknowledgments, and that a device
     * name which is too long is rejected when recording.
     */
    @Test
    void invalidOperationsHaveNoEffect() {
        Device a = start("a");
        a.modify(() -> {
            unit(a).markChanged();
            var store = unit(a).participantStore;
            ParticipantId self = unit(a).participantId;
            ParticipantId unknown = ParticipantId.generate();
            String name = "x".repeat(ParticipantStore.MAX_NAME_BYTES + 1);

            var valid = ParticipantStore.participantAddOperation(ParticipantId.generate(), "name", alice, 1);
            assertFalse(store.apply(new TimestampP2P(10, unknown), alice, valid)); // the author is not active
            var tooLong = CommonOperationProto.newBuilder().setParticipantAdd(ParticipantAddOperationProto.newBuilder()
                    .setParticipantId(ByteString.copyFrom(unknown.bytes())).setDeviceName(name)
                    .setProfileId(alice.toProto()))
                    .build();
            assertFalse(store.apply(new TimestampP2P(10, unknown), alice, tooLong));
            for (var operation : List.of(tooLong,
                    CommonOperationProto.newBuilder()
                            .setParticipantAdd(ParticipantAddOperationProto.getDefaultInstance()).build(),
                    CommonOperationProto.getDefaultInstance(),
                    acknowledge(ByteString.copyFromUtf8("garbage"), 1),
                    acknowledge(ByteString.copyFrom(unknown.bytes()), 1), // not a device of the unit
                    acknowledge(ByteString.copyFrom(self.bytes()), 10), // not received yet
                    acknowledge(ByteString.copyFrom(self.bytes()), -1)))
                assertTrue(store.apply(new TimestampP2P(10, self), alice, operation));
            assertFalse(store.acknowledgments.iterator().hasNext());
            var remaining = new ArrayList<ParticipantId>();
            store.entries.forEach((id, participant) -> remaining.add(id));
            assertEquals(List.of(self), remaining);
            assertThrows(IllegalArgumentException.class,
                    () -> ParticipantStore.participantAddOperation(unknown, name, alice, 1));
        });
    }

    private static CommonOperationProto acknowledge(ByteString author, long clock) {
        return CommonOperationProto.newBuilder().setAcknowledge(AcknowledgeOperationProto.newBuilder()
                .addClocks(AuthorClockProto.newBuilder().setParticipantId(author).setClock(clock))).build();
    }

    private String deviceName(Device device, ParticipantId author) {
        return unit(device).participantStore.entries.get(author).getName();
    }

    /**
     * Two devices rename a third one concurrently. Verifies that the later name wins
     * on all devices, that names which are blank or too long are rejected without
     * recording anything, and that they are ignored if another device has recorded
     * them.
     */
    @Test
    void devicesAreRenamed() {
        Device a = start("a");
        Device b = start("b");
        Device c = start("c");
        exchangeAll();
        ParticipantId participantC = unit(c).participantId;
        a.modify(() -> unit(a).renameParticipant(participantC, "first", alice));
        b.modify(() -> unit(b).renameParticipant(participantC, "earlier", alice));
        b.modify(() -> unit(b).renameParticipant(participantC, "last", alice));
        exchangeAll();
        for (Device device : devices)
            assertEquals("last", deviceName(device, participantC));

        String tooLong = "\u00e4".repeat(ParticipantStore.MAX_NAME_BYTES / 2 + 1);
        int operations = TestSyncUnits.operations(unit(a)).size();
        for (String name : List.of(tooLong, " "))
            assertThrows(IllegalArgumentException.class, () -> unit(a).renameParticipant(participantC, name, alice));
        assertEquals(operations, TestSyncUnits.operations(unit(a)).size());
        a.modify(() -> unit(a).renameParticipant(participantC, tooLong.substring(1), alice));
        assertEquals(tooLong.substring(1), deviceName(a, participantC));

        for (String name : List.of(tooLong, "")) {
            a.modify(() -> {
                var operation = ParticipantRenameOperationProto.newBuilder().setDeviceName(name)
                        .setParticipantId(ByteString.copyFrom(participantC.bytes()));
                OperationBasedSyncUnit<?> base = unit(a);
                base.markChanged();
                base.participantStore.apply(new TimestampP2P(1_000_000, base.participantId), alice,
                        CommonOperationProto.newBuilder().setParticipantRename(operation).build());
            });
            assertEquals(tooLong.substring(1), deviceName(a, participantC));
        }
    }

    /**
     * Lists the devices shown to the user after a change. Verifies that the local one
     * comes first, and that the others are behind until they have acknowledged the
     * change.
     */
    @Test
    void devicesAreListed() {
        Device a = start("a");
        Device b = start("b");
        exchangeAll();
        acknowledge(b, 5);
        exchangeAll();
        b.modify(() -> unit(b).renameParticipant(unit(b).participantId, "0", alice));
        exchangeAll();
        createContact(a, "Bob");
        assertEquals(List.of(new Participant(unit(a).participantId, a.name(), Set.of(alice), true, false, 0, false, false),
                new Participant(unit(b).participantId, "0", Set.of(alice), false, false, 5, true, false)),
                unit(a).participants());
        exchangeAll();
        acknowledge(b, 20);
        exchangeAll();
        assertEquals(new Participant(unit(b).participantId, "0", Set.of(alice), false, false, 20, false, false),
                unit(a).participants().get(1));
        a.modify(() -> unit(a).removeParticipant(unit(b).participantId, alice));
        assertTrue(unit(a).participants().get(1).removing());
    }
}
