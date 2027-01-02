package com.github.ruediste.p2psync.sync;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.status.RequiredUpdate;
import com.github.ruediste.p2psync.status.StatusHint;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.NewerVersionException;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.proto.Contact.ContactCreateOperationProto;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.proto.Unit.UnitOperationProto;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.google.protobuf.UnknownFieldSet;

/**
 * Tests devices supporting different unit versions, connected over loopback TCP. The
 * application only supports the first version, so the devices simulate a later one: contacts
 * created by an operation of version 1 get another name if they are added while version 2 is
 * active.
 */
public class UnitVersionTest {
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

    private Device restart(String name) {
        devices.get(name).close();
        return open(name);
    }

    private Device open(String name) {
        Device device = new Device();
        devices.put(name, device);
        device.start(file(name));
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    /** Starts a device supporting a version, which creates alice or is about to join. */
    private Device start(String name, int version) {
        Device device = open(name);
        if (alice == null) {
            alice = device.createProfile("Alice");
            aliceAccessKey = device.exportAccessKey(alice);
        } else
            device.importAccessKey(aliceAccessKey);
        update(device, version);
        return device;
    }

    /** Simulates an update of the application. */
    private void update(Device device, int version) {
        device.modify(() -> {
            TestSyncUnits.simulateVersion(unit(device), version, UnitVersionTest::convert);
            if (unit(device).needsVersionAnnouncement())
                unit(device).announceVersion();
        });
    }

    private static ByteString convert(ByteString data, int fromVersion, int unitVersion) {
        try {
            var operation = ProfileSyncUnitOperationProto.parseFrom(data).toBuilder();
            if (fromVersion == 1 && unitVersion >= 2 && operation.hasCreate()) {
                var contact = operation.getCreateBuilder().getContactBuilder();
                contact.setFirstName(contact.getFirstName() + " converted");
            }
            return operation.build().toByteString();
        } catch (InvalidProtocolBufferException e) {
            return data;
        }
    }

    private static SyncResult.Status sync(Device target, Device source) {
        target.network().peerFound(source.network().self());
        var connection = target.network().connect(source.network().self().getPeerId());
        boolean completed = target.network().sync.retrieveAll(connection, () -> false);
        assertNull(target.haltedBy());
        assertNull(source.haltedBy());
        return completed ? SyncResult.Status.COMPLETED : null;
    }

    /** Exchanges operations and acknowledgments until all devices have everything they can receive. */
    private static void settle(Device... devices) {
        for (int i = 0; i < 4; i++) {
            for (Device target : devices) {
                for (Device source : devices) {
                    if (source != target)
                        sync(target, source);
                }
                target.network().sync.acknowledgeAll();
            }
        }
    }

    private ProfileSyncUnit unit(Device device) {
        return device.findAnyProfileSyncUnit(alice);
    }

    private int version(Device device) {
        return device.read(() -> unit(device).unitVersion());
    }

    private void activate(Device device, int version) {
        device.modify(() -> unit(device).activateVersion(version, alice));
    }

    private void remove(Device device, Device removed) {
        ParticipantId id = unit(removed).participantId;
        device.modify(() -> unit(device).removeParticipant(id, alice));
    }

    /** Records an operation without checking whether it has an effect. */
    private void record(Device device, CommonOperationProto operation) {
        device.modify(() -> unit(device).record(
                UnitOperationProto.newBuilder().setCommon(operation).build().toByteString(), alice));
    }

    private void createContact(Device device, String name) {
        device.modify(() -> unit(device).contacts.create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private List<String> contacts(Device device) {
        return device.read(() -> unit(device).contacts.list().stream().map(c -> c.data().getFirstName()).sorted()
                .toList());
    }

    private void assertSame(int version, Device... devices) {
        for (Device device : devices) {
            assertEquals(version, version(device));
            assertEquals(contacts(devices[0]), contacts(device));
            assertEquals(devices[0].read(() -> TestSyncUnits.describeDevices(unit(devices[0]))),
                    device.read(() -> TestSyncUnits.describeDevices(unit(device))));
            assertFalse(device.read(() -> unit(device).isUpdateRequired()));
        }
    }

    // ------------------------------------------------------------------
    // Automatic activation
    // ------------------------------------------------------------------

    /**
     * Three devices are updated one after the other. Verifies that the version only becomes
     * active with the last one, that operations created before at the same time on another
     * device are treated the same by all of them, and that the file cannot be opened by an application which does not support the version it has announced.
     */
    @Test
    void versionIsActivatedOnceAllDevicesSupportIt() {
        Device a = start("a", 1);
        Device b = start("b", 1);
        sync(b, a);
        Device c = start("c", 1);
        sync(c, a);
        settle(a, b, c);
        update(a, 2);
        update(b, 2);
        createContact(a, "before");
        settle(a, b, c);
        assertSame(1, a, b, c);

        // a has an operation for version 1 which is applied before or after the activation
        createContact(a, "concurrent");
        update(c, 2);
        createContact(c, "after");
        assertEquals(2, version(c));
        settle(a, b, c);
        assertSame(2, a, b, c);
        assertTrue(contacts(a).contains("before"));
        assertTrue(contacts(a).contains("after"));
        assertEquals(3, contacts(a).size());

        // the application is downgraded
        assertThrows(NewerVersionException.class, () -> restart("a"));
    }

    /**
     * An operation authored for version 1 is applied after the activation of version 2.
     * Verifies that it is converted on both devices, whereas those of version 2 are not.
     */
    @Test
    void earlierOperationsAreConverted() {
        Device a = start("a", 1);
        Device b = start("b", 1);
        sync(b, a);
        settle(a, b);
        update(a, 2);
        sync(b, a);
        update(b, 2); // activates the version, which a does not know
        // the clock of a advances further than the one of b
        for (int i = 0; i < 5; i++)
            createContact(a, "a" + i);
        createContact(b, "b");
        settle(a, b);
        assertSame(2, a, b);
        assertTrue(contacts(a).containsAll(List.of("a4 converted", "b")), contacts(a).toString());
        createContact(a, "new");
        settle(a, b);
        assertTrue(contacts(b).contains("new"));
    }

    /**
     * An outdated device is being removed. Verifies that the version is only activated once
     * the removal has been completed, as its operations can still arrive until then.
     */
    @Test
    void outdatedDeviceBeingRemovedPreventsActivation() {
        Device a = start("a", 2);
        Device b = start("b", 2);
        sync(b, a);
        // the first device requires version 2 already
        assertEquals(2, version(a));

        update(a, 3);
        remove(a, b);
        assertEquals(2, version(a));
        a.network().sync.acknowledgeAll();
        assertTrue(a.read(() -> unit(a).participantStore.removing()).isEmpty());
        assertEquals(3, version(a));
    }

    /**
     * While all devices announce the version, one which does not know this yet adds a device
     * supporting version 1 only. Verifies that the version remains active everywhere.
     */
    @Test
    void addedDeviceDoesNotUndoActivation() {
        Device a = start("a", 1);
        Device b = start("b", 1);
        sync(b, a);
        settle(a, b);
        Device c = start("c", 1);
        sync(c, b);
        update(a, 2);
        update(b, 2);
        sync(a, b);
        sync(b, a);
        assertEquals(1, version(a));
        assertTrue(a.read(() -> unit(a).participantStore.isActive(unit(c).participantId)));
        update(c, 2);
        settle(a, b, c);
        assertSame(2, a, b, c);
        // an addition which would violate this has no effect
        var unknown = ParticipantId.generate();
        record(a, ParticipantStore.participantAddOperation(unknown, "d", alice, 1));
        settle(a, b, c);
        assertSame(2, a, b, c);
        assertFalse(a.read(() -> unit(a).participantStore.isActive(unknown)));
    }

    /**
     * A device uses an operation of a version which is not active. Verifies that it has no
     * effect, although the device supports the version.
     */
    @Test
    void operationsOfInactiveVersionHaveNoEffect() {
        Device a = start("a", 1);
        var create = ContactCreateOperationProto.newBuilder().setId(unit(a).nextGuid().toProto())
                .setContact(ContactProto.newBuilder().setFirstName("x"));
        var operation = ProfileSyncUnitOperationProto.newBuilder().setCreate(create).build().toByteString();
        var later = UnitOperationProto.newBuilder().setUnitVersion(2).build().toByteString();
        a.modify(() -> {
            TestSyncUnits.simulateVersion(unit(a), 2, UnitVersionTest::convert);
            unit(a).record(operation.concat(later), alice);
        });
        assertEquals(List.of(), contacts(a));
    }

    // ------------------------------------------------------------------
    // Using a version now
    // ------------------------------------------------------------------

    /**
     * A version is activated although one of three devices does not support it. Verifies that
     * this one receives the changes before, but nothing after the activation, also not from a
     * third device, that its own changes still reach the others, that no operations it lacks
     * are removed from the log, that it is still paused after a restart, and that all devices
     * have the same state after it has been updated. Also verifies what the user is told.
     */
    @Test
    void outdatedDeviceIsPausedUntilItIsUpdated() {
        Device a = start("a", 1);
        Device b = start("b", 1);
        sync(b, a);
        settle(a, b);
        update(a, 2);
        createContact(a, "before");
        assertEquals(RequiredUpdate.NONE, b.status.requiredUpdate(alice));
        activate(a, 2);
        createContact(a, "after");
        assertEquals(2, version(a));
        sync(b, a);
        assertEquals(List.of("before"), contacts(b));
        assertTrue(b.read(() -> unit(b).isPaused()));
        assertEquals(1, version(b));
        assertEquals(RequiredUpdate.TO_RECEIVE, b.status.requiredUpdate(alice));
        assertEquals(new StatusHint.UpdateRequired(RequiredUpdate.TO_RECEIVE),
                b.status.hint(alice, true, true, 0).orElseThrow());

        // the clock of b does not know about the activation, so the first ones can be before it
        for (int i = 0; i < 5; i++)
            createContact(b, "paused" + i);
        settle(a, b);
        assertEquals(List.of("before", "paused0", "paused1", "paused2", "paused3", "paused4"), contacts(b));
        assertTrue(contacts(a).contains("paused4 converted"), contacts(a).toString());
        a.network().sync.truncateAll();
        b.network().sync.truncateAll();
        assertEquals(List.of(false, true), a.status.devices(alice).stream().map(Participant::outdated).toList());

        createContact(a, "last");
        Device b2 = restart("b");
        assertTrue(b2.read(() -> unit(b2).isPaused()));
        update(b2, 2);
        assertEquals(RequiredUpdate.NONE, b2.status.requiredUpdate(alice));
        Device c = start("c", 2);
        sync(c, a);
        settle(a, b2, c);
        assertSame(2, a, b2, c);
        assertEquals(8, contacts(b2).size());
        assertTrue(contacts(b2).containsAll(List.of("after", "before", "last", "paused4 converted")));
    }

    /**
     * A paused device synchronizes with a third one which has everything. Verifies that it
     * does not receive anything from it either, including an operation of the third device.
     */
    @Test
    void pausedDeviceReceivesNothingFromThirdDevice() {
        Device a = start("a", 1);
        Device b = start("b", 1);
        sync(b, a);
        Device c = start("c", 1);
        sync(c, a);
        settle(a, b, c);
        update(a, 2);
        update(c, 2);
        activate(a, 2);
        sync(c, a);
        createContact(c, "c");
        sync(b, c);
        assertTrue(b.read(() -> unit(b).isPaused()));
        assertEquals(List.of(), contacts(b));
        sync(b, c);
        sync(b, a);
        assertEquals(List.of(), contacts(b));
        update(b, 2);
        settle(a, b, c);
        assertSame(2, a, b, c);
        assertEquals(List.of("c"), contacts(b));
    }

    /**
     * Verifies that a version can only be activated if it is supported by the device and later
     * than the active one, and that operations not meeting this have no effect.
     */
    @Test
    void onlySupportedVersionsCanBeActivated() {
        Device a = start("a", 2);
        assertThrows(IllegalArgumentException.class, () -> unit(a).activateVersion(3, alice));
        assertThrows(IllegalArgumentException.class, () -> unit(a).activateVersion(2, alice));
        record(a, ParticipantStore.versionActivateOperation(3));
        record(a, ParticipantStore.versionActivateOperation(1));
        record(a, ParticipantStore.participantVersionOperation(1));
        assertEquals(2, version(a));
    }

    /** Records an operation with a data part which is not described in the way of its type. */
    private void recordWithPart(Device device, ByteString operation, byte[] part) {
        device.modify(() -> {
            OperationBasedSyncUnit<?> unit = unit(device);
            var pending = new BlobPartMap<>(unit.storage, OperationList.OPERATIONS_CONFIG);
            var key = new TimestampP2P(1, unit.participantId);
            pending.write(key, 0, 0, new byte[0]);
            pending.write(key, 1, 0, part);
            unit.record(operation, alice, pending, key, List.of(DataPart.of(part)));
            pending.remove(key);
        });
    }

    /**
     * A device has operations with a data part: one of a kind only known to later versions, and
     * one whose kind never has data. Verifies that another device receives both and the changes
     * after them, although it does not know what the data is for, and that neither has an effect.
     */
    @Test
    void unknownOperationsWithDataAreReceived() {
        Device a = start("a", 1);
        Device b = start("b", 1);
        sync(b, a);
        settle(a, b);
        var unknown = UnknownFieldSet.newBuilder()
                .addField(900, UnknownFieldSet.Field.newBuilder().addLengthDelimited(ByteString.copyFromUtf8("x")).build())
                .build();
        recordWithPart(a, unknown.toByteString(), new byte[100_000]);
        recordWithPart(a, ProfileSyncUnitOperationProto.newBuilder().setCreate(ContactCreateOperationProto.newBuilder()
                .setId(new FullGuid(unit(a).participantId, 500).toProto())
                .setContact(ContactProto.newBuilder().setFirstName("with data"))).build().toByteString(), new byte[5]);
        createContact(a, "after");
        sync(b, a);
        assertEquals(List.of("after"), contacts(b));
        settle(a, b);
        assertSame(1, a, b);
    }

    // ------------------------------------------------------------------
    // Joining
    // ------------------------------------------------------------------

    /**
     * Verifies that an outdated device cannot join and is not added, that its data remains
     * empty, and that it joins after the update.
     */
    @Test
    void outdatedDeviceCannotJoin() {
        Device a = start("a", 2);
        createContact(a, "a");
        Device b = start("b", 1);
        sync(b, a);
        assertFalse(b.hasProfileSyncUnit(alice));
        assertEquals(List.of(), contacts(b));
        assertEquals(1, a.read(() -> unit(a).participantStore.active().size()));
        update(b, 2);
        sync(b, a);
        settle(a, b);
        assertSame(2, a, b);
        assertEquals(List.of("a"), contacts(b));
    }

    /**
     * A device supporting a later version joins using an outdated one. Verifies that it takes
     * over the active version, and that the later one is activated after updating the other.
     */
    @Test
    void newerDeviceJoinsUsingOutdatedOne() {
        Device a = start("a", 1);
        Device b = start("b", 2);
        createContact(a, "a");
        sync(b, a);
        settle(a, b);
        assertSame(1, a, b);
        update(a, 2);
        settle(a, b);
        assertSame(2, a, b);
    }

    /**
     * An outdated device is removed while it is offline, and has an unpublished change.
     * Verifies that it keeps all its data without being able to change it, also after a
     * restart, and that the profile can still be removed from it.
     */
    @Test
    void removedOutdatedDeviceKeepsItsDataUntilUpdated() {
        Device a = start("a", 1);
        Device b = start("b", 1);
        sync(b, a);
        createContact(a, "a");
        settle(a, b);
        createContact(b, "b");
        remove(a, b);
        a.network().sync.acknowledgeAll();
        update(a, 2);
        assertEquals(2, version(a));
        for (int i = 0; i < 2; i++)
            sync(b, a);
        ParticipantId previous = unit(b).participantId;
        assertEquals(List.of("a", "b"), contacts(b));
        assertTrue(b.read(() -> unit(b).isExcluded() && unit(b).isUpdateRequired()));
        assertNull(b.read(() -> b.findWritableProfileSyncUnit(alice)));

        b.close();
        Device b2 = open("b");
        sync(b2, a);
        assertEquals(List.of("a", "b"), contacts(b2));
        assertEquals(previous, unit(b2).participantId);

        // what the user does must fail without halting the device
        assertEquals(RequiredUpdate.TO_JOIN, b2.status.requiredUpdate(alice));
        assertThrows(IllegalStateException.class,
                () -> b2.modify(() -> b2.profileSyncUnit(alice).contacts.create(
                        ContactProto.newBuilder().setFirstName("x").build())));
        assertThrows(IllegalStateException.class, () -> b2.drafts.create(alice, alice, "text"));
        assertFalse(b2.folders.removal(alice).passOn());
        b2.folders.startRemovingProfile(alice);
        b2.photos.update();
        b2.folders.update();
        assertNull(b2.haltedBy());
    }

    /**
     * A removed device is updated. Verifies that it joins again with the data of the others.
     */
    @Test
    void removedDeviceJoinsAgainAfterUpdate() {
        Device a = start("a", 1);
        Device b = start("b", 1);
        sync(b, a);
        settle(a, b);
        createContact(a, "a");
        createContact(b, "b");
        remove(a, b);
        a.network().sync.acknowledgeAll();
        update(a, 2);
        sync(b, a);
        ParticipantId previous = unit(b).participantId;
        assertTrue(b.read(() -> unit(b).isUpdateRequired()));

        update(b, 2);
        assertEquals(previous, unit(b).participantId);
        sync(b, a);
        assertNotEquals(previous, unit(b).participantId);
        // the new unit does not simulate the later version yet
        update(b, 2);
        sync(b, a);
        settle(a, b);
        assertSame(2, a, b);
        assertEquals(List.of("a"), contacts(b));
    }
}
