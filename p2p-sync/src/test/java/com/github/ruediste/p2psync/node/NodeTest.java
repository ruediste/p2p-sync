package com.github.ruediste.p2psync.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.proto.Libp2P.KeyPairProto;
import com.github.ruediste.p2psync.proto.Libp2P.KeyType;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationProto;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationsProto;
import com.github.ruediste.p2psync.storage.StorageCheck;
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

    /** Checks the committed state, then restarts the node as the check closes its storage. */
    private void assertStorageConsistent() {
        var report = StorageCheck.check(node.storage, dbPath);
        startNode();
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    /**
     * Starting on a fresh database creates an initial user configuration. Verifies
     * it is available right after the first start, and that a restart loads the
     * stored configuration instead of initializing the storage again, by checking
     * that the configuration block is unchanged.
     */
    @Test
    void initialConfigurationIsCreatedOnceAndReloaded() {
        var initial = node.nodeState.nodeUserConfigurations;
        long initialOffset = node.nodeState.nodeUserConfigurationsRef.blockOffset;
        assertNotNull(initial);
        assertEquals(1, initial.getConfigsCount());
        assertNotEquals(0, initialOffset);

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
     * Saves a node containing a user sync unit twice, so the second save replaces the
     * blocks of the first one. Then restarts twice, saving in between without
     * touching the sync unit. Verifies after each restart that the sync unit
     * is still registered, and that its persisted root block can be loaded.
     */
    @Test
    void syncUnitSurvivesRestartAndSubsequentSave() {
        var id = new FullGuid(NodeId.fromBytes(new byte[NodeId.LENGTH]), 1);
        node.nodeState.syncUnits.put(id, new UserSyncUnit(node.storage));
        node.save();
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
        new UserSyncUnit(node.storage).loadFrom(entry.rootBlockOffset());
        assertStorageConsistent();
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
}
