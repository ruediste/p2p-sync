package com.github.ruediste.p2psync.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

class SyncUnitTransferTest {
    /**
     * Verifies a large content operation is served in budgeted segments and
     * resumes from the stored per-operation offset until it is complete.
     */
    @Test
    void resumesLargeContentOperationAcrossSegments() {
        try (var node = new Node(new Node.Network())) {
            var handle = node.createNewUser("alice");
            var folder = node.createSyncUnit(handle.data.userId(),
                    SyncUnitAuthorization.Type.SHARED_FOLDER);
            byte[] content = new byte[2000];
            for (int index = 0; index < content.length; index++)
                content[index] = (byte) (index * 31);
            node.putSharedFile(folder, handle.data.userId(), "large.bin", content);

            var source = node.syncUnits.get(folder);
            var receiver = new Node.SyncUnitData(folder, source.type, source.creator,
                    new OperationTree(node.dataStorage));
            receiver.partialOperations = new PartialSyncUnitOperationTree(new OperationTree(node.dataStorage));
            for (var operation : source.operations())
                if (operation.authorization != null)
                    receiver.putOperation(operation);
            receiver.replayOperations();

            int rounds = 0;
            int lastReceived = 0;
            while (contentOperations(receiver).size() < contentOperations(source).size()) {
                var fromClock = new TreeMap<String, Long>();
                for (var operation : receiver.operations()) {
                    String prefix = operation.authorization == null ? "c:" : "a:";
                    fromClock.merge(prefix + operation.id.nodeKey, operation.id.clock, Math::max);
                }
                var offsets = new TreeMap<String, Integer>();
                receiver.partialOperations.values().forEach(partial -> offsets.put(
                        partial.id.nodeKey + ":" + partial.id.clock,
                        partial.receivedLength));
                var transfer = source.serveOperation(fromClock, offsets, 64);
                assertTrue(transfer != null);
                receiver.receiveOperation(transfer);
                var receivedContent = contentOperations(receiver);
                int received = receivedContent.isEmpty()
                        ? receiver.partialOperations.values().stream()
                                .mapToInt(partial -> partial.receivedLength).max().orElse(0)
                        : source.operationPayload(new Node.OperationId(
                                receivedContent.get(0).lamportClock(), receivedContent.get(0).nodeId())).length;
                assertTrue(received >= lastReceived);
                lastReceived = received;
                rounds++;
                assertTrue(rounds < 100, "transfer did not make progress");
            }

            assertTrue(rounds > 1);
            assertTrue(receiver.partialOperations.isEmpty());
            assertEquals(1, contentOperations(receiver).size());
            assertArrayEquals(content, contentOperations(receiver).get(0).payload());
            assertArrayEquals(content, contentOperations(source).get(0).payload());
        }
    }

    /**
     * Verifies offsets are ignored for operations already covered by the
     * per-source clock.
     */
    @Test
    void skipsOperationsAlreadyCoveredByClock() {
        try (var node = new Node(new Node.Network())) {
            var handle = node.createNewUser("alice");
            var folder = node.createSyncUnit(handle.data.userId(),
                    SyncUnitAuthorization.Type.SHARED_FOLDER);
            node.putSharedFile(folder, handle.data.userId(), "a.txt", "one".getBytes());
            node.putSharedFile(folder, handle.data.userId(), "b.txt", "two".getBytes());
            var source = node.syncUnits.get(folder);
            assertTrue(source.operationRootOffset() != 0);
            var first = contentOperations(source).get(0);
            var clocks = Map.of("c:" + first.nodeId().hex(),
                    first.lamportClock());
            var transfer = source.serveOperation(clocks, Map.of(), Integer.MAX_VALUE);
            assertTrue(transfer != null);
            assertTrue(transfer.complete);
            assertTrue(!transfer.id.equals(new Node.OperationId(first.lamportClock(), first.nodeId())));
        }
    }

    /**
     * Verifies authorization and content operations share clock ordering rather
     * than serving authorization operations ahead of earlier content.
     */
    @Test
    void servesAuthorizationAndContentInOneOrderedStream() {
        try (var node = new Node(new Node.Network())) {
            var owner = node.createNewUser("alice");
            var invitee = node.createNewUser("bob");
            var folder = node.createSyncUnit(owner.data.userId(), SyncUnitAuthorization.Type.SHARED_FOLDER);
            node.putSharedFile(folder, owner.data.userId(), "a.txt", "data".getBytes());
            node.inviteToSyncUnit(folder, owner.data.userId(), invitee.data.userId(),
                    SyncUnitAuthorization.Role.EDITOR);

            var source = node.syncUnits.get(folder);
            var firstContent = contentOperations(source).get(0);
            var first = source.serveOperation(Map.of(), Map.of(), Integer.MAX_VALUE);
            assertEquals(new Node.OperationId(firstContent.lamportClock(), firstContent.nodeId()), first.id);

            var contentClock = Map.of("c:" + first.id.nodeKey, first.id.clock);
            var next = source.serveOperation(contentClock, Map.of(), Integer.MAX_VALUE);
            assertTrue(next != null);
            assertTrue(source.operation(next.id).authorization != null);
        }
    }

    private static List<SyncUnitContentOperation> contentOperations(Node.SyncUnitData unit) {
        var result = new ArrayList<SyncUnitContentOperation>();
        for (var operation : unit.operations())
            if (operation.content != null)
                result.add(operation.content);
        return result;
    }
}
