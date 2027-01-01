package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.folder.SharedFolderStore;
import com.github.ruediste.p2psync.folder.SharedFolderSyncUnit;
import com.github.ruediste.p2psync.folder.TestSharedFolders;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantProfileAddOperationProto;
import com.github.ruediste.p2psync.proto.Unit.UnitOperationProto;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
import com.github.ruediste.p2psync.status.VersionAvailability;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;

/**
 * Tests that only managers of a shared folder can pause outdated devices by activating a unit
 * version. All devices host alice, who created the folder, so they can synchronize with each
 * other over loopback TCP. Two of them also host another member each. All but the outdated
 * device simulate supporting version 2.
 */
@Tag("integration") // takes longer than a second
class VersionActivationTest {
    @TempDir
    Path tempDir;

    private final Map<String, Device> devices = new LinkedHashMap<>();
    private ProfileId alice;
    private ProfileId bob;
    private ProfileId carol;
    private FullGuid folder;
    private Device a;
    private Device withBob;
    private Device withCarol;
    private Device outdated;

    @BeforeEach
    void setUp() {
        a = open("a");
        alice = a.createProfile("Alice");
        folder = TestSharedFolders.create(a, alice, "folder");
        withBob = join("withBob");
        bob = withBob.createProfile("Bob");
        withCarol = join("withCarol");
        carol = withCarol.createProfile("Carol");
        outdated = join("outdated");
        setRole(a, alice, bob, SharedUnitRole.VIEWER);
        setRole(a, alice, carol, SharedUnitRole.VIEWER);
        settle();
        addProfile(withBob, bob);
        addProfile(withCarol, carol);
        for (Device device : List.of(a, withBob, withCarol))
            device.modify(() -> TestSyncUnits.update(unit(device), 2));
        settle();
        assertEquals(1, version(a));
        assertTrue(withBob.read(() -> unit(withBob).isParticipating(bob)));
        assertTrue(withCarol.read(() -> unit(withCarol).isParticipating(carol)));
    }

    @AfterEach
    void tearDown() {
        devices.values().forEach(Device::close);
        for (String name : devices.keySet()) {
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, file(name));
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private String file(String name) {
        return tempDir.resolve(name + ".db").toString();
    }

    private Device open(String name) {
        Device device = new Device();
        devices.put(name, device);
        device.start(file(name));
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    private Device join(String name) {
        Device device = open(name);
        device.importAccessKey(a.exportAccessKey(alice));
        sync(device, a);
        device.modify(() -> device.joinFolder(folder));
        sync(device, a);
        assertTrue(device.read(() -> device.findFolder(folder) != null));
        return device;
    }

    /** A further profile of the device starts to take part in the folder. */
    private void addProfile(Device device, ProfileId profile) {
        device.modify(() -> device.profileSyncUnit(profile).folders.set(folder, "folder"));
        if (!device.read(() -> unit(device).isParticipating(profile)))
            record(device, profile, CommonOperationProto.newBuilder()
                    .setParticipantProfileAdd(ParticipantProfileAddOperationProto.getDefaultInstance()).build());
    }

    private static void sync(Device target, Device source) {
        target.network().peerFound(source.network().self());
        var connection = target.network().connect(source.network().self().getPeerId());
        assertTrue(target.network().sync.retrieveAll(connection, () -> false));
    }

    /** Exchanges operations and acknowledgments until all devices have everything they can receive. */
    private void settle() {
        for (int i = 0; i < 4; i++) {
            for (Device target : devices.values()) {
                for (Device source : devices.values()) {
                    if (source != target)
                        sync(target, source);
                }
                target.network().sync.acknowledgeAll();
                target.network().sync.truncateAll();
            }
        }
    }

    private SharedFolderSyncUnit unit(Device device) {
        return device.findFolder(folder);
    }

    private int version(Device device) {
        return device.read(() -> unit(device).unitVersion());
    }

    private boolean isPaused(Device device) {
        return device.read(() -> unit(device).isPaused());
    }

    private String describe(Device device) {
        return device.read(() -> TestSharedFolders.describe(unit(device)) + "\n"
                + TestSyncUnits.describeDevices(unit(device)));
    }

    private void setRole(Device device, ProfileId profile, ProfileId member, SharedUnitRole role) {
        device.modify(() -> unit(device).setMember(profile, member, role));
    }

    private void createDirectory(Device device, String name) {
        device.modify(() -> unit(device).files.createDirectory(alice, SharedFolderStore.ROOT, name));
    }

    private boolean hasDirectory(Device device, String name) {
        return describe(device).contains(name);
    }

    /** Records an operation without checking whether the profile may do this. */
    private void record(Device device, ProfileId profile, CommonOperationProto operation) {
        device.modify(() -> ((OperationBasedSyncUnit<?>) unit(device)).record(
                UnitOperationProto.newBuilder().setCommon(operation).build().toByteString(), profile));
    }

    private void activate(Device device, ProfileId profile) {
        record(device, profile, ParticipantStore.versionActivateOperation(2));
    }

    /** Makes the later operations of a device later than those of the others. */
    private void advanceClock(Device device, int count) {
        for (int i = 0; i < count; i++)
            createDirectory(device, "clock" + i + devices.entrySet().stream()
                    .filter(entry -> entry.getValue() == device).findFirst().orElseThrow().getKey());
    }

    private void assertSame(int version) {
        for (Device device : devices.values()) {
            assertFalse(isPaused(device));
            assertEquals(version, version(device));
            assertEquals(describe(a), describe(device));
        }
    }

    /**
     * A viewer activates a version using a modified application, and another device then makes
     * a change. Verifies that the outdated device is not paused and receives the change in the
     * same synchronization, and that the version is not active anywhere.
     */
    @Test
    void viewerCannotPauseOutdatedDevice() {
        assertThrows(IllegalArgumentException.class,
                () -> withBob.modify(() -> unit(withBob).activateVersion(2, bob)));
        activate(withBob, bob);
        // one which its author does not support itself has no effect either
        record(withBob, alice, ParticipantStore.versionActivateOperation(999));
        createDirectory(withBob, "after");
        sync(outdated, withBob);
        assertFalse(isPaused(outdated));
        assertTrue(hasDirectory(outdated, "after"), describe(outdated));
        settle();
        assertSame(1);
    }

    /**
     * A manager activates the version, and changes are made on both sides. Verifies that the
     * outdated device is paused, also after a restart and after removing obsolete operations,
     * that its own changes still arrive, and that it has the same state once it is updated.
     */
    @Test
    void managerPausesOutdatedDevice() {
        setRole(a, alice, bob, SharedUnitRole.MANAGER);
        settle();
        withBob.modify(() -> unit(withBob).activateVersion(2, bob));
        createDirectory(withBob, "after");
        sync(outdated, withBob);
        assertTrue(isPaused(outdated));
        assertEquals(1, version(outdated));
        createDirectory(outdated, "paused");
        settle();
        assertTrue(isPaused(outdated));
        assertFalse(hasDirectory(outdated, "after"));
        assertTrue(hasDirectory(a, "paused"));
        // more than the interval between two snapshots
        outdated.modify(() -> {
            for (int i = 0; i < 1100; i++)
                unit(outdated).renameParticipant(unit(outdated).participantId, "name" + i, alice);
        });
        settle();

        devices.get("outdated").close();
        outdated = open("outdated");
        assertTrue(isPaused(outdated));
        outdated.modify(() -> TestSyncUnits.update(unit(outdated), 2));
        settle();
        assertSame(2);
        assertTrue(hasDirectory(outdated, "after"));
    }

    /**
     * A manager activates the version without knowing that their role has been changed before.
     * The outdated device only learns about this after it has been paused. Verifies that it is
     * not paused anymore then, and receives the later changes of another device. Those the former
     * manager made using the activated version have no effect on any device.
     */
    @Test
    void earlierRoleChangeEndsPause() {
        setRole(a, alice, bob, SharedUnitRole.MANAGER);
        settle();
        setRole(a, alice, bob, SharedUnitRole.VIEWER);
        advanceClock(withBob, 5);
        activate(withBob, bob);
        createDirectory(withBob, "ineffective");
        advanceClock(withCarol, 10);
        createDirectory(withCarol, "after");
        sync(withBob, withCarol);
        sync(outdated, withBob);
        assertTrue(isPaused(outdated));
        createDirectory(outdated, "paused");
        assertEquals(2, version(withBob));

        sync(outdated, a);
        assertFalse(isPaused(outdated));
        sync(outdated, withBob);
        assertTrue(hasDirectory(outdated, "after"));
        settle();
        assertSame(1);
        assertFalse(hasDirectory(a, "ineffective"));
    }

    /**
     * The activation has no effect at first, as its author was demoted. But the one who did this
     * had been demoted even earlier, which the outdated device learns last, after receiving
     * further changes. Verifies that it is paused then, and has the same state after the update.
     */
    @Test
    void earlierRoleChangeCausesPause() {
        setRole(a, alice, bob, SharedUnitRole.MANAGER);
        setRole(a, alice, carol, SharedUnitRole.MANAGER);
        settle();
        setRole(a, alice, carol, SharedUnitRole.VIEWER);
        advanceClock(withCarol, 3);
        setRole(withCarol, carol, bob, SharedUnitRole.VIEWER);
        advanceClock(withBob, 10);
        activate(withBob, bob);
        advanceClock(withCarol, 15);
        createDirectory(withCarol, "after");

        sync(outdated, withCarol);
        sync(outdated, withBob);
        assertFalse(isPaused(outdated));
        assertTrue(hasDirectory(outdated, "after"));
        createDirectory(outdated, "own");
        sync(outdated, a);
        assertTrue(isPaused(outdated));
        settle();
        assertTrue(isPaused(outdated));
        assertEquals(2, version(a));

        outdated.modify(() -> TestSyncUnits.update(unit(outdated), 2));
        settle();
        assertSame(2);
        assertTrue(hasDirectory(a, "own"));
    }

    /**
     * Verifies who can use a function of version 2 before all devices are updated: a manager can
     * activate it, a viewer and the outdated device cannot. Both updated ones are told which
     * device is outdated, and the function is available after the activation.
     */
    @Test
    void availabilityNamesOutdatedDevices() {
        String name = outdated.read(() -> unit(outdated).participants().stream().filter(Participant::local)
                .findFirst().orElseThrow().name());
        assertEquals(new VersionAvailability(false, List.of(name), true),
                a.status.versionAvailability(folder, 2, alice));
        assertEquals(new VersionAvailability(false, List.of(name), false),
                withBob.status.versionAvailability(folder, 2, bob));
        assertFalse(outdated.status.versionAvailability(folder, 2, alice).canActivate());
        assertTrue(outdated.status.versionAvailability(folder, 1, alice).available());

        a.modify(() -> unit(a).activateVersion(2, alice));
        sync(outdated, a);
        assertEquals(new VersionAvailability(true, List.of(), false),
                a.status.versionAvailability(folder, 2, alice));
        assertEquals(new VersionAvailability(false, List.of(), false),
                outdated.status.versionAvailability(folder, 2, alice));
    }
}
