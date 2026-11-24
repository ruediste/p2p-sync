package com.github.ruediste.p2psync.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node.Network;
import com.github.ruediste.p2psync.proto.Sync;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.storage.StorageCheck.BlockKind;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;
import com.github.ruediste.p2psync.syncunit.UnitRootStore;
import com.google.protobuf.ByteString;

/**
 * The bulk state of a node (todo items, received messages, delivery marks) has
 * to live in the data file: it is read back from B-trees, survives a restart,
 * is rebuilt without leaking blocks and never inflates the node state blob. The
 * storage of a sync unit the node stops hosting is released again.
 */
class BulkStateStorageTest {
    @TempDir
    Path tempDir;

    private static byte[] randomBytes(int length, long seed) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static void assertNoLeaks(Path dataFile) {
        var checkStorage = new DataStorage();
        Node.registerStorageCheckHandles(checkStorage);
        var report = StorageCheck.check(checkStorage, dataFile.toString());
        assertTrue(report.isOk(), () -> "storage check failed: " + report.errors);
        for (var area : new Area[] { Area.META, Area.DATA })
            assertEquals(0, report.stats.get(area).blocks(BlockKind.UNREFERENCED),
                    () -> "unreferenced blocks in " + area + " of " + dataFile.getFileName());
    }

    private static void assertMergedTodoList(Node node, UserId user, SyncUnitId todo) {
        var list = node.syncUnits().todoList(todo);
        assertEquals(Set.of("x", "z"), list.listItems(user).keySet());
        assertArrayEquals("replaced by B".getBytes(), list.readItem(user, "x"));
        assertArrayEquals("new from B".getBytes(), list.readItem(user, "z"));
        assertNull(list.readItem(user, "y"));
    }

    /**
     * Replaces and deletes todo items and adds new ones, then restarts the node.
     * The list must always show the latest operation per item, a deleted or never
     * existing item must read as null, and after the restart, which rebuilds the
     * index by replaying the log, everything must be the same and the data file
     * must contain no unreferenced blocks.
     */
    @Test
    void todoItemsFollowTheirLatestOperationAndSurviveRestart() {
        Path dataFile = tempDir.resolve("todo.db");
        UserId userId;
        SyncUnitId todo;
        try (var node = new Node(new Network(), dataFile)) {
            userId = node.createNewUser("owner").data.userId();
            todo = node.syncUnits().create(userId, SyncUnitAuthorization.Type.TODO_LIST);
            var list = node.syncUnits().todoList(todo);
            list.putItem(userId, "a", "one".getBytes());
            list.putItem(userId, "b", "two".getBytes());
            list.putItem(userId, "a", "three".getBytes());
            list.deleteItem(userId, "b");
            list.putItem(userId, "c", new byte[0]);

            assertEquals(Set.of("a", "c"), list.listItems(userId).keySet());
            assertArrayEquals("three".getBytes(), list.readItem(userId, "a"));
            assertArrayEquals(new byte[0], list.readItem(userId, "c"));
            assertNull(list.readItem(userId, "b"));
            assertNull(list.readItem(userId, "never"));
        }
        assertNoLeaks(dataFile);

        try (var node = new Node(new Network(), dataFile)) {
            var list = node.syncUnits().todoList(todo);
            assertEquals(Set.of("a", "c"), list.listItems(userId).keySet());
            assertArrayEquals("three".getBytes(), list.readItem(userId, "a"));
            assertNull(list.readItem(userId, "b"));
            list.putItem(userId, "b", "again".getBytes());
            assertArrayEquals("again".getBytes(), list.readItem(userId, "b"));
        }
        assertNoLeaks(dataFile);
    }

    /**
     * Edits one todo list on two nodes and synchronizes them in both directions,
     * which merges the received operations into the replicated unit on each node.
     * Each node must see the edits of the other (replacement, deletion, new item),
     * also after a restart of the node with a data file, and that file must not
     * leak blocks of the content index.
     */
    @Test
    void todoItemsMergeBetweenNodes() {
        Path dataFile = tempDir.resolve("owner.db");
        var network = new Network();
        UserId ownerId;
        SyncUnitId todo;
        try (var nodeA = new Node(network, dataFile); var nodeB = new Node(network)) {
            ownerId = nodeA.createNewUser("owner").data.userId();
            var memberId = nodeB.createNewUser("member").data.userId();
            todo = nodeA.syncUnits().create(ownerId, SyncUnitAuthorization.Type.TODO_LIST);
            nodeA.syncUnits().get(todo).invite(ownerId, memberId, SyncUnitAuthorization.Role.EDITOR);
            nodeB.syncUnits().join(nodeA.peerId, todo, memberId);

            nodeA.syncUnits().todoList(todo).putItem(ownerId, "x", "from A".getBytes());
            nodeA.syncUnits().todoList(todo).putItem(ownerId, "y", "doomed".getBytes());
            nodeB.syncKnownPeers();
            assertArrayEquals("from A".getBytes(), nodeB.syncUnits().todoList(todo).readItem(memberId, "x"));

            nodeB.syncUnits().todoList(todo).putItem(memberId, "x", "replaced by B".getBytes());
            nodeB.syncUnits().todoList(todo).deleteItem(memberId, "y");
            nodeB.syncUnits().todoList(todo).putItem(memberId, "z", "new from B".getBytes());
            nodeA.syncKnownPeers();

            assertMergedTodoList(nodeA, ownerId, todo);
            assertMergedTodoList(nodeB, memberId, todo);
        }
        assertNoLeaks(dataFile);

        try (var node = new Node(new Network(), dataFile)) {
            assertMergedTodoList(node, ownerId, todo);
        }
    }

    /**
     * Sends a chat message with a large attachment and stores a large todo item,
     * then compares the node state blob, which holds the small per-node metadata,
     * against the payload size: it must stay tiny because the payloads live in the
     * B-trees. After a restart the message, its attachment, the todo item and the
     * delivery mark of the sender (nothing left in the outbox) must still be there
     * and the data files must not contain unreferenced blocks.
     */
    @Test
    void largePayloadsStayOutOfTheNodeStateAndSurviveRestart() {
        Path senderFile = tempDir.resolve("sender.db");
        Path recipientFile = tempDir.resolve("recipient.db");
        byte[] payload = randomBytes(400_000, 7);
        var attachment = Sync.SyncUnitAttachmentProto.newBuilder().setName("big.bin")
                .setMediaType("application/octet-stream").setContent(ByteString.copyFrom(payload)).build();
        var network = new Network();
        UserId senderId;
        UserId recipientId;
        SyncUnitId todo;
        try (var senderNode = new Node(network, senderFile); var recipientNode = new Node(network, recipientFile)) {
            var sender = senderNode.createNewUser("sender");
            var recipient = recipientNode.createNewUser("recipient");
            senderId = sender.data.userId();
            recipientId = recipient.data.userId();
            sender.sendChatMessage(recipientId, "with attachment", List.of(attachment));
            todo = recipientNode.syncUnits().create(recipientId, SyncUnitAuthorization.Type.TODO_LIST);
            recipientNode.syncUnits().todoList(todo).putItem(recipientId, "big", payload);

            assertEquals(1, recipientNode.getInboxMessages(recipientId).size());
            assertTrue(senderNode.getOutboxMessages(senderId).isEmpty());
            for (var node : List.of(senderNode, recipientNode)) {
                int stateSize = node.storage.get(BlobStorage.NODE_STATE_ID).orElseThrow().length;
                assertTrue(stateSize < payload.length / 10,
                        "node state of " + stateSize + " bytes holds payload data");
            }
        }
        assertNoLeaks(senderFile);
        assertNoLeaks(recipientFile);

        try (var senderNode = new Node(new Network(), senderFile);
                var recipientNode = new Node(new Network(), recipientFile)) {
            assertTrue(senderNode.getOutboxMessages(senderId).isEmpty());
            var inbox = recipientNode.getInboxMessages(recipientId);
            assertEquals(1, inbox.size());
            assertEquals("with attachment", inbox.get(0).getBody());
            assertArrayEquals(payload, inbox.get(0).getAttachments(0).getContent().toByteArray());
            assertArrayEquals(payload, recipientNode.syncUnits().todoList(todo).readItem(recipientId, "big"));
            assertEquals(1, recipientNode.getUserMessageLog(recipientId).size());
        }
    }

    /**
     * Gives a member node a copy of a shared folder, a todo list and a message
     * channel, each with content, and removes the member from all three on the
     * owner node. The member node has to stop hosting the revoked copies and
     * release their storage: after a restart no B-tree root of the copies may be
     * registered in the unit root store any more (the storage check treats every
     * registered root as in use, so it cannot detect such leftovers itself) and
     * the data file must contain no unreferenced blocks. Before the removal the
     * copies must own roots, otherwise the check afterwards would prove nothing.
     */
    @Test
    void revokedSyncUnitsReleaseTheirStorage() {
        Path memberFile = tempDir.resolve("member.db");
        var network = new Network();
        List<SyncUnitId> units;
        try (var owner = new Node(network); var member = new Node(network, memberFile)) {
            var ownerId = owner.createNewUser("owner").data.userId();
            var memberId = member.createNewUser("member").data.userId();
            var folder = owner.syncUnits().create(ownerId, SyncUnitAuthorization.Type.SHARED_FOLDER);
            var todo = owner.syncUnits().create(ownerId, SyncUnitAuthorization.Type.TODO_LIST);
            var channel = owner.syncUnits().create(ownerId, SyncUnitAuthorization.Type.MESSAGE_CHANNEL);
            units = List.of(folder, todo, channel);
            owner.syncUnits().sharedFolder(folder).putFile(ownerId, "notes/a.txt", "file".getBytes());
            owner.syncUnits().todoList(todo).putItem(ownerId, "a", "item".getBytes());
            owner.syncUnits().messageChannel(channel).send(ownerId,
                    Sync.SyncUnitMessageProto.newBuilder().setText("hello").build());
            owner.syncUnits().get(folder).invite(ownerId, memberId, SyncUnitAuthorization.Role.EDITOR);
            owner.syncUnits().get(todo).invite(ownerId, memberId, SyncUnitAuthorization.Role.EDITOR);
            owner.syncUnits().get(channel).invite(ownerId, memberId, SyncUnitAuthorization.Role.MEMBER);
            for (var id : units)
                member.syncUnits().join(owner.peerId, id, memberId);
            owner.syncKnownPeers();

            var roots = member.syncUnits().host().unitRoots();
            for (var id : units)
                assertNotEquals(0, roots.get(id, UnitRootStore.SYNC_UNIT_OPERATIONS));
            assertNotEquals(0, roots.get(folder, UnitRootStore.FILE_TREE));
            assertNotEquals(0, roots.get(todo, UnitRootStore.CONTENT_INDEX));

            for (var id : units)
                owner.syncUnits().get(id).removeMember(ownerId, memberId);
            member.syncKnownPeers();

            for (var id : units)
                assertFalse(member.syncUnits().hosts(id));
        }
        assertNoLeaks(memberFile);

        try (var member = new Node(new Network(), memberFile)) {
            var roots = member.syncUnits().host().unitRoots();
            for (var id : units) {
                assertFalse(member.syncUnits().hosts(id));
                for (int kind = 0; kind <= UnitRootStore.DELIVERED_MESSAGES; kind++)
                    assertEquals(0, roots.get(id, kind), "root of kind " + kind + " of a revoked unit");
            }
        }
    }
}
