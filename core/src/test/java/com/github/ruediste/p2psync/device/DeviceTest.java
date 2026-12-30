package com.github.ruediste.p2psync.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationsProto;
import com.github.ruediste.p2psync.proto.Libp2P.KeyPairProto;
import com.github.ruediste.p2psync.proto.Libp2P.KeyType;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.google.protobuf.ByteString;

/**
 * Verifies that the state of a {@link Device} survives closing the device and
 * starting a new instance from the same database file.
 */
public class DeviceTest {

    @TempDir
    Path tempDir;

    private String dbPath;
    private Device device;

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("device.db").toString();
        startDevice();
    }

    @AfterEach
    void tearDown() {
        device.close();
    }

    private void startDevice() {
        device = new Device();
        device.start(dbPath);
    }

    private void restartDevice() {
        device.close();
        startDevice();
    }

    /**
     * Checks the committed state, then restarts the device as the check closes its
     * storage.
     */
    private void assertStorageConsistent() {
        var report = StorageCheck.check(device.storage, dbPath);
        startDevice();
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    /**
     * Starting on a fresh database yields an empty profile configuration list: no
     * profile is created automatically. Verifies the list is available right after
     * the first start and stays empty after a restart. The empty list is
     * represented by a configuration block offset of 0, so nothing is stored.
     */
    @Test
    void initialConfigurationIsCreatedOnceAndReloaded() {
        var initial = device.deviceState.deviceProfileConfigurations;
        long initialOffset = device.deviceState.deviceProfileConfigurationsRef.blockOffset;
        assertNotNull(initial);
        assertEquals(0, initial.getConfigsCount());
        assertEquals(0, initialOffset);

        restartDevice();

        assertEquals(initial, device.deviceState.deviceProfileConfigurations);
        assertEquals(initialOffset, device.deviceState.deviceProfileConfigurationsRef.blockOffset);
        assertStorageConsistent();
    }

    /**
     * Replaces the profile configurations, saves and restarts. Verifies the new
     * configurations are loaded. The key data is larger than a storage block, so
     * the configuration has to be stored in multiple blocks.
     */
    @Test
    void changedConfigurationSurvivesRestart() {
        var changed = DeviceProfileConfigurationsProto.newBuilder()
                .addConfigs(configuration((byte) 1, 32))
                .addConfigs(configuration((byte) 2, 10_000))
                .build();
        device.deviceState.deviceProfileConfigurations = changed;
        device.deviceState.deviceProfileConfigurationsChanged = true;
        device.save();

        restartDevice();

        assertEquals(changed, device.deviceState.deviceProfileConfigurations);
        assertStorageConsistent();
    }

    /**
     * Creates a profile, which creates and saves its PROFILE sync unit, and saves the
     * device again. Then restarts twice, saving in between without touching the
     * sync unit. Verifies after each restart that the sync unit is still
     * registered and loaded, and that its persisted root block can be loaded.
     */
    @Test
    void syncUnitSurvivesRestartAndSubsequentSave() {
        var owner = device.createProfile("Alice");
        var id = ProfileSyncUnit.syncUnitId(owner);
        device.save();

        restartDevice();
        assertProfileSyncUnitStored(id);

        device.save();
        restartDevice();
        assertProfileSyncUnitStored(id);
    }

    private void assertProfileSyncUnitStored(FullGuid id) {
        var entry = device.deviceState.syncUnitTree.get(id);
        assertNotNull(entry, "sync unit is not registered");
        assertEquals(SyncUnitType.PROFILE, entry.type());
        assertTrue(device.deviceState.syncUnits.get(id) instanceof ProfileSyncUnit);
        var owner = ProfileSyncUnit.owner(id);
        ProfileSyncUnit.load(device.storage, owner, device.deviceState.accessKey(owner), entry.rootBlockOffset());
        assertStorageConsistent();
    }

    /**
     * Fails before changing anything: by a validation, by a nested modification,
     * and by an unknown profile. Verifies that the device can still be used.
     */
    @Test
    void failedValidationDoesNotBlockTheDevice() {
        var alice = device.createProfile("Alice");
        assertThrows(IllegalArgumentException.class, () -> device.modify(
                () -> device.profileSyncUnit(alice).contacts.create(ContactProto.getDefaultInstance())));
        assertThrows(IllegalStateException.class, () -> device.modify(() -> device.save()));
        assertThrows(IllegalArgumentException.class,
                () -> device.setProfileName(DeviceProfileConfigs.profileId(DeviceProfileConfigs.generate("other")),
                        "new"));
        assertNull(device.blockedBy());
        device.setProfileName(alice, "Alicia");
        assertStorageConsistent();
        assertEquals("Alicia", device.profileConfigurations().get(0).getProfileName());
    }

    /**
     * Fails after creating a contact, after only allocating an id, and while
     * committing. Verifies that the device cannot be used afterwards and stops its
     * network, and that the state before the modification is available after a
     * restart.
     */
    @Test
    void failureAfterAChangeBlocksTheDevice() throws Exception {
        var alice = device.createProfile("Alice");
        var contact = ContactProto.newBuilder().setFirstName("Bob").build();
        var error = new IllegalStateException("test");
        List<Runnable> failing = List.of(
                () -> device.modify(() -> {
                    device.profileSyncUnit(alice).contacts.create(contact);
                    throw error;
                }),
                () -> device.modify(() -> {
                    device.profileSyncUnit(alice).nextGuid();
                    throw error;
                }),
                () -> {
                    device.storage.beforeCommit.addListener(ignored -> {
                        throw error;
                    });
                    device.createProfile("Carol");
                });
        for (Runnable modification : failing) {
            device.startNetwork(NetworkConfig.loopback());
            var blocked = new CompletableFuture<Throwable>();
            device.blocked.addListener(blocked::complete);
            assertSame(error, assertThrows(IllegalStateException.class, modification::run));
            assertSame(error, blocked.get(10, TimeUnit.SECONDS));
            assertSame(error, device.blockedBy());
            for (Runnable access : List.<Runnable>of(() -> device.read(() -> null), () -> device.save(),
                    () -> device.setProfileName(alice, "new"), () -> device.exportAccessKey(alice),
                    () -> device.startNetwork(NetworkConfig.loopback())))
                assertSame(error, assertThrows(DeviceBlockedException.class, access::run).getCause());
            for (int i = 0; device.network() != null; i++) {
                assertTrue(i < 1000, "The network was not stopped");
                Thread.sleep(10);
            }

            restartDevice();
            assertEquals(1, device.profileConfigurations().size());
            assertEquals("Alice", device.profileConfigurations().get(0).getProfileName());
            assertEquals(List.of(), device.read(() -> device.profileSyncUnit(alice).contacts.list()));
            assertStorageConsistent();
        }
    }

    /**
     * Creates two profiles and restarts the device. Verifies both are stored in
     * creation order with their names, and that each has a usable access key whose
     * profile id matches the returned one: {@link DeviceProfileConfigs#profileId}
     * reconstructs the private key and checks it against the stored public key.
     */
    @Test
    void createdProfilesSurviveRestart() {
        var alice = device.createProfile("Alice");
        var bob = device.createProfile("Bob");
        assertNotEquals(alice, bob);

        restartDevice();

        var configs = device.profileConfigurations();
        assertEquals(2, configs.size());
        assertEquals("Alice", configs.get(0).getProfileName());
        assertEquals(alice, DeviceProfileConfigs.profileId(configs.get(0)));
        assertEquals("Bob", configs.get(1).getProfileName());
        assertEquals(bob, DeviceProfileConfigs.profileId(configs.get(1)));
        assertStorageConsistent();
    }

    /**
     * Sets the name of a profile and restarts the device. Verifies the name
     * was persisted without changing the access key, and that setting the name of
     * an unknown profile is rejected.
     */
    @Test
    void profileNameSurvivesRestart() {
        var profileId = device.createProfile("");
        var before = device.profileConfigurations().get(0);

        device.setProfileName(profileId, "Alice");
        restartDevice();

        var after = device.profileConfigurations().get(0);
        assertEquals("Alice", after.getProfileName());
        assertEquals(before.getAccessKey(), after.getAccessKey());
        var unknown = DeviceProfileConfigs.profileId(DeviceProfileConfigs.generate(""));
        assertThrows(IllegalArgumentException.class, () -> device.setProfileName(unknown, "Bob"));
        assertStorageConsistent();
    }

    /**
     * Exports a profile of one device and imports it into a second device with its own
     * database, which already has a profile of its own. Verifies the second device then
     * holds the same access key and name as an additional profile, which survives a
     * restart, and that importing the same profile again is rejected.
     */
    @Test
    void exportedAccessKeyCanBeImportedIntoAnotherDevice() {
        var profileId = device.createProfile("Alice");
        byte[] exported = device.exportAccessKey(profileId);

        String otherDb = tempDir.resolve("other.db").toString();
        try (var other = new Device()) {
            other.start(otherDb);
            other.createProfile("Bob");
            assertEquals(profileId, other.importAccessKey(exported));
            assertThrows(IllegalArgumentException.class, () -> other.importAccessKey(exported));
        }
        try (var other = new Device()) {
            other.start(otherDb);
            List<DeviceProfileConfigurationProto> configs = other.profileConfigurations();
            assertEquals(2, configs.size());
            assertEquals(device.profileConfigurations().get(0), configs.get(1));
        }
    }

    /**
     * Creates a profile and imports one exported from another device. Verifies the
     * created profile has a PROFILE sync unit, while that of the imported profile is not
     * available (it has to be joined from a device hosting the profile), so accessing
     * its contacts fails, and no operations can be recorded. Removing and
     * re-importing a created profile also leaves it without an available sync unit.
     */
    @Test
    void syncUnitOfImportedProfileHasToBeJoined() {
        var created = device.createProfile("Alice");
        assertTrue(device.hasProfileSyncUnit(created));

        byte[] exported;
        String otherDb = tempDir.resolve("other.db").toString();
        try (var other = new Device()) {
            other.start(otherDb);
            exported = other.exportAccessKey(other.createProfile("Bob"));
        }
        var imported = device.importAccessKey(exported);
        restartDevice();

        assertTrue(device.hasProfileSyncUnit(created));
        assertFalse(device.hasProfileSyncUnit(imported));
        assertThrows(IllegalStateException.class, () -> device.profileSyncUnit(imported));
        var joining = device.findAnyProfileSyncUnit(imported);
        assertTrue(joining.isJoining());
        assertThrows(IllegalStateException.class,
                () -> device.modify(() -> joining.record(ProfileSyncUnitOperationProto.getDefaultInstance())));
        assertNull(device.blockedBy());

        byte[] aliceExport = device.exportAccessKey(created);
        device.removeProfile(created);
        device.importAccessKey(aliceExport);
        restartDevice();
        assertFalse(device.hasProfileSyncUnit(created));
        assertStorageConsistent();
    }

    /**
     * Imports data that is not a valid exported access key: garbage bytes, and a
     * access key whose public key does not belong to its private key. Verifies
     * both are rejected and the device's configurations stay unchanged.
     */
    @Test
    void invalidAccessKeyIsRejected() {
        var initial = device.profileConfigurations();
        var valid = DeviceProfileConfigs.generate("x");
        var mismatched = valid.toBuilder().setAccessKey(valid.getAccessKey().toBuilder()
                .setPublicKey(DeviceProfileConfigs.generate("").getAccessKey().getPublicKey())).build();

        assertThrows(IllegalArgumentException.class, () -> device.importAccessKey(new byte[] { 1, 2, 3 }));
        assertThrows(IllegalArgumentException.class, () -> device.importAccessKey(mismatched.toByteArray()));
        assertThrows(IllegalArgumentException.class,
                () -> device.importAccessKey(configuration((byte) 1, 32).toByteArray()));
        assertEquals(initial, device.profileConfigurations());
    }

    private static DeviceProfileConfigurationProto configuration(byte fill, int keyLength) {
        byte[] key = new byte[keyLength];
        Arrays.fill(key, fill);
        return DeviceProfileConfigurationProto.newBuilder()
                .setAccessKey(KeyPairProto.newBuilder()
                        .setType(KeyType.Ed25519)
                        .setPrivateKey(ByteString.copyFrom(key))
                        .setPublicKey(ByteString.copyFrom(key)))
                .build();
    }

    /**
     * Removes a profile with contacts. Verifies its sync unit is removed from the
     * device and the storage, and the storage stays consistent.
     */
    @Test
    void removingProfileRemovesSyncUnit() {
        var alice = device.createProfile("Alice");
        device.modify(
                () -> device.profileSyncUnit(alice).contacts.create(ContactProto.newBuilder().setFirstName("Bob")
                        .build()));
        var id = ProfileSyncUnit.syncUnitId(alice);
        assertTrue(device.deviceState.syncUnitTree.contains(id));

        device.removeProfile(alice);
        restartDevice();

        assertFalse(device.deviceState.syncUnitTree.contains(id));
        assertFalse(device.deviceState.syncUnits.containsKey(id));
        assertStorageConsistent();
    }
}
