package com.github.ruediste.p2psync.folder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.folder.FolderInfo.State;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.node.NetworkConfig;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.TestNodes;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;

/**
 * Tests sharing a folder with other users. Each has a node of its own, which
 * synchronize automatically while they are connected.
 */
@Tag("integration") // takes longer than a second
class FolderMembersTest {
    @TempDir
    Path tempDir;

    private final List<Node> nodes = new ArrayList<>();
    private Node a;
    private Node b;
    private Node c;
    private UserId alice;
    private UserId bob;
    private UserId carol;
    private FullGuid folder;

    @BeforeEach
    void setUp() {
        a = start("a");
        b = start("b");
        c = start("c");
        alice = a.createUser("Alice");
        bob = b.createUser("Bob");
        carol = c.createUser("Carol");
        folder = a.folders.create(alice, "Documents");
        connect();
    }

    @AfterEach
    void tearDown() {
        for (Node node : nodes) {
            assertNull(node.blockedBy());
            String path = node.databaseFile().toString();
            node.close();
            var storage = new DataStorage();
            TestNodes.registerRoots(storage);
            var report = StorageCheck.check(storage, path);
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private Node start(String name) {
        var node = new Node();
        nodes.add(node);
        node.start(tempDir.resolve(name + ".db").toString());
        startNetwork(node);
        return node;
    }

    private static void startNetwork(Node node) {
        node.startNetwork(NetworkConfig.loopback().withLogMaintenanceDelay(Duration.ofMillis(100)));
    }

    private void connect() {
        for (Node node : nodes) {
            for (Node other : nodes) {
                if (node != other && node.network() != null && other.network() != null)
                    node.network().peerFound(other.network().self());
            }
        }
    }

    private void disconnect() {
        nodes.forEach(Node::stopNetwork);
    }

    private void reconnect(Node... connected) {
        for (Node node : connected)
            startNetwork(node);
        connect();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    private void accept(Node node, UserId user) throws InterruptedException {
        waitFor(() -> invite(node, user) != null);
        node.folders.accept(user, invite(node, user));
    }

    /** The latest invitation received, {@code null} if there is none. */
    private static FolderInvite invite(Node node, UserId user) {
        return node.read(() -> node.userSyncUnit(user).messages.inbox(null, 10)).stream()
                .flatMap(message -> message.message().attachments().stream())
                .filter(InviteAttachment.class::isInstance).map(attachment -> ((InviteAttachment) attachment).invite())
                .findFirst().orElse(null);
    }

    private void join(Node node, UserId user, FolderRole role) throws InterruptedException {
        a.folders.invite(alice, folder, user, role, "");
        accept(node, user);
        waitFor(() -> state(node, user) == State.AVAILABLE);
    }

    private State state(Node node, UserId user) {
        return node.folders.list(user).stream().filter(info -> info.id().equals(folder)).findFirst()
                .map(FolderInfo::state).orElse(null);
    }

    private FolderRole role(Node node, UserId user) {
        return node.read(() -> {
            var unit = node.findFolder(folder);
            return unit == null ? null : unit.members.role(user);
        });
    }

    private List<String> names(Node node) {
        return node.read(() -> {
            var unit = node.findFolder(folder);
            return unit == null ? List.of()
                    : unit.files.list(FolderStore.ROOT, -1, 100).stream().map(FolderEntry::name).sorted().toList();
        });
    }

    private void createDirectory(Node node, UserId user, String name) {
        node.modify(() -> node.findFolder(folder).files.createDirectory(user, FolderStore.ROOT, name));
    }

    /**
     * Invites two users as writer and reader. Verifies that both get the files
     * under
     * the name of the inviter, that the changes of the writer arrive at all, and
     * that the reader can change neither files nor members. After changing the
     * roles,
     * the changes of the former reader are accepted, those of the former writer are
     * not.
     */
    @Test
    void rolesLimitChanges() throws Exception {
        createDirectory(a, alice, "1");
        join(b, bob, FolderRole.WRITER);
        join(c, carol, FolderRole.READER);
        assertEquals("Documents", c.folders.list(carol).getFirst().label());
        assertEquals(List.of("1"), names(c));
        createDirectory(b, bob, "2");
        for (Node node : nodes)
            waitFor(() -> names(node).equals(List.of("1", "2")));
        waitUntilKnown();
        assertThrows(IllegalStateException.class, () -> createDirectory(c, carol, "3"));
        assertThrows(IllegalArgumentException.class, () -> c.folders.setRole(carol, folder, carol, FolderRole.WRITER));
        assertThrows(IllegalArgumentException.class, () -> b.folders.removeMember(bob, folder, carol));
        assertThrows(IllegalArgumentException.class, () -> a.folders.setRole(alice, folder, alice, FolderRole.READER));

        // pretends to be allowed to make a change
        c.modify(() -> c.findFolder(folder)
                .record(FolderOperations.create(new FullGuid(c.findFolder(folder).participantId, 1),
                        FolderStore.ROOT, "forged", true, false, 1, null, null), carol, null));
        c.modify(() -> c.findFolder(folder).record(FolderOperations.setMember(carol, FolderRole.MANAGER), carol, null));
        assertEquals(List.of("1", "2"), names(c));
        // otherwise, the changes above could get a later timestamp than the new role
        var clocks = c.read(() -> c.findFolder(folder).receivedClocks());
        waitFor(() -> clocks.entrySet().stream().allMatch(entry -> a
                .read(() -> a.findFolder(folder).receivedClock(entry.getKey())) >= entry.getValue()));

        a.folders.setRole(alice, folder, carol, FolderRole.WRITER);
        a.folders.setRole(alice, folder, bob, FolderRole.READER);
        waitFor(() -> role(c, carol) == FolderRole.WRITER && role(b, bob) == FolderRole.READER);
        assertThrows(IllegalStateException.class, () -> createDirectory(b, bob, "4"));
        createDirectory(c, carol, "5");
        for (Node node : nodes)
            waitFor(() -> names(node).equals(List.of("1", "2", "5")));
        assertEquals(3, a.folders.members(alice, folder).size());
        for (var member : a.folders.members(alice, folder))
            assertEquals(1, member.nodes().size());
    }

    /**
     * Joins while the node of the inviting user is not available. Verifies that the
     * folder is retrieved from another member.
     */
    @Test
    void joiningFromAnotherMember() throws Exception {
        createDirectory(a, alice, "1");
        join(b, bob, FolderRole.WRITER);
        a.folders.invite(alice, folder, carol, FolderRole.WRITER, "");
        waitFor(() -> invite(c, carol) != null && role(b, carol) != null);
        a.stopNetwork();
        accept(c, carol);
        waitFor(() -> state(c, carol) == State.AVAILABLE);
        assertEquals(List.of("1"), names(c));
        reconnect(a);
        createDirectory(c, carol, "2");
        waitFor(() -> names(a).equals(List.of("1", "2")));
    }

    /**
     * Two nodes of the same user accept the same invitation. Verifies that the
     * folder
     * is available on both, and that it is only in the list once.
     */
    @Test
    void acceptingOnTwoNodes() throws Exception {
        Node b2 = start("b2");
        b2.importUserKeyPair(b.exportUserKeyPair(bob));
        connect();
        waitFor(() -> b2.hasUserSyncUnit(bob));
        a.folders.invite(alice, folder, bob, FolderRole.WRITER, "");
        accept(b, bob);
        accept(b2, bob);
        waitFor(() -> state(b, bob) == State.AVAILABLE && state(b2, bob) == State.AVAILABLE);
        assertEquals(1, b2.folders.list(bob).size());
        createDirectory(b2, bob, "1");
        waitFor(() -> names(a).equals(List.of("1")));
        waitFor(() -> a.folders.members(alice, folder).stream()
                .anyMatch(member -> member.user().equals(bob) && member.nodes().size() == 2));
    }

    /**
     * Removes a member while its node is offline and changes files. Verifies that
     * the
     * node keeps its files read-only, and does not get further changes, and that
     * the
     * others do not wait for it. After being invited again, the copy is only
     * replaced once the user agrees, also after a restart. Then the node has the
     * current files, and the changes made while offline are lost.
     */
    @Test
    void memberIsRemovedAndReturns() throws Exception {
        createDirectory(a, alice, "1");
        join(b, bob, FolderRole.WRITER);
        join(c, carol, FolderRole.WRITER);
        disconnect();
        createDirectory(b, bob, "offline");
        a.folders.removeMember(alice, folder, bob);
        createDirectory(a, alice, "2");
        reconnect(a, b, c);
        waitFor(() -> state(b, bob) == State.EXCLUDED);
        waitFor(() -> names(c).equals(List.of("1", "2")));
        assertEquals(List.of("1", "offline"), names(b));
        assertEquals(List.of("1", "2"), names(a));
        assertThrows(IllegalStateException.class, () -> createDirectory(b, bob, "3"));
        waitFor(() -> a.read(() -> a.findFolder(folder).participants()).size() == 2);
        assertEquals(List.of(), b.folders.members(bob, folder));
        assertFalse(b.folders.isAccepted(bob, invite(b, bob)));

        a.folders.invite(alice, folder, bob, FolderRole.WRITER, "");
        syncUntil(b, () -> state(b, bob) == State.REPLACEABLE);
        assertEquals(List.of("1", "offline"), names(b));
        assertFalse(b.folders.isAccepted(bob, invite(b, bob)));
        assertTrue(b.folders.needsReplacementConfirmation(folder));
        String path = b.databaseFile().toString();
        b.close();
        nodes.remove(b);
        b = new Node();
        nodes.add(b);
        b.start(path);
        assertEquals(State.REPLACEABLE, state(b, bob));
        assertEquals(List.of("1", "offline"), names(b));
        reconnect(b);

        b.folders.replaceCopy(folder);
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        createDirectory(b, bob, "3");
        for (Node node : nodes)
            waitFor(() -> names(node).equals(List.of("1", "2", "3")));
    }

    /**
     * Removes a node, but not its user, twice. Verifies that it joins again without
     * asking if its changes have been received. Otherwise, it keeps its files
     * read-only until the user agrees, also if it contacts the others several times
     * and after the removal has been completed.
     */
    @Test
    void removedNodeAsksBeforeLosingChanges() throws Exception {
        join(b, bob, FolderRole.WRITER);
        join(c, carol, FolderRole.WRITER);
        createDirectory(b, bob, "1");
        for (Node node : nodes)
            waitFor(() -> names(node).equals(List.of("1")));
        waitUntilKnown();
        var first = participantId(b);
        disconnect();
        removeParticipant(first);
        reconnect(a, b, c);
        syncUntil(b, () -> {
            var current = participantId(b);
            return current != null && !current.equals(first) && state(b, bob) == State.AVAILABLE;
        });
        assertEquals(List.of("1"), names(b));
        waitUntilKnown();

        var second = participantId(b);
        disconnect();
        createDirectory(b, bob, "offline");
        removeParticipant(second);
        createDirectory(a, alice, "2");
        reconnect(a, b, c);
        syncUntil(b, () -> state(b, bob) == State.REPLACEABLE);
        syncUntil(b, () -> !hasOperations(b));
        for (int i = 0; i < 5; i++) {
            b.network().syncCtrl.syncNow();
            Thread.sleep(100);
        }
        assertEquals(State.REPLACEABLE, state(b, bob));
        assertEquals(second, participantId(b));
        assertEquals(List.of("1", "offline"), names(b));
        assertThrows(IllegalStateException.class, () -> createDirectory(b, bob, "3"));

        b.folders.replaceCopy(folder);
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        createDirectory(b, bob, "3");
        for (Node node : nodes)
            waitFor(() -> names(node).equals(List.of("1", "2", "3")));
    }

    /**
     * Removes a node which can afterwards only reach a member who did not invite
     * its user. Verifies that it joins again using the node of this member, which it
     * only knows from its previous copy of the folder.
     */
    @Test
    void removedNodeJoinsAgainUsingOtherMember() throws Exception {
        join(b, bob, FolderRole.WRITER);
        join(c, carol, FolderRole.WRITER);
        createDirectory(b, bob, "1");
        for (Node node : nodes)
            waitFor(() -> names(node).equals(List.of("1")));
        waitUntilKnown();
        var previous = participantId(b);
        disconnect();
        removeParticipant(previous);
        reconnect(a, c);
        waitFor(() -> c.read(() -> c.findFolder(folder).participants().stream()
                .noneMatch(node -> node.id().equals(previous) && !node.removing())));
        a.stopNetwork();
        reconnect(b);
        syncUntil(b, () -> {
            var current = participantId(b);
            return current != null && !current.equals(previous) && state(b, bob) == State.AVAILABLE;
        });
        assertEquals(List.of("1"), names(b));
    }

    /**
     * Removes a member and adds the user again while the node is offline, so it
     * never learns that the user was not a member. Verifies that it still asks
     * before its changes are lost.
     */
    @Test
    void nodeOfflineDuringRemovalAndInvitationAsks() throws Exception {
        join(b, bob, FolderRole.WRITER);
        waitFor(() -> a.read(() -> a.findFolder(folder).participants().size()) == 2);
        disconnect();
        createDirectory(b, bob, "offline");
        a.folders.removeMember(alice, folder, bob);
        a.folders.invite(alice, folder, bob, FolderRole.WRITER, "");
        reconnect(a, b);
        syncUntil(b, () -> state(b, bob) == State.REPLACEABLE);
        assertEquals(List.of("offline"), names(b));
        b.folders.replaceCopy(folder);
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        assertEquals(List.of(), names(b));
    }

    /** {@code null} while the folder is not available, also while joining it again. */
    private ParticipantId participantId(Node node) {
        return node.read(() -> {
            var unit = node.findFolder(folder);
            return unit == null ? null : unit.participantId;
        });
    }

    private void removeParticipant(ParticipantId author) {
        a.modify(() -> a.findFolder(folder).removeParticipant(author, alice));
    }

    /** Synchronizes repeatedly, as an excluded node is not notified. */
    private static void syncUntil(Node node, BooleanSupplier condition) throws InterruptedException {
        waitFor(() -> {
            node.network().syncCtrl.syncNow();
            return condition.getAsBoolean();
        });
    }

    /**
     * Waits until each node knows all others. A removal does not have to be
     * confirmed by those which are not known.
     */
    private void waitUntilKnown() throws InterruptedException {
        for (Node node : nodes)
            waitFor(() -> node.read(() -> node.findFolder(folder).participants().size()) == nodes.size());
    }

    private boolean hasOperations(Node node) {
        return node.read(() -> node.findFolder(folder).operations.log.higherKey(null) != null);
    }

    /**
     * Removes a member while another one is offline. Verifies that the excluded
     * node
     * keeps its operations until all others have confirmed the removal, and only
     * the current state afterwards. As all its changes have been published, it
     * joins again without asking after the next invitation.
     */
    @Test
    void historyIsRemovedOnceRemovalIsCompleted() throws Exception {
        join(b, bob, FolderRole.WRITER);
        join(c, carol, FolderRole.WRITER);
        createDirectory(b, bob, "1");
        for (Node node : nodes)
            waitFor(() -> names(node).equals(List.of("1")));
        waitUntilKnown();
        c.stopNetwork();
        a.folders.removeMember(alice, folder, bob);
        syncUntil(b, () -> state(b, bob) == State.EXCLUDED);
        for (int i = 0; i < 5; i++) {
            b.network().syncCtrl.syncNow();
            Thread.sleep(100);
        }
        assertTrue(hasOperations(b));
        reconnect(c);
        syncUntil(b, () -> !hasOperations(b));
        assertEquals(List.of("1"), names(b));
        assertEquals(State.EXCLUDED, state(b, bob));
        assertFalse(b.folders.needsReplacementConfirmation(folder));

        createDirectory(a, alice, "2");
        a.folders.invite(alice, folder, bob, FolderRole.WRITER, "");
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        assertEquals(List.of("1", "2"), names(b));
    }

    /**
     * A manager removes a member after having been removed by a third one, without
     * knowing it. Verifies that the node of the member is excluded at first, but
     * takes part again after it has received the earlier removal, including its
     * change nobody has received.
     */
    @Test
    void earlierRemovalCancelsExclusion() throws Exception {
        join(b, bob, FolderRole.WRITER);
        join(c, carol, FolderRole.MANAGER);
        waitUntilKnown();
        disconnect();
        c.folders.removeMember(carol, folder, alice);
        // the second removal gets a later timestamp
        for (int i = 0; i < 20; i++)
            createDirectory(a, alice, "a" + i);
        a.folders.removeMember(alice, folder, bob);
        createDirectory(b, bob, "b");
        reconnect(a, b);
        syncUntil(b, () -> state(b, bob) == State.EXCLUDED);
        a.stopNetwork();
        reconnect(c);
        syncUntil(b, () -> state(b, bob) == State.AVAILABLE);
        waitFor(() -> names(c).equals(List.of("b")));
        createDirectory(b, bob, "c");
        waitFor(() -> names(c).equals(List.of("b", "c")));
    }

    /**
     * Two managers remove each other while they are not connected. Verifies that
     * only
     * the first removal has an effect, on all nodes.
     */
    @Test
    void managersRemoveEachOther() throws Exception {
        join(b, bob, FolderRole.MANAGER);
        join(c, carol, FolderRole.READER);
        waitUntilKnown();
        disconnect();
        a.folders.removeMember(alice, folder, bob);
        b.folders.removeMember(bob, folder, alice);
        reconnect(a, b, c);
        waitFor(() -> {
            // the excluded one is not notified, but finds out in its next cycle
            a.network().syncCtrl.syncNow();
            b.network().syncCtrl.syncNow();
            return state(a, alice) == State.EXCLUDED || state(b, bob) == State.EXCLUDED;
        });
        boolean aliceRemains = state(b, bob) == State.EXCLUDED;
        Node remaining = aliceRemains ? a : b;
        UserId manager = aliceRemains ? alice : bob;
        UserId removed = aliceRemains ? bob : alice;
        for (Node node : List.of(remaining, c))
            waitFor(() -> role(node, removed) == null && role(node, manager) == FolderRole.MANAGER);
        createDirectory(remaining, manager, "1");
        waitFor(() -> names(c).equals(List.of("1")));
        assertEquals(State.AVAILABLE, state(remaining, manager));
    }

    /**
     * A member removes the folder. Verifies that it disappears from the node, and
     * that the user is not a member anymore. The only manager cannot do so while
     * there are others.
     */
    @Test
    void memberLeaves() throws Exception {
        join(b, bob, FolderRole.WRITER);
        join(c, carol, FolderRole.WRITER);
        assertThrows(IllegalArgumentException.class, () -> a.folders.remove(alice, folder));
        b.folders.remove(bob, folder);
        waitFor(() -> b.read(() -> b.allFolders().findAny().isEmpty()));
        for (Node node : List.of(a, c))
            waitFor(() -> role(node, bob) == null);
        a.folders.setRole(alice, folder, carol, FolderRole.MANAGER);
        waitFor(() -> role(c, carol) == FolderRole.MANAGER);
        a.folders.remove(alice, folder);
        waitFor(() -> role(c, alice) == null);
        waitFor(() -> a.read(() -> a.allFolders().findAny().isEmpty()));
        createDirectory(c, carol, "1");
        assertEquals(List.of("1"), names(c));
    }

    /**
     * Two members use the same node. Verifies that both can change files there.
     * After
     * one of them has been removed, the other one still gets changes, and only the
     * removed one does not see the folder anymore.
     */
    @Test
    void twoMembersOnOneNode() throws Exception {
        join(b, bob, FolderRole.WRITER);
        var dave = b.createUser("Dave");
        a.folders.invite(alice, folder, dave, FolderRole.WRITER, "");
        accept(b, dave);
        waitFor(() -> b.read(() -> b.findFolder(folder).canWrite(dave)));
        createDirectory(b, dave, "dave");
        createDirectory(b, bob, "bob");
        waitFor(() -> names(a).equals(List.of("bob", "dave")));
        a.folders.removeMember(alice, folder, bob);
        waitFor(() -> state(b, bob) == State.EXCLUDED);
        createDirectory(a, alice, "a");
        waitFor(() -> names(b).equals(List.of("a", "bob", "dave")));
        createDirectory(b, dave, "x");
        waitFor(() -> names(a).equals(List.of("a", "bob", "dave", "x")));
        assertEquals(State.AVAILABLE, state(b, dave));
        assertThrows(IllegalStateException.class, () -> createDirectory(b, bob, "y"));
        b.folders.remove(dave, folder);
        waitFor(() -> role(a, dave) == null);
    }
}
