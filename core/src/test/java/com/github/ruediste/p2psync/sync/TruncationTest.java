package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.node.NetworkConfig;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.NodeState;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.SyncResult.Status;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * Tests removing operations from the log, with nodes connected over loopback
 * TCP. That the state is not affected is also tested by {@code MergeTest},
 * using random changes.
 */
public class TruncationTest {
    private static final int FILE_SIZE = 3_000_000;

    @TempDir
    Path tempDir;

    private final Map<String, Node> nodes = new HashMap<>();
    private UserId alice;
    private byte[] aliceKeyPair;

    @AfterEach
    void tearDown() {
        nodes.values().forEach(Node::close);
        for (String name : nodes.keySet())
            allocatedBytes(name);
    }

    /** Checks the database of a closed node and returns the space in use. */
    private long allocatedBytes(String name) {
        var storage = new DataStorage();
        new NodeState(storage); // registers the root handles required by the check
        var report = StorageCheck.check(storage, file(name));
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        return report.stats.values().stream().mapToLong(area -> area.blockSize * area.allocatedBlocks()).sum();
    }

    private String file(String name) {
        return tempDir.resolve(name + ".db").toString();
    }

    /** Starts a node which hosts alice, but has not joined yet. */
    private Node startJoining(String name) {
        Node node = new Node();
        nodes.put(name, node);
        node.start(file(name));
        node.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        if (alice == null) {
            alice = node.createUser("Alice");
            aliceKeyPair = node.exportUserKeyPair(alice);
        } else
            node.importUserKeyPair(aliceKeyPair);
        return node;
    }

    /** Starts a node which joins using the source. */
    private Node start(String name, Node source) {
        Node node = startJoining(name);
        sync(node, source);
        assertTrue(node.hasUserSyncUnit(alice));
        return node;
    }

    private static Connection connect(Node node, Node peer) {
        node.network().peerFound(peer.network().self());
        return node.network().connect(peer.network().self().getPeerId());
    }

    /** Retrieves and merges everything, and joins if necessary. */
    private static void sync(Node target, Node source) {
        assertTrue(target.network().sync.retrieveAll(connect(target, source), () -> false));
    }

    /**
     * Exchanges operations and acknowledgments between all nodes until each knows
     * what the others have, and removes operations.
     */
    private static void maintain(Node... nodes) {
        for (int i = 0; i < 3; i++) {
            for (Node target : nodes) {
                for (Node source : nodes) {
                    if (source != target)
                        sync(target, source);
                }
                target.network().sync.acknowledgeAll();
            }
        }
        for (Node node : nodes)
            node.network().sync.truncateAll();
    }

    private UserSyncUnit unit(Node node) {
        return node.findAnyUserSyncUnit(alice);
    }

    private List<TimestampP2P> operations(Node node) {
        return node.read(() -> TestSyncUnits.operations(unit(node)));
    }

    private void createContact(Node node, String name) {
        node.modify(() -> unit(node).contacts.create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private List<String> contacts(Node node) {
        return node.read(() -> unit(node).contacts.list().stream().map(c -> c.data().getFirstName()).sorted()
                .toList());
    }

    /** The responses of a node, as if the requesting node had proven the user. */
    private List<SyncResponseProto> respond(Node node, Node requester) {
        var result = new ArrayList<SyncResponseProto>();
        new SyncResponseService(node).respond(
                SyncService.request(UserSyncUnit.syncUnitId(alice),
                        requester.read(() -> unit(requester).receivedClocks()), Map.of()),
                users -> users, result::add);
        return result;
    }

    /** The size of the largest part of all operations. */
    private long largestPart(Node node) {
        return node.read(() -> {
            var log = unit(node).operations.log;
            return TestSyncUnits.operations(unit(node)).stream()
                    .flatMapToLong(key -> log.parts(key).stream().mapToLong(part -> log.length(key, part))).max()
                    .orElse(0);
        });
    }

    /**
     * A message with a large file is sent to oneself, and deleted from the inbox
     * and
     * the sent messages, with two nodes.
     * Verifies that the file occupies space on both nodes while its operation
     * exists, and that the space is freed once both have acknowledged the
     * operations and removed them. Contacts created before are kept.
     */
    @Test
    void contentOfDeletedMessageIsFreed() throws Exception {
        Node a = startJoining("a");
        Node b = start("b", a);
        createContact(a, "contact");
        byte[] content = new byte[FILE_SIZE];
        new Random(1).nextBytes(content);
        Path file = Files.write(tempDir.resolve("file"), content);
        var message = TestMessages.send(a, alice, alice, "text", List.of(file));
        a.modify(() -> {
            unit(a).messages.deleteInboxMessage(message.key());
            unit(a).messages.deleteOutgoingMessage(message.key().messageId());
        });
        sync(b, a);
        a.network().sync.truncateAll(); // b has not acknowledged anything
        for (Node node : List.of(a, b))
            assertEquals(FILE_SIZE, largestPart(node));

        maintain(a, b);
        for (Node node : List.of(a, b)) {
            assertTrue(operations(node).size() < 5, operations(node).size() + " operations");
            assertEquals(List.of("contact"), contacts(node));
            assertTrue(largestPart(node) < 1000);
            // blocks are released in the following transactions
            for (int i = 0; i < 5; i++)
                createContact(node, "" + i);
            node.close();
        }
        for (String name : List.of("a", "b")) {
            long bytes = allocatedBytes(name);
            assertTrue(bytes < FILE_SIZE / 2, bytes + " bytes");
        }
    }

    /**
     * One of three nodes is offline while the others create contacts and
     * acknowledge them. Verifies that they keep these operations, that the node
     * receives all of them when it returns, and that they are removed afterwards.
     */
    @Test
    void offlineNodeBlocksTruncation() {
        Node a = startJoining("a");
        Node b = start("b", a);
        Node c = start("c", a);
        maintain(a, b, c);
        for (int i = 0; i < 10; i++) {
            createContact(a, "a" + i);
            createContact(b, "b" + i);
        }
        maintain(a, b);
        for (Node node : List.of(a, b)) {
            assertTrue(operations(node).size() >= 20, operations(node).size() + " operations");
            assertFalse(respond(node, c).getFirst().hasRejected());
        }

        sync(c, a);
        assertEquals(20, contacts(c).size());
        assertEquals(contacts(a), contacts(c));
        maintain(a, b, c);
        for (Node node : List.of(a, b, c)) {
            assertTrue(operations(node).size() < 10, operations(node).size() + " operations");
            assertEquals(20, contacts(node).size());
        }
    }

    /**
     * A node which is offline misses an operation. Another node joins, whose
     * snapshot contains this operation. Verifies that the new node rejects the
     * request instead of leaving a gap, and that the operation is received from the
     * node which still has it.
     */
    @Test
    void joinedNodeRejectsRequestForOperationsOfSnapshot() {
        Node a = startJoining("a");
        Node b = start("b", a);
        maintain(a, b);
        createContact(a, "missed");
        // authored by b without knowing the contact, so the operation becomes stable
        for (int i = 0; i < 3; i++)
            createContact(b, "b" + i);
        sync(a, b);
        Node c = start("c", a);
        assertEquals(List.of(SyncResponseProto.newBuilder().setRejected(SyncRejectionProto.SYNC_TRUNCATED).build()),
                respond(c, b));
        assertEquals(new SyncResult(Status.TRUNCATED, 0),
                b.network().sync.retrieve(connect(b, c), UserSyncUnit.syncUnitId(alice)));
        assertEquals(List.of("b0", "b1", "b2"), contacts(b));

        sync(b, a);
        sync(b, c);
        assertEquals(List.of("b0", "b1", "b2", "missed"), contacts(b));
        assertEquals(contacts(b), contacts(c));
    }

    /**
     * There is only a single node. Verifies that all operations are removed, even
     * though there are too few for a regular snapshot, that the state is kept, and
     * that a request for the operations is rejected.
     */
    @Test
    void singleNodeRemovesAllOperations() {
        Node a = startJoining("a");
        Node b = startJoining("b"); // has nothing yet
        for (int i = 0; i < 10; i++)
            createContact(a, "" + i);
        a.network().sync.truncateAll();
        assertEquals(List.of(), operations(a));
        assertEquals(10, contacts(a).size());
        assertEquals(SyncRejectionProto.SYNC_TRUNCATED, respond(a, b).getFirst().getRejected());
        createContact(a, "later");
        assertEquals(1, operations(a).size());
        assertEquals(11, contacts(a).size());
    }

    /**
     * A node receives a snapshot. Another node does not know it yet, and has
     * removed
     * an operation which is not contained in the snapshot. Verifies that this node
     * is not used while joining, that joining is completed by the supplier, and
     * that
     * the new node is not missing any removed operation afterwards.
     */
    @Test
    void joiningUsesOnlyTheSupplier() {
        Node a = startJoining("a");
        Node b = start("b", a);
        maintain(a, b);
        createContact(b, "b");
        sync(a, b);
        a.network().sync.acknowledgeAll();
        createContact(a, "a");
        sync(b, a);
        b.network().sync.truncateAll();

        Node c = startJoining("c");
        var joinService = new JoinService(c, c.network().userProofs,
                new JoinProtocol(new JoinResponseService(c), c.network().userProofs));
        Connection connection = connect(c, a);
        c.network().userProofs.hostedUsers(connection, List.of(alice));
        assertEquals(Status.COMPLETED, joinService.join(connection, unit(c), bytes -> {
        }).status());
        assertEquals(SyncRejectionProto.SYNC_TRUNCATED, respond(b, c).getFirst().getRejected());
        sync(c, b);
        assertFalse(c.hasUserSyncUnit(alice));

        sync(c, a);
        assertTrue(c.hasUserSyncUnit(alice));
        assertFalse(respond(b, c).getFirst().hasRejected());
        createContact(b, "b2");
        sync(c, b);
        assertEquals(List.of("a", "b", "b2"), contacts(c));
        sync(b, c);
        // the nodes could be processing the changes in the background
        assertEquals(b.read(() -> TestSyncUnits.describeNodes(unit(b))),
                c.read(() -> TestSyncUnits.describeNodes(unit(c))));
    }
}
