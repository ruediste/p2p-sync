package com.github.ruediste.p2psync.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.syncunit.OperationId;
import com.github.ruediste.p2psync.syncunit.PartialOperationStore;
import com.github.ruediste.p2psync.syncunit.SyncUnit;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitContentOperation;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;
import com.github.ruediste.p2psync.syncunit.SyncUnitOperation;
import com.github.ruediste.p2psync.syncunit.SyncUnitOperationTransfer;
import com.github.ruediste.p2psync.syncunit.todolist.TodoListUnit;

class SyncUnitTransferTest {
    /**
     * Verifies a newly constructed unit exposes an empty log and that opening a
     * scratch log permits replay of its empty content state.
     */
    @Test
    void newUnitStartsWithAnEmptyLogAndReplaysAfterOpeningScratch() {
        try (var node = new Node(new Node.Network())) {
            var handle = node.createNewUser("alice");
            var id = SyncUnitId.create();
            var unit = new TodoListUnit(node.syncUnits().host(), id, handle.data.userId());
            var emptySource = new TodoListUnit(node.syncUnits().host(), id, handle.data.userId());

            assertFalse(unit.operations().iterator().hasNext());
            assertNull(unit.lastOperationId());

            unit.openScratch(null);
            unit.absorb(emptySource);
            assertTrue(unit.listItems(handle.data.userId()).isEmpty());
        }
    }

    /**
     * Verifies a large content operation is served in budgeted segments and
     * resumes from the stored per-operation offset until it is complete.
     */
    @Test
    void resumesLargeContentOperationAcrossSegments() {
        try (var node = new Node(new Node.Network())) {
            var handle = node.createNewUser("alice");
            var folder = node.syncUnits().create(handle.data.userId(),
                    SyncUnitAuthorization.Type.SHARED_FOLDER);
            byte[] content = new byte[2000];
            for (int index = 0; index < content.length; index++)
                content[index] = (byte) (index * 31);
            node.syncUnits().sharedFolder(folder).putFile(handle.data.userId(), "large.bin", content);

            var source = node.syncUnits().get(folder);
            var receiver = receiverWithAuthorizationOnly(node, source);

            int rounds = 0;
            int lastReceived = 0;
            while (contentOperations(receiver).size() < contentOperations(source).size()) {
                var fromClock = new TreeMap<String, Long>();
                for (var operation : receiver.operations()) {
                    fromClock.merge(operation.clockPrefix() + operation.id().nodeKey, operation.id().clock, Math::max);
                }
                var offsets = new TreeMap<String, Integer>();
                receiver.partials().partials().forEach(partial -> offsets.put(
                        partial.id().nodeKey + ":" + partial.id().clock,
                        partial.receivedLength()));
                var transfer = source.serveOperation(fromClock, offsets, 64);
                assertTrue(transfer != null);
                receiver.receiveOperation(transfer);
                var receivedContent = contentOperations(receiver);
                int received = receivedContent.isEmpty()
                        ? receiver.partials().partials().stream()
                                .mapToInt(PartialOperationStore.Partial::receivedLength).max().orElse(0)
                        : source.operationPayload(new OperationId(
                                receivedContent.get(0).lamportClock(), receivedContent.get(0).nodeId())).length;
                assertTrue(received >= lastReceived);
                lastReceived = received;
                rounds++;
                assertTrue(rounds < 100, "transfer did not make progress");
            }

            assertTrue(rounds > 1);
            assertTrue(receiver.partials().isEmpty());
            assertEquals(1, contentOperations(receiver).size());
            assertArrayEquals(content, contentOperations(receiver).get(0).payload());
            assertArrayEquals(content, contentOperations(source).get(0).payload());
        }
    }

    /**
     * Verifies a receiving unit rejects segments that contradict its stored
     * progress (a gap, a different announced length, a missing start, altered
     * bytes it already has) and keeps that progress unchanged, stores only the
     * new bytes of re-sent and overlapping segments, and that a rejected final
     * segment leaves the stored bytes usable for the correct one.
     */
    @Test
    void rejectsContradictingSegmentsAndKeepsStoredProgress() {
        try (var node = new Node(new Node.Network())) {
            var handle = node.createNewUser("alice");
            var folder = node.syncUnits().create(handle.data.userId(),
                    SyncUnitAuthorization.Type.SHARED_FOLDER);
            byte[] content = new byte[500];
            for (int index = 0; index < content.length; index++)
                content[index] = (byte) (index * 31);
            node.syncUnits().sharedFolder(folder).putFile(handle.data.userId(), "large.bin", content);

            var source = node.syncUnits().get(folder);
            var receiver = receiverWithAuthorizationOnly(node, source);
            var clocks = new TreeMap<String, Long>();
            for (var operation : receiver.operations())
                if (operation instanceof SyncUnitOperation.AuthorizationOperation)
                    clocks.merge(operation.clockPrefix() + operation.id().nodeKey, operation.id().clock, Math::max);

            var first = source.serveOperation(clocks, Map.of(), 64);
            var id = first.id;
            byte[] payload = source.operationPayload(id);
            int total = payload.length;
            assertEquals(total, first.totalLength);
            receiver.receiveOperation(first);
            assertProgress(receiver, id, payload, 64);

            var altered = payload.clone();
            altered[10] ^= 1;
            var unknownId = new OperationId(id.clock + 1, id.nodeId);
            for (var contradiction : List.of(
                    segment(folder, id, total, 128, payload, 128, 192, false),
                    segment(folder, id, total + 1, 64, payload, 64, 128, false),
                    segment(folder, id, total, 0, altered, 0, 64, false),
                    segment(folder, unknownId, total, 64, payload, 64, 128, false)))
                assertThrows(IllegalArgumentException.class, () -> receiver.receiveOperation(contradiction));
            assertProgress(receiver, id, payload, 64);
            assertNull(receiver.partials().get(unknownId));

            receiver.receiveOperation(segment(folder, id, total, 32, payload, 32, 96, false));
            assertProgress(receiver, id, payload, 96);
            receiver.receiveOperation(first);
            assertProgress(receiver, id, payload, 96);

            var tampered = payload.clone();
            tampered[total - 1] ^= 1;
            assertThrows(RuntimeException.class,
                    () -> receiver.receiveOperation(segment(folder, id, total, 90, tampered, 90, total, true)));
            assertProgress(receiver, id, payload, 96);
            assertNull(receiver.operation(id));

            receiver.receiveOperation(segment(folder, id, total, 90, payload, 90, total, true));
            assertTrue(receiver.partials().isEmpty());
            assertEquals(1, contentOperations(receiver).size());
            assertArrayEquals(content, contentOperations(receiver).get(0).payload());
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
            var folder = node.syncUnits().create(handle.data.userId(),
                    SyncUnitAuthorization.Type.SHARED_FOLDER);
            var shared = node.syncUnits().sharedFolder(folder);
            shared.putFile(handle.data.userId(), "a.txt", "one".getBytes());
            shared.putFile(handle.data.userId(), "b.txt", "two".getBytes());
            var source = node.syncUnits().get(folder);
            assertTrue(source.operationRootOffset() != 0);
            var first = contentOperations(source).get(0);
            var clocks = Map.of("c:" + first.nodeId().hex(),
                    first.lamportClock());
            var transfer = source.serveOperation(clocks, Map.of(), Integer.MAX_VALUE);
            assertTrue(transfer != null);
            assertTrue(transfer.complete);
            assertTrue(!transfer.id.equals(new OperationId(first.lamportClock(), first.nodeId())));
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
            var folder = node.syncUnits().create(owner.data.userId(), SyncUnitAuthorization.Type.SHARED_FOLDER);
            node.syncUnits().sharedFolder(folder).putFile(owner.data.userId(), "a.txt", "data".getBytes());
            node.syncUnits().get(folder).invite(owner.data.userId(), invitee.data.userId(),
                    SyncUnitAuthorization.Role.EDITOR);

            var source = node.syncUnits().get(folder);
            var firstContent = contentOperations(source).get(0);
            var first = source.serveOperation(Map.of(), Map.of(), Integer.MAX_VALUE);
            assertEquals(new OperationId(firstContent.lamportClock(), firstContent.nodeId()), first.id);

            var contentClock = Map.of("c:" + first.id.nodeKey, first.id.clock);
            var next = source.serveOperation(contentClock, Map.of(), Integer.MAX_VALUE);
            assertTrue(next != null);
            assertTrue(source.operation(next.id) instanceof SyncUnitOperation.AuthorizationOperation);
        }
    }

    /** A scratch copy of the unit that only knows its authorization operations. */
    private static SyncUnit receiverWithAuthorizationOnly(Node node, SyncUnit source) {
        return source.copyTo(node.syncUnits().host(), false, false);
    }

    private static SyncUnitOperationTransfer segment(SyncUnitId unitId, OperationId id, int totalLength, int offset,
            byte[] payload, int from, int to, boolean complete) {
        return new SyncUnitOperationTransfer(unitId, id, totalLength, offset, Arrays.copyOfRange(payload, from, to),
                complete);
    }

    private static void assertProgress(SyncUnit unit, OperationId id, byte[] payload, int received) {
        var partial = unit.partials().get(id);
        assertEquals(received, partial.receivedLength());
        assertEquals(payload.length, partial.totalLength());
        assertArrayEquals(Arrays.copyOf(payload, received), unit.partials().read(id, 0, received));
    }

    private static List<SyncUnitContentOperation> contentOperations(SyncUnit unit) {
        var result = new ArrayList<SyncUnitContentOperation>();
        for (var operation : unit.operations())
            if (operation instanceof SyncUnitOperation.ContentOperation contentOperation)
                result.add(contentOperation.payload());
        return result;
    }
}
