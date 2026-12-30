package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.message.MessageBox;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.node.NetworkConfig;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.NodeState;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * Tests nodes leaving a sync unit, and removing lost ones, with nodes connected
 * over loopback TCP.
 */
public class ParticipantRemovalTest {
    @TempDir
    Path tempDir;

    private final Map<String, Node> nodes = new LinkedHashMap<>();
    private UserId alice;
    private byte[] aliceKeyPair;

    @AfterEach
    void tearDown() {
        nodes.values().forEach(Node::close);
        for (String name : nodes.keySet()) {
            var storage = new DataStorage();
            new NodeState(storage); // registers the root handles required by the check
            var report = StorageCheck.check(storage, file(name));
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private String file(String name) {
        return tempDir.resolve(name + ".db").toString();
    }

    /** Starts a node, or restarts it. */
    private Node restart(String name) {
        Node previous = nodes.get(name);
        if (previous != null)
            previous.close();
        Node node = new Node();
        nodes.put(name, node);
        node.start(file(name));
        node.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return node;
    }

    /**
     * Starts a node hosting alice, which joins using the source. The first one
     * creates the user.
     */
    private Node start(String name, Node source) {
        Node node = restart(name);
        if (source == null) {
            alice = node.createUser("Alice");
            aliceKeyPair = node.exportUserKeyPair(alice);
        } else {
            node.importUserKeyPair(aliceKeyPair);
            sync(node, source);
            assertTrue(node.hasUserSyncUnit(alice));
        }
        return node;
    }

    private static Connection connect(Node node, Node peer) {
        node.network().peerFound(peer.network().self());
        return node.network().connect(peer.network().self().getPeerId());
    }

    private static void sync(Node target, Node source) {
        assertTrue(target.network().sync.retrieveAll(connect(target, source), () -> false));
        assertNull(target.blockedBy());
    }

    private static void acknowledge(Node node) {
        node.network().sync.acknowledgeAll();
    }

    /**
     * Exchanges operations and acknowledgments between all nodes until nothing
     * changes anymore.
     */
    private void settle(Node... nodes) {
        for (int i = 0; i < 20; i++) {
            var before = clocks(nodes);
            for (Node target : nodes) {
                for (Node source : nodes) {
                    if (source != target)
                        sync(target, source);
                }
                acknowledge(target);
            }
            if (before.equals(clocks(nodes)))
                return;
        }
        throw new AssertionError("The nodes still exchange operations");
    }

    private Map<ParticipantId, Map<ParticipantId, Long>> clocks(Node... nodes) {
        var result = new HashMap<ParticipantId, Map<ParticipantId, Long>>();
        for (Node node : nodes)
            node.read(() -> result.put(participantId(node), unit(node).receivedClocks()));
        return result;
    }

    private UserSyncUnit unit(Node node) {
        return node.findAnyUserSyncUnit(alice);
    }

    private ParticipantId participantId(Node node) {
        return unit(node).participantId;
    }

    private void remove(Node node, ParticipantId removed) {
        node.modify(() -> unit(node).removeParticipant(removed, alice));
    }

    private void createContact(Node node, String name) {
        node.modify(() -> unit(node).contacts.create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private List<String> contacts(Node node) {
        return node.read(() -> unit(node).contacts.list().stream().map(c -> c.data().getFirstName()).sorted()
                .toList());
    }

    private List<ParticipantId> activeParticipants(Node node) {
        return node.read(() -> unit(node).participantStore.active());
    }

    private String describeNodes(Node node) {
        return node.read(() -> TestSyncUnits.describeNodes(unit(node)));
    }

    private void assertSame(Node... nodes) {
        for (Node node : nodes) {
            assertEquals(contacts(nodes[0]), contacts(node));
            assertEquals(describeNodes(nodes[0]), describeNodes(node));
            assertEquals(nodes.length, activeParticipants(node).size());
        }
    }

    // ------------------------------------------------------------------
    // Leaving
    // ------------------------------------------------------------------

    /**
     * A node leaves after creating a contact. Verifies that it cannot record
     * anything anymore, that the user is only removed once a notification shows
     * that
     * another node has received everything, also after a restart, that the others
     * do
     * not wait for it anymore, and that it can join again.
     */
    @Test
    void leavingNodePassesOnItsChanges() {
        Node a = start("a", null);
        Node b = start("b", a);
        Node c = start("c", a);
        createContact(c, "last");
        c.modify(() -> unit(c).leave());
        assertFalse(c.hasUserSyncUnit(alice));
        assertThrows(IllegalStateException.class, () -> c.userSyncUnit(alice));
        notifyClocks(c, a);
        assertTrue(c.findAnyUserSyncUnit(alice) != null);

        Node c2 = restart("c");
        sync(a, c2);
        notifyClocks(c2, a);
        assertNull(c2.findAnyUserSyncUnit(alice));
        assertTrue(c2.userConfigurations().isEmpty());
        settle(a, b);
        assertEquals(List.of("last"), contacts(b));
        assertSame(a, b);
        a.network().sync.truncateAll();
        assertTrue(a.read(() -> TestSyncUnits.operations(unit(a)).size()) < 5);

        c2.importUserKeyPair(aliceKeyPair);
        sync(c2, b);
        settle(a, b, c2);
        assertSame(a, b, c2);
    }

    /** Tells a node what another one has received. */
    private void notifyClocks(Node node, Node peer) {
        var clocks = peer.read(() -> unit(peer).receivedClocks());
        node.network().sync.removeAfterLeaving(UnitChangedProto.newBuilder()
                .setUnitId(UserSyncUnit.syncUnitId(alice).toProto())
                .addAllClocks(AuthorClocksHelper.toProto(clocks)).build());
    }

    // ------------------------------------------------------------------
    // Removing
    // ------------------------------------------------------------------

    /**
     * A lost node has sent an operation to one of the others only. Verifies that
     * the
     * removal is completed once both others have confirmed it, that both have the
     * operation then, and that operations are removed from the log without waiting
     * for the lost node.
     */
    @Test
    void operationsOfRemovedNodeReachAllOthers() {
        Node a = start("a", null);
        Node b = start("b", a);
        Node lost = start("lost", a);
        settle(a, b, lost);
        createContact(lost, "1");
        sync(a, lost);
        createContact(lost, "2");
        sync(b, lost);
        ParticipantId removed = participantId(lost);
        lost.close();
        createContact(a, "a");

        remove(a, removed);
        assertEquals(List.of(removed), a.read(() -> unit(a).participantStore.removing()));
        acknowledge(a);
        sync(b, a);
        sync(a, b);
        // b has not confirmed yet
        assertEquals(List.of(removed), a.read(() -> unit(a).participantStore.removing()));
        settle(a, b);
        assertEquals(List.of(), a.read(() -> unit(a).participantStore.removing()));
        assertEquals(List.of("1", "2", "a"), contacts(a));
        assertSame(a, b);
        for (Node node : List.of(a, b)) {
            node.network().sync.truncateAll();
            assertTrue(node.read(() -> TestSyncUnits.operations(unit(node)).size()) < 5);
        }
    }

    /**
     * A removed node returns with changes nobody has received, among them a message
     * with a file, and one which only one of the others has received. Verifies that
     * it neither passes on operations to a node knowing the removal, nor receives
     * any, but joins again with a new participant id, also if it is restarted before
     * this has been completed. In the end, all nodes have the change another node
     * has received and the one made after joining, but not the others.
     */
    @Test
    void newChangesOfReturningNodeAreDropped() throws Exception {
        Node a = start("a", null);
        Node b = start("b", a);
        Node c = start("c", a);
        createContact(c, "received");
        sync(b, c);
        createContact(c, "new");
        Path file = Files.write(tempDir.resolve("file"), new byte[100_000]);
        var message = TestMessages.send(c, alice, alice, "text", List.of(file));
        ParticipantId previous = participantId(c);
        remove(a, previous);
        sync(a, c);
        assertEquals(List.of(), contacts(a));

        c.network().sync.retrieveAll(connect(c, a), () -> false);
        assertNotEquals(previous, participantId(c));
        Node c2 = restart("c");
        settle(a, b, c2);
        assertEquals(List.of("received"), contacts(a));
        createContact(c2, "after");
        settle(a, b, c2);
        assertEquals(List.of("after", "received"), contacts(a));
        assertSame(a, b, c2);
        for (Node node : List.of(a, b, c2))
            assertFalse(node.read(() -> unit(node).messages.contains(MessageBox.INBOX, message.key())));
    }

    /**
     * Two nodes remove each other without being connected. Verifies that only the
     * one whose removal is later joins again, and that only its changes are lost.
     */
    @Test
    void nodesRemoveEachOther() {
        Node a = start("a", null);
        Node b = start("b", a);
        settle(a, b);
        ParticipantId participantA = participantId(a);
        ParticipantId participantB = participantId(b);
        createContact(b, "b1");
        remove(a, participantB);
        remove(b, participantA);
        createContact(a, "a");
        createContact(b, "b2");
        acknowledge(a);
        acknowledge(b);
        sync(a, b);
        assertEquals(participantA, participantId(a));
        sync(b, a);
        assertNotEquals(participantB, participantId(b));
        settle(a, b);
        assertEquals(List.of("a"), contacts(a));
        assertSame(a, b);
    }

    /**
     * Two nodes remove each other, and a third one receives both operations.
     * Verifies that only the first one takes effect.
     */
    @Test
    void onlyFirstOfMutualRemovalsTakesEffect() {
        Node a = start("a", null);
        Node b = start("b", a);
        Node c = start("c", a);
        settle(a, b, c);
        ParticipantId participantA = participantId(a);
        ParticipantId participantB = participantId(b);
        createContact(b, "b"); // so its removal is later
        remove(a, participantB);
        remove(b, participantA);
        sync(c, b);
        sync(c, a);
        assertTrue(activeParticipants(c).contains(participantId(c)));
        settle(a, b, c);
        assertEquals(participantA, participantId(a));
        assertNotEquals(participantB, participantId(b));
        assertEquals(List.of("b"), contacts(a));
        assertSame(a, b, c);
    }

    /**
     * While a node is being removed, a second one is lost, which has confirmed the
     * removal and received an operation of the first one nobody else has. Verifies
     * that the first removal is only completed after removing the second one too,
     * and
     * that the remaining nodes have the same state.
     */
    @Test
    void secondNodeIsLostDuringRemoval() {
        Node a = start("a", null);
        Node b = start("b", a);
        Node c = start("c", a);
        Node d = start("d", a);
        settle(a, b, c, d);
        createContact(d, "only c");
        sync(c, d);
        ParticipantId participantC = participantId(c);
        ParticipantId participantD = participantId(d);
        d.close();
        remove(a, participantD);
        sync(c, a);
        acknowledge(c);
        c.close();
        settle(a, b);
        assertEquals(List.of(participantD), a.read(() -> unit(a).participantStore.removing()));
        remove(b, participantC);
        settle(a, b);
        assertEquals(List.of(), a.read(() -> unit(a).participantStore.removing()));
        assertEquals(List.of(), contacts(a));
        assertSame(a, b);
    }

    /**
     * A node which does not know about its removal adds another one. Verifies that
     * both join again, and that changes made afterwards reach all nodes.
     */
    @Test
    void nodeAddedByRemovedOneJoinsAgain() {
        Node a = start("a", null);
        Node b = start("b", a);
        settle(a, b);
        remove(a, participantId(b));
        acknowledge(a);
        Node c = start("c", b);
        ParticipantId previous = participantId(c);
        createContact(c, "c");
        sync(a, c);
        assertEquals(List.of(), contacts(a));
        sync(c, a);
        assertNotEquals(previous, participantId(c));
        settle(a, b, c);
        assertEquals(List.of(), contacts(a));
        createContact(c, "after");
        settle(a, b, c);
        assertEquals(List.of("after"), contacts(a));
        assertSame(a, b, c);
    }

    /**
     * Four nodes randomly create contacts, exchange operations, acknowledge them,
     * remove each other and restart. Verifies that in the end all nodes are active
     * and have the same state, that no contact exists twice, and that contacts
     * created afterwards on each node reach all others.
     */
    @Tag("integration") // takes longer than a second
    @ParameterizedTest
    @ValueSource(longs = { 1, 2 })
    void randomRemovalsConverge(long seedOffset) {
        long seed = Long.getLong("seed", 0) + seedOffset;
        var random = new Random(seed);
        var names = List.of("a", "b", "c", "d");
        Node first = start("a", null);
        for (String name : names.subList(1, names.size()))
            start(name, first);
        settle(nodes.values().toArray(Node[]::new));
        var created = new ArrayList<String>();
        for (int i = 0; i < 120; i++) {
            String name = names.get(random.nextInt(names.size()));
            Node node = nodes.get(name);
            switch (random.nextInt(12)) {
                case 0, 1, 2, 3, 4 -> {
                    Node source = nodes.get(names.get(random.nextInt(names.size())));
                    if (source != node)
                        sync(node, source);
                }
                case 5, 6 -> acknowledge(node);
                case 7 -> {
                    if (random.nextInt(4) == 0)
                        restart(name);
                }
                case 8 -> {
                    if (random.nextInt(3) > 0 || !node.hasUserSyncUnit(alice))
                        continue;
                    var others = activeParticipants(node).stream()
                            .filter(author -> !author.equals(participantId(node))).toList();
                    if (!others.isEmpty() && activeParticipants(node).contains(participantId(node))) {
                        remove(node, others.get(random.nextInt(others.size())));
                    }
                }
                default -> {
                    if (node.hasUserSyncUnit(alice)) {
                        createContact(node, "" + i);
                        created.add("" + i);
                    }
                }
            }
        }
        var all = nodes.values().toArray(Node[]::new);
        settle(all);
        // changes nobody has received before a removal are lost
        var remaining = contacts(all[0]);
        assertEquals(remaining.stream().distinct().toList(), remaining);
        assertTrue(created.containsAll(remaining));
        for (String name : names)
            createContact(nodes.get(name), "after " + name);
        settle(all);
        assertEquals(Stream.concat(remaining.stream(), names.stream().map(name -> "after " + name)).sorted().toList(),
                contacts(all[0]));
        // nodes which have joined again remain listed, but are not active
        for (Node node : all) {
            assertEquals(contacts(all[0]), contacts(node));
            assertEquals(describeNodes(all[0]), describeNodes(node));
            assertTrue(activeParticipants(node).contains(participantId(node)));
        }
    }
}
