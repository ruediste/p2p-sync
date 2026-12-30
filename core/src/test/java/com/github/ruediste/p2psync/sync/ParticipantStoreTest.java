package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.TestNodes;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Unit.AcknowledgeOperationProto;
import com.github.ruediste.p2psync.proto.Unit.AuthorClockProto;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantAddOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantRenameOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantStatusProto;
import com.github.ruediste.p2psync.proto.Unit.UnitOperationProto;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.google.protobuf.ByteString;

/**
 * Tests the active nodes of a sync unit and their acknowledgments, without
 * network. That the state does not depend on the order of arrival is tested by
 * {@code MergeTest}, and when acknowledgments are authored by
 * {@link SyncAppCtrlTest}.
 */
public class ParticipantStoreTest {
    @TempDir
    Path tempDir;

    private final List<Node> nodes = new ArrayList<>();
    private UserId alice;
    private byte[] aliceKeyPair;

    @AfterEach
    void tearDown() {
        nodes.forEach(Node::close);
    }

    private Node start(String name) {
        Node node = new Node();
        node.start(tempDir.resolve(name + ".db").toString());
        nodes.add(node);
        if (alice == null) {
            alice = node.createUser("Alice");
            aliceKeyPair = node.exportUserKeyPair(alice);
        } else
            TestNodes.importAndJoin(node, aliceKeyPair, nodes.get(0));
        return node;
    }

    private UserSyncUnit unit(Node node) {
        return node.userSyncUnit(alice);
    }

    private void createContact(Node node, String name) {
        node.modify(() -> unit(node).contacts.create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private void sync(Node target, Node source) {
        target.modify(() -> {
            TestSyncUnits.transfer(unit(source), unit(target), Integer.MAX_VALUE);
            TestSyncUnits.merge(unit(target));
        });
    }

    /** Returns whether there was something to acknowledge. */
    private boolean acknowledge(Node node, long time) {
        return node.modify(() -> {
            boolean needed = unit(node).needsAcknowledgment();
            if (needed)
                unit(node).acknowledge(time);
            return needed;
        });
    }

    private AcknowledgeOperationProto lastAcknowledgment(Node node) throws Exception {
        var data = unit(node).operations.get(TestSyncUnits.operations(unit(node)).getLast()).getData();
        return UnitOperationProto.parseFrom(data).getCommon().getAcknowledge();
    }

    /**
     * Creates a user and imports it on another node. Verifies that the first node
     * is active on its own at first, and that both are known to each other with
     * their names after joining, also after a restart. A node which has not been
     * added cannot complete joining.
     */
    @Test
    void joiningNodeIsAdded() {
        Node a = start("a");
        ParticipantId participantA = unit(a).participantId;
        assertEquals(List.of(participantA), unit(a).participantStore.active());
        Node notAdded = new Node();
        nodes.add(notAdded);
        notAdded.start(tempDir.resolve("notAdded.db").toString());
        notAdded.importUserKeyPair(aliceKeyPair);
        assertThrows(IllegalStateException.class,
                () -> notAdded.modify(() -> notAdded.findAnyUserSyncUnit(alice).completeJoining()));

        Node b = start("b");
        ParticipantId participantB = unit(b).participantId;
        assertTrue(unit(a).participantStore.isActive(participantB));
        assertEquals(TestSyncUnits.describeNodes(unit(a)), TestSyncUnits.describeNodes(unit(b)));

        a.close();
        Node a2 = new Node();
        nodes.add(a2);
        a2.start(tempDir.resolve("a.db").toString());
        assertEquals(TestSyncUnits.describeNodes(unit(b)), TestSyncUnits.describeNodes(unit(a2)));
        var added = unit(a2).participantStore.entries.get(participantB);
        assertEquals(ParticipantStatusProto.PARTICIPANT_ACTIVE, added.getStatus());
        assertEquals(b.name(), added.getName());
    }

    /**
     * Three nodes exchange operations and acknowledge them until nobody has to
     * acknowledge anything. Verifies that this ends after each node has authored
     * one acknowledgment per exchange, that only changed clocks are contained, and
     * that
     * operations which are not merged are not acknowledged yet.
     */
    @Test
    void acknowledgmentsEnd() throws Exception {
        Node a = start("a");
        assertFalse(acknowledge(a, 1)); // no other nodes
        Node b = start("b");
        Node c = start("c");
        exchangeAll();
        assertFalse(acknowledge(a, 10)); // the others have not authored anything
        assertTrue(acknowledge(b, 10));
        assertTrue(acknowledge(c, 10));
        exchangeAll();
        for (Node node : nodes)
            assertFalse(acknowledge(node, 11));

        createContact(a, "Bob");
        long changed = unit(a).receivedClock(unit(a).participantId);
        b.modify(() -> TestSyncUnits.transfer(unit(a), unit(b), Integer.MAX_VALUE));
        assertFalse(acknowledge(b, 12)); // not merged
        sync(b, a);
        assertTrue(acknowledge(b, 13));
        // includes the acknowledgment of c, which was received before
        assertEquals(Map.of(unit(a).participantId, changed, unit(c).participantId,
                unit(b).receivedClock(unit(c).participantId)),
                AuthorClocksHelper.fromProto(lastAcknowledgment(b).getClocksList()));
        createContact(a, "Carol");
        long last = unit(a).receivedClock(unit(a).participantId);
        sync(b, a);
        assertTrue(acknowledge(b, 13));
        assertEquals(Map.of(unit(a).participantId, last),
                AuthorClocksHelper.fromProto(lastAcknowledgment(b).getClocksList()));
        exchangeAll();
        assertFalse(acknowledge(a, 14)); // only received an acknowledgment
        assertTrue(acknowledge(c, 15));
        exchangeAll();
        for (Node node : nodes) {
            assertFalse(acknowledge(node, 16));
            var active = unit(node).participantStore;
            assertEquals(last, active.acknowledged(unit(b).participantId, unit(a).participantId));
            assertEquals(last, active.acknowledged(unit(c).participantId, unit(a).participantId));
            assertEquals(13, active.entries.get(unit(b).participantId).getAcknowledgedAtMillis());
            assertEquals(TestSyncUnits.describeNodes(unit(a)), TestSyncUnits.describeNodes(unit(node)));
        }
    }

    private void exchangeAll() {
        for (Node target : nodes)
            for (Node source : nodes)
                if (source != target)
                    sync(target, source);
    }

    /**
     * Merges a contact created by a node without the operation adding this node.
     * Verifies that it is ignored and does not have to be acknowledged, but does
     * not prevent merging later operations.
     */
    @Test
    void operationsOfUnknownNodesAreIgnored() {
        Node a = start("a");
        Node b = start("b");
        Node c = new Node();
        c.start(tempDir.resolve("c.db").toString());
        nodes.add(c);
        TestNodes.importAndJoin(c, aliceKeyPair, b); // not known to a
        createContact(c, "Bob");
        var timestamp = TestSyncUnits.operations(unit(c)).getLast();
        a.modify(() -> {
            TestSyncUnits.transfer(unit(c), unit(a), timestamp);
            assertTrue(TestSyncUnits.completeReceive(unit(a), timestamp));
            assertTrue(TestSyncUnits.merge(unit(a)));
        });
        assertEquals(List.of(), unit(a).contacts.list());
        assertFalse(acknowledge(a, 1));
        createContact(a, "Carol");
        assertEquals(1, unit(a).contacts.list().size());
    }

    /**
     * Applies malformed operations and those which are not allowed. Verifies that
     * they neither fail nor change the nodes or acknowledgments, and that a node
     * name which is too long is rejected when recording.
     */
    @Test
    void invalidOperationsHaveNoEffect() {
        Node a = start("a");
        a.modify(() -> {
            unit(a).markChanged();
            var store = unit(a).participantStore;
            ParticipantId self = unit(a).participantId;
            ParticipantId unknown = ParticipantId.generate();
            String name = "x".repeat(ParticipantStore.MAX_NAME_BYTES + 1);

            var valid = ParticipantStore.participantAddOperation(ParticipantId.generate(), "name", alice);
            assertFalse(store.apply(new TimestampP2P(10, unknown), alice, valid)); // the author is not active
            var tooLong = CommonOperationProto.newBuilder().setParticipantAdd(ParticipantAddOperationProto.newBuilder()
                    .setParticipantId(ByteString.copyFrom(unknown.bytes())).setNodeName(name)
                    .setUserId(alice.toProto()))
                    .build();
            assertFalse(store.apply(new TimestampP2P(10, unknown), alice, tooLong));
            for (var operation : List.of(tooLong,
                    CommonOperationProto.newBuilder()
                            .setParticipantAdd(ParticipantAddOperationProto.getDefaultInstance()).build(),
                    CommonOperationProto.getDefaultInstance(),
                    acknowledge(ByteString.copyFromUtf8("garbage"), 1),
                    acknowledge(ByteString.copyFrom(unknown.bytes()), 1), // not a node of the unit
                    acknowledge(ByteString.copyFrom(self.bytes()), 10), // not received yet
                    acknowledge(ByteString.copyFrom(self.bytes()), -1)))
                assertTrue(store.apply(new TimestampP2P(10, self), alice, operation));
            assertFalse(store.acknowledgments.iterator().hasNext());
            var remaining = new ArrayList<ParticipantId>();
            store.entries.forEach((id, participant) -> remaining.add(id));
            assertEquals(List.of(self), remaining);
            assertThrows(IllegalArgumentException.class,
                    () -> ParticipantStore.participantAddOperation(unknown, name, alice));
        });
    }

    private static CommonOperationProto acknowledge(ByteString author, long clock) {
        return CommonOperationProto.newBuilder().setAcknowledge(AcknowledgeOperationProto.newBuilder()
                .addClocks(AuthorClockProto.newBuilder().setParticipantId(author).setClock(clock))).build();
    }

    private String nodeName(Node node, ParticipantId author) {
        return unit(node).participantStore.entries.get(author).getName();
    }

    /**
     * Two nodes rename a third one concurrently. Verifies that the later name wins
     * on all nodes, that names which are blank or too long are rejected without
     * recording anything, and that they are ignored if another node has recorded
     * them.
     */
    @Test
    void nodesAreRenamed() {
        Node a = start("a");
        Node b = start("b");
        Node c = start("c");
        exchangeAll();
        ParticipantId participantC = unit(c).participantId;
        a.modify(() -> unit(a).renameParticipant(participantC, "first", alice));
        b.modify(() -> unit(b).renameParticipant(participantC, "earlier", alice));
        b.modify(() -> unit(b).renameParticipant(participantC, "last", alice));
        exchangeAll();
        for (Node node : nodes)
            assertEquals("last", nodeName(node, participantC));

        String tooLong = "\u00e4".repeat(ParticipantStore.MAX_NAME_BYTES / 2 + 1);
        int operations = TestSyncUnits.operations(unit(a)).size();
        for (String name : List.of(tooLong, " "))
            assertThrows(IllegalArgumentException.class, () -> unit(a).renameParticipant(participantC, name, alice));
        assertEquals(operations, TestSyncUnits.operations(unit(a)).size());
        a.modify(() -> unit(a).renameParticipant(participantC, tooLong.substring(1), alice));
        assertEquals(tooLong.substring(1), nodeName(a, participantC));

        for (String name : List.of(tooLong, "")) {
            a.modify(() -> {
                var operation = ParticipantRenameOperationProto.newBuilder().setNodeName(name)
                        .setParticipantId(ByteString.copyFrom(participantC.bytes()));
                OperationBasedSyncUnit<?> base = unit(a);
                base.markChanged();
                base.participantStore.apply(new TimestampP2P(1_000_000, base.participantId), alice,
                        CommonOperationProto.newBuilder().setParticipantRename(operation).build());
            });
            assertEquals(tooLong.substring(1), nodeName(a, participantC));
        }
    }

    /**
     * Lists the nodes shown to the user after a change. Verifies that the local one
     * comes first, and that the others are behind until they have acknowledged the
     * change.
     */
    @Test
    void nodesAreListed() {
        Node a = start("a");
        Node b = start("b");
        exchangeAll();
        acknowledge(b, 5);
        exchangeAll();
        b.modify(() -> unit(b).renameParticipant(unit(b).participantId, "0", alice));
        exchangeAll();
        createContact(a, "Bob");
        assertEquals(List.of(new Participant(unit(a).participantId, a.name(), Set.of(alice), true, false, 0, false),
                new Participant(unit(b).participantId, "0", Set.of(alice), false, false, 5, true)),
                unit(a).participants());
        exchangeAll();
        acknowledge(b, 20);
        exchangeAll();
        assertEquals(new Participant(unit(b).participantId, "0", Set.of(alice), false, false, 20, false),
                unit(a).participants().get(1));
        a.modify(() -> unit(a).removeParticipant(unit(b).participantId, alice));
        assertTrue(unit(a).participants().get(1).removing());
    }
}
