package com.github.ruediste.p2psync.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.syncunit.OperationId;
import com.github.ruediste.p2psync.syncunit.PartialOperationStore;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;

class PartialOperationPersistenceTest {
    @TempDir
    Path tempDir;

    /**
     * Verifies unfinished USER, home-folder, and SyncUnit operation transfers are
     * restored from their per-unit B-tree roots after reopening the node: the
     * stored progress, the signature, and the received bytes are read back.
     */
    @Test
    void partialTransfersPersistInPerUnitTrees() {
        Path dataFile = tempDir.resolve("node.db");
        var node = new Node(new Node.Network(), dataFile);
        var user = node.createNewUser("alice").data;
        var userId = user.userId();
        var source = node.nodeId();
        var sourceSlot = PartialOperationStore.sourceSlot(source);

        var userStore = user.retrievalTree(user.syncUnitId());
        userStore.begin(sourceSlot, new OperationId(11, source), 4, new byte[] { 42 });
        userStore.append(sourceSlot, new byte[] { 1, 2 }, 0, 2);
        var homeStore = user.retrievalTree(user.fileUnitId());
        homeStore.begin(sourceSlot, new OperationId(12, source), 4, new byte[] { 43 });
        homeStore.append(sourceSlot, new byte[] { 5, 6, 7 }, 0, 3);

        var unitId = node.syncUnits().create(userId, SyncUnitAuthorization.Type.SHARED_FOLDER);
        var contentId = new OperationId(13, source);
        var unitStore = node.syncUnits().get(unitId).partials();
        unitStore.begin(contentId, contentId, 4, new byte[0]);
        unitStore.append(contentId, new byte[] { 9, 10 }, 0, 2);
        node.close();

        var reopened = new Node(new Node.Network(), dataFile);
        try {
            var restored = reopened.users.get(userId);
            assertPartial(restored.retrievalTree(restored.syncUnitId()), sourceSlot, source, 11, 4,
                    new byte[] { 42 }, new byte[] { 1, 2 });
            assertPartial(restored.retrievalTree(restored.fileUnitId()), sourceSlot, source, 12, 4,
                    new byte[] { 43 }, new byte[] { 5, 6, 7 });
            assertPartial(reopened.syncUnits().get(unitId).partials(), contentId, source, 13, 4,
                    new byte[0], new byte[] { 9, 10 });
        } finally {
            reopened.close();
        }
    }

    private static void assertPartial(PartialOperationStore store, OperationId slot, NodeId source, long clock,
            int totalLength, byte[] signature, byte[] received) {
        var partial = store.get(slot);
        assertEquals(new OperationId(clock, source), partial.id());
        assertEquals(totalLength, partial.totalLength());
        assertEquals(received.length, partial.receivedLength());
        assertArrayEquals(signature, partial.signature());
        assertArrayEquals(received, store.read(slot, 0, received.length));
    }
}
