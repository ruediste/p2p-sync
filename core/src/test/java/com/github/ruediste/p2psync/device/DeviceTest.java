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
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Device.DeviceUserConfigurationProto;
import com.github.ruediste.p2psync.proto.Device.DeviceUserConfigurationsProto;
import com.github.ruediste.p2psync.proto.Libp2P.KeyPairProto;
import com.github.ruediste.p2psync.proto.Libp2P.KeyType;
import com.github.ruediste.p2psync.proto.User.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.github.ruediste.p2psync.user.DeviceUserConfigs;
import com.github.ruediste.p2psync.user.UserSyncUnit;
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
     * Starting on a fresh database yields an empty user configuration list: no
     * user is created automatically. Verifies the list is available right after
     * the first start and stays empty after a restart. The empty list is
     * represented by a configuration block offset of 0, so nothing is stored.
     */
    @Test
    void initialConfigurationIsCreatedOnceAndReloaded() {
        var initial = device.deviceState.deviceUserConfigurations;
        long initialOffset = device.deviceState.deviceUserConfigurationsRef.blockOffset;
        assertNotNull(initial);
        assertEquals(0, initial.getConfigsCount());
        assertEquals(0, initialOffset);

        restartDevice();

        assertEquals(initial, device.deviceState.deviceUserConfigurations);
        assertEquals(initialOffset, device.deviceState.deviceUserConfigurationsRef.blockOffset);
        assertStorageConsistent();
    }

    /**
     * Replaces the user configurations, saves and restarts. Verifies the new
     * configurations are loaded. The key data is larger than a storage block, so
     * the configuration has to be stored in multiple blocks.
     */
    @Test
    void changedConfigurationSurvivesRestart() {
        var changed = DeviceUserConfigurationsProto.newBuilder()
                .addConfigs(configuration((byte) 1, 32))
                .addConfigs(configuration((byte) 2, 10_000))
                .build();
        device.deviceState.deviceUserConfigurations = changed;
        device.deviceState.deviceUserConfigurationsChanged = true;
        device.save();

        restartDevice();

        assertEquals(changed, device.deviceState.deviceUserConfigurations);
        assertStorageConsistent();
    }

    /**
     * Creates a user, which creates and saves its USER sync unit, and saves the
     * device again. Then restarts twice, saving in between without touching the
     * sync unit. Verifies after each restart that the sync unit is still
     * registered and loaded, and that its persisted root block can be loaded.
     */
    @Test
    void syncUnitSurvivesRestartAndSubsequentSave() {
        var owner = device.createUser("Alice");
        var id = UserSyncUnit.syncUnitId(owner);
        device.save();

        restartDevice();
        assertUserSyncUnitStored(id);

        device.save();
        restartDevice();
        assertUserSyncUnitStored(id);
    }

    private void assertUserSyncUnitStored(FullGuid id) {
        var entry = device.deviceState.syncUnitTree.get(id);
        assertNotNull(entry, "sync unit is not registered");
        assertEquals(SyncUnitType.USER, entry.type());
        assertTrue(device.deviceState.syncUnits.get(id) instanceof UserSyncUnit);
        var owner = UserSyncUnit.owner(id);
        UserSyncUnit.load(device.storage, owner, device.deviceState.userKey(owner), entry.rootBlockOffset());
        assertStorageConsistent();
    }

    /**
     * Fails before changing anything: by a validation, by a nested modification,
     * and by an unknown user. Verifies that the device can still be used.
     */
    @Test
    void failedValidationDoesNotBlockTheDevice() {
        var alice = device.createUser("Alice");
        assertThrows(IllegalArgumentException.class, () -> device.modify(
                () -> device.userSyncUnit(alice).contacts.create(ContactProto.getDefaultInstance())));
        assertThrows(IllegalStateException.class, () -> device.modify(() -> device.save()));
        assertThrows(IllegalArgumentException.class,
                () -> device.setUserLabel(DeviceUserConfigs.userId(DeviceUserConfigs.generate("other")), "new"));
        assertNull(device.blockedBy());
        device.setUserLabel(alice, "Alicia");
        assertStorageConsistent();
        assertEquals("Alicia", device.userConfigurations().get(0).getUserLabel());
    }

    /**
     * Fails after creating a contact, after only allocating an id, and while
     * committing. Verifies that the device cannot be used afterwards and stops its
     * network, and that the state before the modification is available after a
     * restart.
     */
    @Test
    void failureAfterAChangeBlocksTheDevice() throws Exception {
        var alice = device.createUser("Alice");
        var contact = ContactProto.newBuilder().setFirstName("Bob").build();
        var error = new IllegalStateException("test");
        List<Runnable> failing = List.of(
                () -> device.modify(() -> {
                    device.userSyncUnit(alice).contacts.create(contact);
                    throw error;
                }),
                () -> device.modify(() -> {
                    device.userSyncUnit(alice).nextGuid();
                    throw error;
                }),
                () -> {
                    device.storage.beforeCommit.addListener(ignored -> {
                        throw error;
                    });
                    device.createUser("Carol");
                });
        for (Runnable modification : failing) {
            device.startNetwork(NetworkConfig.loopback());
            var blocked = new CompletableFuture<Throwable>();
            device.blocked.addListener(blocked::complete);
            assertSame(error, assertThrows(IllegalStateException.class, modification::run));
            assertSame(error, blocked.get(10, TimeUnit.SECONDS));
            assertSame(error, device.blockedBy());
            for (Runnable access : List.<Runnable>of(() -> device.read(() -> null), () -> device.save(),
                    () -> device.setUserLabel(alice, "new"), () -> device.exportUserKeyPair(alice),
                    () -> device.startNetwork(NetworkConfig.loopback())))
                assertSame(error, assertThrows(DeviceBlockedException.class, access::run).getCause());
            for (int i = 0; device.network() != null; i++) {
                assertTrue(i < 1000, "The network was not stopped");
                Thread.sleep(10);
            }

            restartDevice();
            assertEquals(1, device.userConfigurations().size());
            assertEquals("Alice", device.userConfigurations().get(0).getUserLabel());
            assertEquals(List.of(), device.read(() -> device.userSyncUnit(alice).contacts.list()));
            assertStorageConsistent();
        }
    }

    /**
     * Creates two users and restarts the device. Verifies both are stored in
     * creation order with their labels, and that each has a usable key pair whose
     * user id matches the returned one: {@link DeviceUserConfigs#userId}
     * reconstructs the private key and checks it against the stored public key.
     */
    @Test
    void createdUsersSurviveRestart() {
        var alice = device.createUser("Alice");
        var bob = device.createUser("Bob");
        assertNotEquals(alice, bob);

        restartDevice();

        var configs = device.userConfigurations();
        assertEquals(2, configs.size());
        assertEquals("Alice", configs.get(0).getUserLabel());
        assertEquals(alice, DeviceUserConfigs.userId(configs.get(0)));
        assertEquals("Bob", configs.get(1).getUserLabel());
        assertEquals(bob, DeviceUserConfigs.userId(configs.get(1)));
        assertStorageConsistent();
    }

    /**
     * Sets the label of a user and restarts the device. Verifies the label
     * was persisted without changing the key pair, and that setting the label of
     * an unknown user is rejected.
     */
    @Test
    void userLabelSurvivesRestart() {
        var userId = device.createUser("");
        var before = device.userConfigurations().get(0);

        device.setUserLabel(userId, "Alice");
        restartDevice();

        var after = device.userConfigurations().get(0);
        assertEquals("Alice", after.getUserLabel());
        assertEquals(before.getKeyPair(), after.getKeyPair());
        var unknown = DeviceUserConfigs.userId(DeviceUserConfigs.generate(""));
        assertThrows(IllegalArgumentException.class, () -> device.setUserLabel(unknown, "Bob"));
        assertStorageConsistent();
    }

    /**
     * Exports a user of one device and imports it into a second device with its own
     * database, which already has a user of its own. Verifies the second device then
     * holds the same key pair and label as an additional user, which survives a
     * restart, and that importing the same user again is rejected.
     */
    @Test
    void exportedKeyPairCanBeImportedIntoAnotherDevice() {
        var userId = device.createUser("Alice");
        byte[] exported = device.exportUserKeyPair(userId);

        String otherDb = tempDir.resolve("other.db").toString();
        try (var other = new Device()) {
            other.start(otherDb);
            other.createUser("Bob");
            assertEquals(userId, other.importUserKeyPair(exported));
            assertThrows(IllegalArgumentException.class, () -> other.importUserKeyPair(exported));
        }
        try (var other = new Device()) {
            other.start(otherDb);
            List<DeviceUserConfigurationProto> configs = other.userConfigurations();
            assertEquals(2, configs.size());
            assertEquals(device.userConfigurations().get(0), configs.get(1));
        }
    }

    /**
     * Creates a user and imports one exported from another device. Verifies the
     * created user has a USER sync unit, while that of the imported user is not
     * available (it has to be joined from a device hosting the user), so accessing
     * its contacts fails, and no operations can be recorded. Removing and
     * re-importing a created user also leaves it without an available sync unit.
     */
    @Test
    void syncUnitOfImportedUserHasToBeJoined() {
        var created = device.createUser("Alice");
        assertTrue(device.hasUserSyncUnit(created));

        byte[] exported;
        String otherDb = tempDir.resolve("other.db").toString();
        try (var other = new Device()) {
            other.start(otherDb);
            exported = other.exportUserKeyPair(other.createUser("Bob"));
        }
        var imported = device.importUserKeyPair(exported);
        restartDevice();

        assertTrue(device.hasUserSyncUnit(created));
        assertFalse(device.hasUserSyncUnit(imported));
        assertThrows(IllegalStateException.class, () -> device.userSyncUnit(imported));
        var joining = device.findAnyUserSyncUnit(imported);
        assertTrue(joining.isJoining());
        assertThrows(IllegalStateException.class,
                () -> device.modify(() -> joining.record(UserSyncUnitOperationProto.getDefaultInstance())));
        assertNull(device.blockedBy());

        byte[] aliceExport = device.exportUserKeyPair(created);
        device.removeUser(created);
        device.importUserKeyPair(aliceExport);
        restartDevice();
        assertFalse(device.hasUserSyncUnit(created));
        assertStorageConsistent();
    }

    /**
     * Imports data that is not a valid exported key pair: garbage bytes, and a
     * key pair whose public key does not belong to its private key. Verifies
     * both are rejected and the device's configurations stay unchanged.
     */
    @Test
    void invalidKeyPairIsRejected() {
        var initial = device.userConfigurations();
        var valid = DeviceUserConfigs.generate("x");
        var mismatched = valid.toBuilder().setKeyPair(valid.getKeyPair().toBuilder()
                .setPublicKey(DeviceUserConfigs.generate("").getKeyPair().getPublicKey())).build();

        assertThrows(IllegalArgumentException.class, () -> device.importUserKeyPair(new byte[] { 1, 2, 3 }));
        assertThrows(IllegalArgumentException.class, () -> device.importUserKeyPair(mismatched.toByteArray()));
        assertThrows(IllegalArgumentException.class,
                () -> device.importUserKeyPair(configuration((byte) 1, 32).toByteArray()));
        assertEquals(initial, device.userConfigurations());
    }

    private static DeviceUserConfigurationProto configuration(byte fill, int keyLength) {
        byte[] key = new byte[keyLength];
        Arrays.fill(key, fill);
        return DeviceUserConfigurationProto.newBuilder()
                .setKeyPair(KeyPairProto.newBuilder()
                        .setType(KeyType.Ed25519)
                        .setPrivateKey(ByteString.copyFrom(key))
                        .setPublicKey(ByteString.copyFrom(key)))
                .build();
    }

    /**
     * Removes a user with contacts. Verifies its sync unit is removed from the
     * device and the storage, and the storage stays consistent.
     */
    @Test
    void removingUserRemovesSyncUnit() {
        var alice = device.createUser("Alice");
        device.modify(
                () -> device.userSyncUnit(alice).contacts.create(ContactProto.newBuilder().setFirstName("Bob").build()));
        var id = UserSyncUnit.syncUnitId(alice);
        assertTrue(device.deviceState.syncUnitTree.contains(id));

        device.removeUser(alice);
        restartDevice();

        assertFalse(device.deviceState.syncUnitTree.contains(id));
        assertFalse(device.deviceState.syncUnits.containsKey(id));
        assertStorageConsistent();
    }
}
