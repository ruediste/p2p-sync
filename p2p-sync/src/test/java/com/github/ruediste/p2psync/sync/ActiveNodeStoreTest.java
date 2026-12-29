package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.AuthorId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.TestNodes;
import com.github.ruediste.p2psync.proto.Sync.AcknowledgeOperationProto;
import com.github.ruediste.p2psync.proto.Sync.AuthorClockProto;
import com.github.ruediste.p2psync.proto.Sync.CommonOperationProto;
import com.github.ruediste.p2psync.proto.Sync.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.NodeAddOperationProto;
import com.github.ruediste.p2psync.proto.Sync.UnitNodeStatusProto;
import com.github.ruediste.p2psync.proto.Sync.UnitOperationProto;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.google.protobuf.ByteString;

/**
 * Tests the active nodes of a sync unit and their acknowledgments, without
 * network. That the state does not depend on the order of arrival is tested by
 * {@code MergeTest}, and when acknowledgments are authored by
 * {@link SyncAppCtrlTest}.
 */
public class ActiveNodeStoreTest {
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
        AuthorId authorA = unit(a).authorId;
        assertEquals(List.of(authorA), unit(a).activeNodes.activeNodes());
        Node notAdded = new Node();
        nodes.add(notAdded);
        notAdded.start(tempDir.resolve("notAdded.db").toString());
        notAdded.importUserKeyPair(aliceKeyPair);
        assertThrows(IllegalStateException.class,
                () -> notAdded.modify(() -> notAdded.findAnyUserSyncUnit(alice).completeJoining()));

        Node b = start("b");
        AuthorId authorB = unit(b).authorId;
        assertTrue(unit(a).activeNodes.isActive(authorB));
        assertEquals(TestSyncUnits.describeNodes(unit(a)), TestSyncUnits.describeNodes(unit(b)));

        a.close();
        Node a2 = new Node();
        nodes.add(a2);
        a2.start(tempDir.resolve("a.db").toString());
        assertEquals(TestSyncUnits.describeNodes(unit(b)), TestSyncUnits.describeNodes(unit(a2)));
        var added = unit(a2).activeNodes.nodes.get(authorB);
        assertEquals(UnitNodeStatusProto.UNIT_NODE_ACTIVE, added.getStatus());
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
        long changed = unit(a).receivedClock(unit(a).authorId);
        b.modify(() -> TestSyncUnits.transfer(unit(a), unit(b), Integer.MAX_VALUE));
        assertFalse(acknowledge(b, 12)); // not merged
        sync(b, a);
        assertTrue(acknowledge(b, 13));
        // includes the acknowledgment of c, which was received before
        assertEquals(Map.of(unit(a).authorId, changed, unit(c).authorId, unit(b).receivedClock(unit(c).authorId)),
                AuthorClocksHelper.fromProto(lastAcknowledgment(b).getClocksList()));
        createContact(a, "Carol");
        long last = unit(a).receivedClock(unit(a).authorId);
        sync(b, a);
        assertTrue(acknowledge(b, 13));
        assertEquals(Map.of(unit(a).authorId, last),
                AuthorClocksHelper.fromProto(lastAcknowledgment(b).getClocksList()));
        exchangeAll();
        assertFalse(acknowledge(a, 14)); // only received an acknowledgment
        assertTrue(acknowledge(c, 15));
        exchangeAll();
        for (Node node : nodes) {
            assertFalse(acknowledge(node, 16));
            var active = unit(node).activeNodes;
            assertEquals(last, active.acknowledged(unit(b).authorId, unit(a).authorId));
            assertEquals(last, active.acknowledged(unit(c).authorId, unit(a).authorId));
            assertEquals(13, active.nodes.get(unit(b).authorId).getAcknowledgedAtMillis());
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
            var store = unit(a).activeNodes;
            AuthorId self = unit(a).authorId;
            AuthorId unknown = AuthorId.generate();
            String name = "x".repeat(ActiveNodeStore.MAX_NAME_BYTES + 1);

            var valid = ActiveNodeStore.nodeAddOperation(AuthorId.generate(), "name");
            assertFalse(store.apply(new TimestampP2P(10, unknown), valid)); // the author is not active
            var tooLong = CommonOperationProto.newBuilder().setNodeAdd(NodeAddOperationProto.newBuilder()
                    .setAuthorId(ByteString.copyFrom(unknown.bytes())).setNodeName(name)).build();
            assertFalse(store.apply(new TimestampP2P(10, unknown), tooLong));
            for (var operation : List.of(tooLong,
                    CommonOperationProto.newBuilder().setNodeAdd(NodeAddOperationProto.getDefaultInstance()).build(),
                    CommonOperationProto.getDefaultInstance(),
                    acknowledge(ByteString.copyFromUtf8("garbage"), 1),
                    acknowledge(ByteString.copyFrom(unknown.bytes()), 1), // not a node of the unit
                    acknowledge(ByteString.copyFrom(self.bytes()), 10), // not received yet
                    acknowledge(ByteString.copyFrom(self.bytes()), -1)))
                assertTrue(store.apply(new TimestampP2P(10, self), operation));
            assertFalse(store.acknowledgments.iterator().hasNext());
            var remaining = new ArrayList<AuthorId>();
            store.nodes.forEach((author, node) -> remaining.add(author));
            assertEquals(List.of(self), remaining);
            assertThrows(IllegalArgumentException.class, () -> ActiveNodeStore.nodeAddOperation(unknown, name));
        });
    }

    private static CommonOperationProto acknowledge(ByteString author, long clock) {
        return CommonOperationProto.newBuilder().setAcknowledge(AcknowledgeOperationProto.newBuilder()
                .addClocks(AuthorClockProto.newBuilder().setAuthorId(author).setClock(clock))).build();
    }
}
