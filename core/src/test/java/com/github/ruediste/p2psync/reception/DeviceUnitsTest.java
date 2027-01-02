package com.github.ruediste.p2psync.reception;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit;
import com.github.ruediste.p2psync.profile.ProfileSettingsStore;
import com.github.ruediste.p2psync.reception.DeviceUnitsStore.DeviceUnits;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/** The units of each device and the settings, both part of the PROFILE unit. */
class DeviceUnitsTest {
    @TempDir
    Path tempDir;
    private final List<Device> devices = new ArrayList<>();

    @AfterEach
    void close() {
        devices.forEach(Device::close);
    }

    private Device start(String name) {
        var device = new Device();
        devices.add(device);
        device.start(tempDir.resolve(name + ".db").toString(), name);
        return device;
    }

    private static DeviceUnits local(Device device, ProfileId profile) {
        return device.read(() -> device.profileSyncUnit(profile).devices
                .get(device.profileSyncUnit(profile).participantId));
    }

    private static void transfer(Device source, Device target, ProfileId profile) {
        target.modify(() -> source.read(() -> {
            TestSyncUnits.transfer(source.profileSyncUnit(profile), target.profileSyncUnit(profile),
                    Integer.MAX_VALUE);
            return null;
        }));
        target.modify(() -> TestSyncUnits.merge(target.profileSyncUnit(profile)));
    }

    /**
     * Creates and leaves folders by a device with two profiles. Verifies that the entry of
     * each profile always contains exactly its own units, and is also recorded by starting the
     * application.
     */
    @Test
    void unitsOfTheProfileAreRecorded() {
        var device = start("a");
        var alice = device.createProfile("Alice");
        var bob = device.createProfile("Bob");
        var folder = device.folders.create(alice, "folder");
        var album = device.albums.create(bob, "album");
        device.deviceUnits.update();

        assertEquals(device.deviceId(), local(device, alice).deviceId());
        assertEquals(3, local(device, alice).units().size());
        assertEquals(device.read(() -> device.findFolder(folder).participantId),
                local(device, alice).units().get(folder));
        assertEquals(device.read(() -> device.findLibrary(alice).participantId),
                local(device, alice).units().get(PhotoSyncUnit.libraryId(alice)));
        assertTrue(local(device, bob).units().containsKey(album));
        assertFalse(local(device, bob).units().containsKey(folder));
        assertFalse(local(device, alice).units().containsKey(album));

        var carol = device.createProfile("Carol");
        device.close();
        var restarted = start("a");
        assertEquals(2, local(restarted, carol).units().size());
        assertEquals(3, local(restarted, alice).units().size());
    }

    /**
     * Exchanges the operations of two devices, and removes one of them. Verifies that each
     * device knows the participants of the other one, and that the entry of the removed one
     * disappears.
     */
    @Test
    void entriesAreReplicatedAndRemoved() {
        var a = start("a");
        var b = start("b");
        var alice = a.createProfile("Alice");
        a.deviceUnits.update();
        TestDevices.importAndJoin(b, a.exportAccessKey(alice), a);
        b.deviceUnits.update();
        transfer(b, a, alice);
        transfer(a, b, alice);

        var participant = b.read(() -> b.profileSyncUnit(alice).participantId);
        var onA = a.read(() -> a.profileSyncUnit(alice).devices.all());
        assertEquals(onA, b.read(() -> b.profileSyncUnit(alice).devices.all()));
        assertEquals(2, onA.size());
        assertEquals(b.deviceId(), onA.get(participant).deviceId());
        assertNotEquals(a.deviceId(), b.deviceId());

        a.modify(() -> a.profileSyncUnit(alice).removeParticipant(participant, alice));
        assertNull(a.read(() -> a.profileSyncUnit(alice).devices.get(participant)));
    }

    /**
     * Changes the setting concurrently on two devices. Verifies that both use the same value
     * afterwards, that 0 is kept as "never", and that invalid values are refused.
     */
    @Test
    void settingIsTheSameOnAllDevices() {
        var a = start("a");
        var b = start("b");
        var alice = a.createProfile("Alice");
        TestDevices.importAndJoin(b, a.exportAccessKey(alice), a);
        var onA = a.profileSyncUnit(alice).settings;
        var onB = b.profileSyncUnit(alice).settings;
        assertEquals(ProfileSettingsStore.DEFAULT_WARNING_DAYS, a.read(onA::missingChangesWarningDays));

        a.modify(() -> onA.setMissingChangesWarningDays(3));
        b.modify(() -> onB.setMissingChangesWarningDays(30));
        transfer(a, b, alice);
        transfer(b, a, alice);
        assertEquals(a.read(onA::missingChangesWarningDays), b.read(onB::missingChangesWarningDays));
        assertNotEquals(ProfileSettingsStore.DEFAULT_WARNING_DAYS, a.read(onA::missingChangesWarningDays));

        a.modify(() -> onA.setMissingChangesWarningDays(0));
        transfer(a, b, alice);
        assertEquals(0, b.read(onB::missingChangesWarningDays));
        assertThrows(IllegalArgumentException.class, () -> a.modify(() -> onA.setMissingChangesWarningDays(366)));
        assertNull(a.haltedBy());
    }
}
