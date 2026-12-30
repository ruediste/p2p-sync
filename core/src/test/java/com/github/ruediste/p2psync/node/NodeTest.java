package com.github.ruediste.p2psync.node;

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
import com.github.ruediste.p2psync.proto.Libp2P.KeyPairProto;
import com.github.ruediste.p2psync.proto.Libp2P.KeyType;
import com.github.ruediste.p2psync.proto.Node.NodeUserConfigurationProto;
import com.github.ruediste.p2psync.proto.Node.NodeUserConfigurationsProto;
import com.github.ruediste.p2psync.proto.User.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.github.ruediste.p2psync.user.NodeUserConfigs;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.google.protobuf.ByteString;

/**
 * Verifies that the state of a {@link Node} survives closing the node and
 * starting a new instance from the same database file.
 */
public class NodeTest {

    @TempDir
    Path tempDir;

    private String dbPath;
    private Node node;

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("node.db").toString();
        startNode();
    }

    @AfterEach
    void tearDown() {
        node.close();
    }

    private void startNode() {
        node = new Node();
        node.start(dbPath);
    }

    private void restartNode() {
        node.close();
        startNode();
    }

    /**
     * Checks the committed state, then restarts the node as the check closes its
     * storage.
     */
    private void assertStorageConsistent() {
        var report = StorageCheck.check(node.storage, dbPath);
        startNode();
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
        var initial = node.nodeState.nodeUserConfigurations;
        long initialOffset = node.nodeState.nodeUserConfigurationsRef.blockOffset;
        assertNotNull(initial);
        assertEquals(0, initial.getConfigsCount());
        assertEquals(0, initialOffset);

        restartNode();

        assertEquals(initial, node.nodeState.nodeUserConfigurations);
        assertEquals(initialOffset, node.nodeState.nodeUserConfigurationsRef.blockOffset);
        assertStorageConsistent();
    }

    /**
     * Replaces the user configurations, saves and restarts. Verifies the new
     * configurations are loaded. The key data is larger than a storage block, so
     * the configuration has to be stored in multiple blocks.
     */
    @Test
    void changedConfigurationSurvivesRestart() {
        var changed = NodeUserConfigurationsProto.newBuilder()
                .addConfigs(configuration((byte) 1, 32))
                .addConfigs(configuration((byte) 2, 10_000))
                .build();
        node.nodeState.nodeUserConfigurations = changed;
        node.nodeState.nodeUserConfigurationsChanged = true;
        node.save();

        restartNode();

        assertEquals(changed, node.nodeState.nodeUserConfigurations);
        assertStorageConsistent();
    }

    /**
     * Creates a user, which creates and saves its USER sync unit, and saves the
     * node again. Then restarts twice, saving in between without touching the
     * sync unit. Verifies after each restart that the sync unit is still
     * registered and loaded, and that its persisted root block can be loaded.
     */
    @Test
    void syncUnitSurvivesRestartAndSubsequentSave() {
        var owner = node.createUser("Alice");
        var id = UserSyncUnit.syncUnitId(owner);
        node.save();

        restartNode();
        assertUserSyncUnitStored(id);

        node.save();
        restartNode();
        assertUserSyncUnitStored(id);
    }

    private void assertUserSyncUnitStored(FullGuid id) {
        var entry = node.nodeState.syncUnitTree.get(id);
        assertNotNull(entry, "sync unit is not registered");
        assertEquals(SyncUnitType.USER, entry.type());
        assertTrue(node.nodeState.syncUnits.get(id) instanceof UserSyncUnit);
        var owner = UserSyncUnit.owner(id);
        UserSyncUnit.load(node.storage, owner, node.nodeState.userKey(owner), entry.rootBlockOffset());
        assertStorageConsistent();
    }

    /**
     * Fails before changing anything: by a validation, by a nested modification,
     * and by an unknown user. Verifies that the node can still be used.
     */
    @Test
    void failedValidationDoesNotBlockTheNode() {
        var alice = node.createUser("Alice");
        assertThrows(IllegalArgumentException.class, () -> node.modify(
                () -> node.userSyncUnit(alice).contacts.create(ContactProto.getDefaultInstance())));
        assertThrows(IllegalStateException.class, () -> node.modify(() -> node.save()));
        assertThrows(IllegalArgumentException.class,
                () -> node.setUserLabel(NodeUserConfigs.userId(NodeUserConfigs.generate("other")), "new"));
        assertNull(node.blockedBy());
        node.setUserLabel(alice, "Alicia");
        assertStorageConsistent();
        assertEquals("Alicia", node.userConfigurations().get(0).getUserLabel());
    }

    /**
     * Fails after creating a contact, after only allocating an id, and while
     * committing. Verifies that the node cannot be used afterwards and stops its
     * network, and that the state before the modification is available after a
     * restart.
     */
    @Test
    void failureAfterAChangeBlocksTheNode() throws Exception {
        var alice = node.createUser("Alice");
        var contact = ContactProto.newBuilder().setFirstName("Bob").build();
        var error = new IllegalStateException("test");
        List<Runnable> failing = List.of(
                () -> node.modify(() -> {
                    node.userSyncUnit(alice).contacts.create(contact);
                    throw error;
                }),
                () -> node.modify(() -> {
                    node.userSyncUnit(alice).nextGuid();
                    throw error;
                }),
                () -> {
                    node.storage.beforeCommit.addListener(ignored -> {
                        throw error;
                    });
                    node.createUser("Carol");
                });
        for (Runnable modification : failing) {
            node.startNetwork(NetworkConfig.loopback());
            var blocked = new CompletableFuture<Throwable>();
            node.blocked.addListener(blocked::complete);
            assertSame(error, assertThrows(IllegalStateException.class, modification::run));
            assertSame(error, blocked.get(10, TimeUnit.SECONDS));
            assertSame(error, node.blockedBy());
            for (Runnable access : List.<Runnable>of(() -> node.read(() -> null), () -> node.save(),
                    () -> node.setUserLabel(alice, "new"), () -> node.exportUserKeyPair(alice),
                    () -> node.startNetwork(NetworkConfig.loopback())))
                assertSame(error, assertThrows(NodeBlockedException.class, access::run).getCause());
            for (int i = 0; node.network() != null; i++) {
                assertTrue(i < 1000, "The network was not stopped");
                Thread.sleep(10);
            }

            restartNode();
            assertEquals(1, node.userConfigurations().size());
            assertEquals("Alice", node.userConfigurations().get(0).getUserLabel());
            assertEquals(List.of(), node.read(() -> node.userSyncUnit(alice).contacts.list()));
            assertStorageConsistent();
        }
    }

    /**
     * Creates two users and restarts the node. Verifies both are stored in
     * creation order with their labels, and that each has a usable key pair whose
     * user id matches the returned one: {@link NodeUserConfigs#userId}
     * reconstructs the private key and checks it against the stored public key.
     */
    @Test
    void createdUsersSurviveRestart() {
        var alice = node.createUser("Alice");
        var bob = node.createUser("Bob");
        assertNotEquals(alice, bob);

        restartNode();

        var configs = node.userConfigurations();
        assertEquals(2, configs.size());
        assertEquals("Alice", configs.get(0).getUserLabel());
        assertEquals(alice, NodeUserConfigs.userId(configs.get(0)));
        assertEquals("Bob", configs.get(1).getUserLabel());
        assertEquals(bob, NodeUserConfigs.userId(configs.get(1)));
        assertStorageConsistent();
    }

    /**
     * Sets the label of a user and restarts the node. Verifies the label
     * was persisted without changing the key pair, and that setting the label of
     * an unknown user is rejected.
     */
    @Test
    void userLabelSurvivesRestart() {
        var userId = node.createUser("");
        var before = node.userConfigurations().get(0);

        node.setUserLabel(userId, "Alice");
        restartNode();

        var after = node.userConfigurations().get(0);
        assertEquals("Alice", after.getUserLabel());
        assertEquals(before.getKeyPair(), after.getKeyPair());
        var unknown = NodeUserConfigs.userId(NodeUserConfigs.generate(""));
        assertThrows(IllegalArgumentException.class, () -> node.setUserLabel(unknown, "Bob"));
        assertStorageConsistent();
    }

    /**
     * Exports a user of one node and imports it into a second node with its own
     * database, which already has a user of its own. Verifies the second node then
     * holds the same key pair and label as an additional user, which survives a
     * restart, and that importing the same user again is rejected.
     */
    @Test
    void exportedKeyPairCanBeImportedIntoAnotherNode() {
        var userId = node.createUser("Alice");
        byte[] exported = node.exportUserKeyPair(userId);

        String otherDb = tempDir.resolve("other.db").toString();
        try (var other = new Node()) {
            other.start(otherDb);
            other.createUser("Bob");
            assertEquals(userId, other.importUserKeyPair(exported));
            assertThrows(IllegalArgumentException.class, () -> other.importUserKeyPair(exported));
        }
        try (var other = new Node()) {
            other.start(otherDb);
            List<NodeUserConfigurationProto> configs = other.userConfigurations();
            assertEquals(2, configs.size());
            assertEquals(node.userConfigurations().get(0), configs.get(1));
        }
    }

    /**
     * Creates a user and imports one exported from another node. Verifies the
     * created user has a USER sync unit, while that of the imported user is not
     * available (it has to be joined from a node hosting the user), so accessing
     * its contacts fails, and no operations can be recorded. Removing and
     * re-importing a created user also leaves it without an available sync unit.
     */
    @Test
    void syncUnitOfImportedUserHasToBeJoined() {
        var created = node.createUser("Alice");
        assertTrue(node.hasUserSyncUnit(created));

        byte[] exported;
        String otherDb = tempDir.resolve("other.db").toString();
        try (var other = new Node()) {
            other.start(otherDb);
            exported = other.exportUserKeyPair(other.createUser("Bob"));
        }
        var imported = node.importUserKeyPair(exported);
        restartNode();

        assertTrue(node.hasUserSyncUnit(created));
        assertFalse(node.hasUserSyncUnit(imported));
        assertThrows(IllegalStateException.class, () -> node.userSyncUnit(imported));
        var joining = node.findAnyUserSyncUnit(imported);
        assertTrue(joining.isJoining());
        assertThrows(IllegalStateException.class,
                () -> node.modify(() -> joining.record(UserSyncUnitOperationProto.getDefaultInstance())));
        assertNull(node.blockedBy());

        byte[] aliceExport = node.exportUserKeyPair(created);
        node.removeUser(created);
        node.importUserKeyPair(aliceExport);
        restartNode();
        assertFalse(node.hasUserSyncUnit(created));
        assertStorageConsistent();
    }

    /**
     * Imports data that is not a valid exported key pair: garbage bytes, and a
     * key pair whose public key does not belong to its private key. Verifies
     * both are rejected and the node's configurations stay unchanged.
     */
    @Test
    void invalidKeyPairIsRejected() {
        var initial = node.userConfigurations();
        var valid = NodeUserConfigs.generate("x");
        var mismatched = valid.toBuilder().setKeyPair(valid.getKeyPair().toBuilder()
                .setPublicKey(NodeUserConfigs.generate("").getKeyPair().getPublicKey())).build();

        assertThrows(IllegalArgumentException.class, () -> node.importUserKeyPair(new byte[] { 1, 2, 3 }));
        assertThrows(IllegalArgumentException.class, () -> node.importUserKeyPair(mismatched.toByteArray()));
        assertThrows(IllegalArgumentException.class,
                () -> node.importUserKeyPair(configuration((byte) 1, 32).toByteArray()));
        assertEquals(initial, node.userConfigurations());
    }

    private static NodeUserConfigurationProto configuration(byte fill, int keyLength) {
        byte[] key = new byte[keyLength];
        Arrays.fill(key, fill);
        return NodeUserConfigurationProto.newBuilder()
                .setKeyPair(KeyPairProto.newBuilder()
                        .setType(KeyType.Ed25519)
                        .setPrivateKey(ByteString.copyFrom(key))
                        .setPublicKey(ByteString.copyFrom(key)))
                .build();
    }

    /**
     * Removes a user with contacts. Verifies its sync unit is removed from the
     * node and the storage, and the storage stays consistent.
     */
    @Test
    void removingUserRemovesSyncUnit() {
        var alice = node.createUser("Alice");
        node.modify(
                () -> node.userSyncUnit(alice).contacts.create(ContactProto.newBuilder().setFirstName("Bob").build()));
        var id = UserSyncUnit.syncUnitId(alice);
        assertTrue(node.nodeState.syncUnitTree.contains(id));

        node.removeUser(alice);
        restartNode();

        assertFalse(node.nodeState.syncUnitTree.contains(id));
        assertFalse(node.nodeState.syncUnits.containsKey(id));
        assertStorageConsistent();
    }
}
