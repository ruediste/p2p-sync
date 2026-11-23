package com.github.ruediste.p2psync.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;

import com.github.ruediste.p2psync.identity.NodeId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PartialOperationPersistenceTest {
    @TempDir
    Path tempDir;

    /**
     * Verifies unfinished USER, home-folder, and SyncUnit operation transfers are
     * restored from their per-unit B-tree roots after reopening the node.
     */
    @Test
    void partialTransfersPersistInPerUnitTrees() {
        Path dataFile = tempDir.resolve("node.db");
        var node = new Node(new Node.Network(), dataFile);
        var user = node.createNewUser("alice").data;
        var userId = user.userId();
        var source = node.nodeId();
        var userPartial = partialOperation(source, 11, new byte[] { 1, 2, 3, 4 }, 2);
        var homePartial = partialOperation(source, 12, new byte[] { 5, 6, 7, 8 }, 3);
        user.retrievalTree(user.syncUnitId()).put(source.hex(), userPartial);
        user.retrievalTree(user.fileUnitId()).put(source.hex(), homePartial);

        var unitId = node.createSyncUnit(userId, SyncUnitAuthorization.Type.SHARED_FOLDER);
        var unit = node.syncUnits.get(unitId);
        var contentId = new Node.OperationId(13, source);
        var contentPartial = new Node.PartialSyncUnitOperation(unitId, contentId, 4);
        contentPartial.payload[0] = 9;
        contentPartial.payload[1] = 10;
        contentPartial.receivedLength = 2;
        unit.partialOperations.put(contentId, contentPartial);
        node.close();

        var reopened = new Node(new Node.Network(), dataFile);
        try {
            var restored = reopened.users.get(userId);
            assertPartial(restored.retrievalTree(restored.syncUnitId()).get(source.hex()), 11,
                    new byte[] { 1, 2, 0, 0 }, 2);
            assertPartial(restored.retrievalTree(restored.fileUnitId()).get(source.hex()), 12,
                    new byte[] { 5, 6, 7, 0 }, 3);

            var restoredContent = reopened.syncUnits.get(unitId).partialOperations.get(contentId);
            assertEquals(2, restoredContent.receivedLength);
            assertArrayEquals(new byte[] { 9, 10, 0, 0 }, restoredContent.payload);
        } finally {
            reopened.close();
        }
    }

    private static Node.PartialOperation partialOperation(NodeId source, long clock,
            byte[] payload, int receivedLength) {
        var partial = new Node.PartialOperation(new Node.OperationId(clock, source), payload.length,
                new byte[] { 42 });
        System.arraycopy(payload, 0, partial.payload, 0, receivedLength);
        partial.receivedLength = receivedLength;
        return partial;
    }

    private static void assertPartial(Node.PartialOperation partial, long clock, byte[] payload,
            int receivedLength) {
        assertEquals(clock, partial.id.clock);
        assertEquals(receivedLength, partial.receivedLength);
        assertArrayEquals(payload, partial.payload);
    }
}
