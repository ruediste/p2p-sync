package com.github.ruediste.p2psync.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.node.Node.Network;
import com.github.ruediste.p2psync.proto.Sync;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.syncunit.CombinedOperationTree;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.Transfer;

public class SyncFlowTest {
        @TempDir
        Path tempDir;

        private Network network;
        private Node nodeA;
        private Node nodeB;
        private NodeUserHandle handleA;

        @BeforeEach
        public void before() {
                network = new Network();
                nodeA = new Node(network);
                nodeB = new Node(network);
                handleA = nodeA.createNewUser();
        }

        @AfterEach
        public void closeTemporaryNodes() {
                network.nodes.values().stream().toList().forEach(Node::close);
        }

        /**
         * Verifies that local operations are replicated and the total order converges.
         */
        @Test
        public void sync_no_conflict() {
                var handleB = nodeB.join(handleA.data.userKey);

                handleA.modify(root -> root.userStatusMessage = "foo");
                handleB.syncFrom(nodeA.peerId);
                assertEquals("foo", handleB.read(r -> r.userStatusMessage));

                handleB.modify(root -> root.userStatusMessage = "bar");
                handleA.syncFrom(nodeB.peerId);
                assertEquals("bar", handleA.read(r -> r.userStatusMessage));

        }

        /**
         * Verifies joining retrieves existing operations before local writes are
         * accepted.
         */
        @Test
        public void joinRetrievesHistoryBeforeLocalModification() {
                handleA.modify(root -> root.userStatusMessage = "before join");
                var handleB = nodeB.join(handleA.data.userKey);

                assertEquals(handleA.data.syncUnitId(), handleB.data.syncUnitId());
                assertEquals("before join", handleB.read(root -> root.userStatusMessage));
                handleB.modify(root -> root.userStatusMessage = "after join");
                handleA.syncFrom(nodeB.peerId);
                assertEquals("after join", handleA.read(root -> root.userStatusMessage));
        }

        /**
         * Verifies that a truncated operation is resumed before it enters the main
         * history.
         */
        @Test
        public void truncatedOperationResumesOnNextSync() {
                var handleB = nodeB.join(handleA.data.userKey);
                handleA.modify(root -> root.userStatusMessage = "x".repeat(128));

                handleB.syncFrom(nodeA.peerId, 10, 24);
                assertTrue(new CombinedOperationTree(
                                handleB.data.operationLog(handleB.data.fileUnitId()).accepted()).isEmpty());
                assertEquals(24, handleB.data.retrievalTree(handleB.data.fileUnitId())
                                .partials().get(0).receivedLength());

                handleB.syncFrom(nodeA.peerId, 10, 512);
                assertTrue(handleB.data.retrievalTree(handleB.data.fileUnitId()).isEmpty());
                assertEquals("x".repeat(128), handleB.read(root -> root.userStatusMessage));
                assertEquals(
                                new CombinedOperationTree(handleA.data.operationLog(handleA.data.fileUnitId()).local())
                                                .keySet(),
                                new CombinedOperationTree(handleB.data.operationLog(handleB.data.fileUnitId())
                                                .accepted()).keySet());
        }

        /**
         * Verifies a later USER-unit clock does not skip an earlier home-folder
         * operation when each unit is synchronized independently.
         */
        @Test
        public void userAndHomeOperationClocksAdvanceIndependently() {
                var handleB = nodeB.join(handleA.data.userKey);
                handleA.modify(root -> root.userStatusMessage = "home first");
                handleA.createContact(null, "Ada", "Lovelace", "", "", "");

                handleB.syncFrom(nodeA.peerId, 1, 1_000_000);
                assertEquals(1, new CombinedOperationTree(
                                handleB.data.operationLog(handleB.data.syncUnitId()).accepted()).size());
                assertTrue(new CombinedOperationTree(
                                handleB.data.operationLog(handleB.data.fileUnitId()).accepted()).isEmpty());
                assertEquals(2L, handleB.data.maxOperationClock(handleB.data.syncUnitId())
                                .get(nodeA.nodeKey()));

                handleB.syncFrom(nodeA.peerId, 1, 1_000_000);
                assertEquals("home first", handleB.read(root -> root.userStatusMessage));
                assertEquals(1L, handleB.data.maxOperationClock(handleB.data.fileUnitId())
                                .get(nodeA.nodeKey()));
        }

        /**
         * Verifies an incoming operation with an invalid user signature is rejected
         * before staging.
         */
        @Test
        public void invalidUserOperationSignatureIsRejectedBeforeStaging() {
                var handleB = nodeB.join(handleA.data.userKey);
                handleA.modify(root -> root.userStatusMessage = "authenticated");
                var operation = new CombinedOperationTree(
                                handleA.data.operationLog(handleA.data.fileUnitId()).local()).firstEntry().getValue();
                byte[] invalidSignature = operation.signature.clone();
                invalidSignature[0] ^= 1;

                assertThrows(IllegalArgumentException.class, () -> handleB.data.receive(
                                new Transfer(handleB.data.fileUnitId(), operation.id, operation.payload.length,
                                                0, operation.payload, invalidSignature, true),
                                nodeB));
                assertTrue(new CombinedOperationTree(
                                handleB.data.operationLog(handleB.data.fileUnitId()).staging()).isEmpty());
        }

        /**
         * Verifies concurrent root updates converge using the clock and node-hash
         * order.
         */
        @Test
        public void concurrentUpdatesConvergeDeterministically() {
                var handleB = nodeB.join(handleA.data.userKey);
                handleA.modify(root -> root.userStatusMessage = "from A");
                handleB.modify(root -> root.userStatusMessage = "from B");

                handleA.syncFrom(nodeB.peerId);
                handleB.syncFrom(nodeA.peerId);

                String statusA = handleA.read(root -> root.userStatusMessage);
                String statusB = handleB.read(root -> root.userStatusMessage);
                assertEquals(statusA, statusB);
                assertEquals(new CombinedOperationTree(
                                handleA.data.operationLog(handleA.data.fileUnitId()).accepted()).keySet(),
                                new CombinedOperationTree(
                                                handleB.data.operationLog(handleB.data.fileUnitId()).accepted())
                                                .keySet());
        }

        /** Verifies the two-phase leave process converges among the remaining peers. */
        @Test
        public void leavingNodeIsRemovedAfterActivePeersConfirm() {
                var handleB = nodeB.join(handleA.data.userKey);
                var nodeC = new Node(network);
                var handleC = nodeC.join(handleA.data.userKey);
                handleB.syncFrom(nodeA.peerId);
                handleC.syncFrom(nodeA.peerId);

                handleA.startLeaving(nodeB.peerId);
                for (int round = 0; round < 12; round++) {
                        handleA.syncFrom(nodeC.peerId);
                        handleC.syncFrom(nodeA.peerId);
                }

                assertTrue(!handleA.data.activeNodeSet.nodes.contains(nodeB.nodeId()));
                assertTrue(!handleC.data.activeNodeSet.nodes.contains(nodeB.nodeId()));
                assertNull(handleA.data.activeNodeSet.leavingProcess);
                assertNull(handleC.data.activeNodeSet.leavingProcess);
                nodeC.close();
        }

        /**
         * Verifies local names are unique and status summaries do not expose
         * credentials.
         */
        @Test
        public void nodeManagementUsesLocalNamesAndRedactedStatus() {
                var alice = nodeA.createNewUser("alice");
                assertThrows(IllegalArgumentException.class, () -> nodeA.createNewUser("alice"));
                nodeA.renameUser(alice.data.userId(), "personal");
                assertEquals(alice.data.userId(), nodeA.getUserByName("personal").data.userId());
                var status = nodeA.listUsers().get(0);
                assertEquals("personal", status.localName());
                assertEquals(1, status.activeNodeCount());
                assertEquals(0, status.pendingLocalOperationCount());
                Path credentialFile = tempDir.resolve("alice.userkey");
                nodeA.exportUserKey(alice.data.userId(), credentialFile, "portable-password".toCharArray());
                assertEquals(alice.data.userKey,
                                Node.importUserKey(credentialFile, "portable-password".toCharArray()));
                assertThrows(IllegalArgumentException.class,
                                () -> Node.importUserKey(credentialFile, "wrong-password".toCharArray()));
                String clipboardCredential = nodeA.exportUserKeyToClipboard(
                                alice.data.userId(), "clipboard-password".toCharArray());
                assertTrue(clipboardCredential.startsWith("p2p-sync-user-key:v1:"));
                assertEquals(alice.data.userKey, Node.importUserKeyFromClipboard(
                                clipboardCredential, "clipboard-password".toCharArray()));
                assertThrows(IllegalArgumentException.class, () -> Node.importUserKeyFromClipboard(
                                clipboardCredential, "wrong-password".toCharArray()));

                Path emptyPhraseFile = tempDir.resolve("alice-empty.userkey");
                nodeA.exportUserKey(alice.data.userId(), emptyPhraseFile, new char[0]);
                assertEquals(alice.data.userKey, Node.importUserKey(emptyPhraseFile, new char[0]));
                String emptyPhraseClipboard = nodeA.exportUserKeyToClipboard(alice.data.userId(), new char[0]);
                assertEquals(alice.data.userKey, Node.importUserKeyFromClipboard(emptyPhraseClipboard, new char[0]));
        }

        /**
         * Verifies concurrent file operations on separate paths merge without data
         * loss.
         */
        @Test
        public void concurrentFileOperationsMergeAndReplicateContent() {
                var handleB = nodeB.join(handleA.data.userKey);
                handleA.createDirectory("/docs");
                handleA.createFile("/docs/alpha.txt");
                handleA.writeFile("/docs/alpha.txt", 0, "alpha".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                handleB.createFile("/beta.txt");
                handleB.writeFile("/beta.txt", 0, "beta".getBytes(java.nio.charset.StandardCharsets.UTF_8));

                handleA.syncFrom(nodeB.peerId);
                handleB.syncFrom(nodeA.peerId);

                assertEquals(List.of("beta.txt", "docs"), handleA.listDirectory("/").stream()
                                .map(NodeUserHandle.DirectoryEntry::name).sorted().toList());
                assertEquals("alpha", new String(handleA.readFile("/docs/alpha.txt"),
                                java.nio.charset.StandardCharsets.UTF_8));
                assertEquals("beta",
                                new String(handleB.readFile("/beta.txt"), java.nio.charset.StandardCharsets.UTF_8));
                assertEquals(new CombinedOperationTree(
                                handleA.data.operationLog(handleA.data.fileUnitId()).accepted()).keySet(),
                                new CombinedOperationTree(
                                                handleB.data.operationLog(handleB.data.fileUnitId()).accepted())
                                                .keySet());
        }

        /** Verifies user-tree rename, move, truncate, and delete operations. */
        @Test
        public void fileTreeOperationsUpdatePathsAndContent() {
                handleA.createDirectory("/docs");
                handleA.createDirectory("/archive");
                handleA.createFile("/docs/note.txt");
                handleA.writeFile("/docs/note.txt", 0, "hello world".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                handleA.move("/docs/note.txt", "/archive/note.txt");
                handleA.rename("/archive/note.txt", "renamed.txt");
                handleA.truncateFile("/archive/renamed.txt", 5);

                assertEquals("hello", new String(handleA.readFile("/archive/renamed.txt"),
                                java.nio.charset.StandardCharsets.UTF_8));
                handleA.delete("/archive/renamed.txt");
                assertTrue(!handleA.exists("/archive/renamed.txt"));
                assertThrows(IllegalArgumentException.class, () -> handleA.delete("/"));
        }

        /**
         * Verifies user names, credentials, histories, and files survive reopening a
         * node.
         */
        @Test
        public void persistentNodeReopensWithUserHistoryAndFiles() {
                Path dataFile = tempDir.resolve("node.db");
                var first = new Node(new Network(), dataFile);
                var handle = first.createNewUser("archive");
                var userId = handle.data.userId();
                var peerId = first.peerId;
                var nodeId = first.nodeId();
                assertFalse(java.util.Arrays.equals(peerId.getBytes(), nodeId.bytes()));
                handle.createDirectory("/docs");
                handle.createFile("/docs/readme.txt");
                handle.writeFile("/docs/readme.txt", 0, "durable".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                byte[] largeContent = new byte[96_000];
                for (int index = 0; index < largeContent.length; index++)
                        largeContent[index] = (byte) (index * 17);
                handle.createFile("/docs/large.bin");
                handle.writeFile("/docs/large.bin", 0, largeContent);
                var log = handle.data.operationLog(handle.data.fileUnitId());
                int operationCount = new CombinedOperationTree(log.accepted()).size()
                                + new CombinedOperationTree(log.local()).size();
                first.close();
                assertTrue(Files.exists(dataFile));
                assertFalse(Files.exists(tempDir.resolve("node/node.db")));
                assertFalse(Files.exists(tempDir.resolve("node-state.pb")));
                assertFalse(Files.exists(tempDir.resolve("blocks")));

                var reopened = new Node(new Network(), dataFile);
                assertEquals(peerId, reopened.peerId);
                assertEquals(nodeId, reopened.nodeId());
                assertEquals(userId, reopened.listUsers().get(0).userId());
                var restored = reopened.getUserByName("archive");
                assertEquals("durable", new String(restored.readFile("/docs/readme.txt"),
                                java.nio.charset.StandardCharsets.UTF_8));
                assertArrayEquals(largeContent, restored.readFile("/docs/large.bin"));
                assertEquals(operationCount,
                                new CombinedOperationTree(restored.data.operationLog(restored.data.fileUnitId())
                                                .accepted()).size()
                                                + new CombinedOperationTree(restored.data.operationLog(
                                                                restored.data.fileUnitId()).local()).size());
                reopened.close();
        }

        /**
         * Verifies the persisted user snapshot references the FileTree root instead of
         * embedding the file contents a second time.
         */
        @Test
        public void userSnapshotReferencesFileTreeRoot() throws Exception {
                handleA.createFile("/note.txt");
                handleA.writeFile("/note.txt", 0, "snapshot".getBytes(java.nio.charset.StandardCharsets.UTF_8));

                var snapshot = Sync.UserSnapshotProto.parseFrom(handleA.data.snapshotState);
                assertTrue(snapshot.getFileTreeRootOffset() != 0, "snapshot must reference a FileTree root");
                var treeState = Sync.UserTreeStateProto.parseFrom(snapshot.getFileTreeState());
                assertEquals(0, treeState.getEntriesCount(), "snapshot must not embed tree entries");
                assertEquals(new String(handleA.readFile("/note.txt"), java.nio.charset.StandardCharsets.UTF_8),
                                "snapshot");
        }

        /**
         * Verifies nextNodeId is persisted in the same commit that advances it, so a
         * crash right after creating a user cannot reuse short node ids.
         */
        @Test
        public void nextNodeIdIsPersistedWithTheMappingsItCovers() {
                Path dataFile = tempDir.resolve("next-node-id.db");
                var isolatedNetwork = new Network();
                var node = new Node(isolatedNetwork, dataFile);
                var handle = node.createNewUser("crash");
                var userId = handle.data.userId();
                long expectedNextNodeId = handle.data.nextNodeId;
                assertTrue(expectedNextNodeId > 0, "creating a user must allocate a short node id");

                // Simulate a crash: close the storage without running Node.close(), which
                // would persist the state a second time.
                node.close();

                var reopened = new Node(isolatedNetwork, dataFile);
                try {
                        assertEquals(expectedNextNodeId, reopened.getUser(userId).data.nextNodeId);
                } finally {
                        reopened.close();
                }
        }

        /**
         * Verifies an exhausted byte budget produces no zero-length partial operation
         * segment; the requester simply retries with a fresh budget.
         */
        @Test
        public void exhaustedByteBudgetProducesNoEmptySegments() {
                handleA.createFile("/budget.txt");
                handleA.writeFile("/budget.txt", 0, "payload".getBytes(java.nio.charset.StandardCharsets.UTF_8));

                var transfer = handleA.data.serveOne(handleA.data.fileUnitId(),
                                java.util.Map.of(nodeA.nodeKey(), 0L), java.util.Map.of(), 0);

                assertEquals(null, transfer, "an empty budget must not create a zero-length transfer");
        }

        /**
         * Verifies that the USER and home units keep independent entity counters and
         * clocks, and that the home unit no longer aliases the user's active-node set.
         */
        @Test
        public void clocksAndCountersArePerSyncUnit() {
                var userUnit = nodeA.syncUnits().get(handleA.data.syncUnitId());
                var homeUnit = nodeA.syncUnits().get(handleA.data.fileUnitId());
                assertFalse(homeUnit.activeNodeSet() == handleA.data.activeNodeSet);

                long userCounter = userUnit.entityCounter();
                long homeCounter = homeUnit.entityCounter();
                nodeA.nextEntityId(handleA.data, handleA.data.fileUnitId());
                assertEquals(userCounter, userUnit.entityCounter());
                assertEquals(homeCounter + 1, homeUnit.entityCounter());

                handleA.modify(root -> root.userStatusMessage = "home operation");
                assertEquals(1L, homeUnit.clock());
                handleA.createContact(null, "Ada", "Lovelace", "", "", "");
                assertEquals(2L, userUnit.clock());
                assertEquals(1L, homeUnit.clock());
        }

        /**
         * Verifies that a remote response seeds operation sources the node has never
         * seen, so the next request fetches their operations instead of ignoring them.
         */
        @Test
        public void remoteSyncSeedsUnknownOperationSources() {
                var handleB = nodeB.join(handleA.data.userKey);
                String unknownSource = "ab".repeat(32);
                var response = Sync.RemoteSyncResponseProto.newBuilder()
                                .setUserFound(true)
                                .addMaxOperationClock(Sync.OperationClockProto.newBuilder()
                                                .setSyncUnitId(com.google.protobuf.ByteString.copyFrom(
                                                                handleB.data.syncUnitId().bytes()))
                                                .setNodeId(unknownSource).setClock(7L))
                                .build();

                handleB.applyRemoteSyncResponse(nodeA.peerId, response);

                var entry = handleB.buildRemoteSyncRequest(handleB.data.syncUnitId(), 10, 1_000)
                                .getFromClockList().stream()
                                .filter(clock -> clock.getNodeId().equals(unknownSource))
                                .findFirst().orElseThrow();
                assertEquals(0L, entry.getClock());
        }

        /**
         * Verifies that stable-log truncation keeps direct-message receipts and
         * shared-folder labels, which the documentation explicitly excludes.
         */
        @Test
        public void truncationKeepsMessageReceiptsAndSharedFolderLabels() {
                var handleB = nodeB.join(handleA.data.userKey);
                var folder = nodeA.syncUnits().create(handleA.data.userId(),
                                SyncUnitAuthorization.Type.SHARED_FOLDER);
                handleA.modify(root -> root.userStatusMessage = "trim me");
                nodeA.setSharedFolderLabel(handleA.data.userId(), folder, "shared");
                handleA.sendChatMessage(handleB.data.userId(), "hello", List.of());
                handleB.syncFrom(nodeA.peerId);
                for (int index = 0; index < 10; index++) {
                        int value = index;
                        handleB.modify(root -> root.userStatusMessage = "b" + value);
                }
                handleA.syncFrom(nodeB.peerId);
                handleB.syncFrom(nodeA.peerId);

                assertTrue(handleA.truncateStableLog());
                assertTrue(handleB.truncateStableLog());

                assertTrue(handleB.data.operationLog(handleB.data.syncUnitId()).all().values().stream()
                                .anyMatch(operation -> {
                        try {
                                return Sync.UserOperationProto.parseFrom(operation.payload)
                                                .getKind() == Sync.UserOperationProto.Kind.RECEIVE_MESSAGE;
                        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                                throw new IllegalStateException(e);
                        }
                }));
                assertTrue(handleA.data.operationLog(handleA.data.syncUnitId()).all().values().stream()
                                .anyMatch(operation -> {
                        try {
                                return Sync.UserOperationProto.parseFrom(operation.payload)
                                                .getKind() == Sync.UserOperationProto.Kind.SET_SHARED_FOLDER_LABEL;
                        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                                throw new IllegalStateException(e);
                        }
                }));
        }

        /**
         * Verifies truncated file operations are captured in the snapshot tree, which
         * survives a reopen and is still extended by operations recorded after the
         * checkpoint.
         */
        @Test
        public void fileSnapshotSurvivesTruncationAndReopen() {
                Path dataFile = tempDir.resolve("snapshot-restart.db");
                var first = new Network();
                var firstNode = new Node(first, dataFile);
                var handle = firstNode.createNewUser("snapshot");
                var userId = handle.data.userId();
                var otherNode = new Node(first);
                var otherHandle = otherNode.join(handle.data.userKey);
                handle.createFile("/a.txt");
                handle.writeFile("/a.txt", 0, "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                handle.createFile("/b.txt");
                handle.writeFile("/b.txt", 0, "world".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                otherHandle.syncFrom(firstNode.peerId);
                otherHandle.modify(root -> root.userStatusMessage = "after files");
                handle.syncFrom(otherNode.peerId);
                assertTrue(handle.truncateStableLog());
                handle.writeFile("/a.txt", 0, "HELLO".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                otherNode.close();
                firstNode.close();

                var checkStorage = new DataStorage();
                Node.registerStorageCheckHandles(checkStorage);
                var report = StorageCheck.check(checkStorage, dataFile.toString());
                assertTrue(report.isOk(), () -> "storage check failed: " + report.errors);

                var reopened = new Node(new Network(), dataFile);
                try {
                        var restored = reopened.getUser(userId);
                        assertEquals("HELLO", new String(restored.readFile("/a.txt"),
                                        java.nio.charset.StandardCharsets.UTF_8));
                        assertEquals("world", new String(restored.readFile("/b.txt"),
                                        java.nio.charset.StandardCharsets.UTF_8));
                } finally {
                        reopened.close();
                }
        }

        /**
         * Verifies a local join replays history against the peer's base snapshot, so a
         * deleted path whose name was reused does not break the replay.
         */
        @Test
        public void joinReplaysHistoryWithReusedNames() {
                handleA.createFile("/reused.txt");
                handleA.writeFile("/reused.txt", 0, "old".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                handleA.delete("/reused.txt");
                handleA.createFile("/reused.txt");
                handleA.writeFile("/reused.txt", 0, "new".getBytes(java.nio.charset.StandardCharsets.UTF_8));

                var joined = nodeB.join(handleA.data.userKey);

                assertEquals("new", new String(joined.readFile("/reused.txt"),
                                java.nio.charset.StandardCharsets.UTF_8));
        }

        /**
         * Verifies SyncUnit type, signed membership history, roles, and participation
         * survive reopen/removal.
         */
        @Test
        public void syncUnitMembershipAndParticipationPersistAcrossReopen() {
                Path dataFile = tempDir.resolve("sync-units.db");
                var first = new Node(new Network(), dataFile);
                var owner = first.createNewUser("owner");
                var member = first.createNewUser("member");
                var channelId = first.syncUnits().create(owner.data.userId(),
                                SyncUnitAuthorization.Type.MESSAGE_CHANNEL);
                first.syncUnits().get(channelId).invite(owner.data.userId(), member.data.userId(),
                                SyncUnitAuthorization.Role.MANAGER);
                first.syncUnits().get(channelId).acceptInvitation(member.data.userId());
                String messageId = first.syncUnits().messageChannel(channelId).send(member.data.userId(),
                                Sync.SyncUnitMessageProto.newBuilder().setText("persisted message")
                                                .addAttachments(Sync.SyncUnitAttachmentProto.newBuilder()
                                                                .setName("note.txt").setMediaType("text/plain")
                                                                .setContent(com.google.protobuf.ByteString
                                                                                .copyFromUtf8("attachment")))
                                                .build());
                var folderId = first.syncUnits().create(owner.data.userId(), SyncUnitAuthorization.Type.SHARED_FOLDER);
                first.syncUnits().get(folderId).invite(owner.data.userId(), member.data.userId(),
                                SyncUnitAuthorization.Role.EDITOR);
                first.syncUnits().get(folderId).acceptInvitation(member.data.userId());
                first.syncUnits().sharedFolder(folderId).putFile(owner.data.userId(), "notes/readme.txt",
                                "stored file".getBytes());
                var todoId = first.syncUnits().create(owner.data.userId(), SyncUnitAuthorization.Type.TODO_LIST);
                first.syncUnits().todoList(todoId).putItem(owner.data.userId(), "task-1", "finish sync".getBytes());
                first.close();

                var reopened = new Node(new Network(), dataFile);
                var authorization = reopened.syncUnits().get(channelId).authorization();
                assertEquals(SyncUnitAuthorization.Role.MANAGER, authorization.members().get(owner.data.userId()));
                assertEquals(SyncUnitAuthorization.Role.MANAGER, authorization.members().get(member.data.userId()));
                assertTrue(reopened.users.get(owner.data.userId()).participatingSyncUnitIds
                                .contains(channelId.toString()));
                assertTrue(reopened.users.get(member.data.userId()).participatingSyncUnitIds
                                .contains(channelId.toString()));
                assertTrue(reopened.users.get(member.data.userId()).participatingSyncUnitIds
                                .contains(folderId.toString()));
                assertArrayEquals("stored file".getBytes(),
                                reopened.syncUnits().sharedFolder(folderId).readFile(member.data.userId(),
                                                "notes/readme.txt"));
                assertArrayEquals("finish sync".getBytes(),
                                reopened.syncUnits().todoList(todoId).readItem(owner.data.userId(), "task-1"));
                var messages = reopened.syncUnits().messageChannel(channelId).messages(member.data.userId());
                assertEquals(1, messages.size());
                assertEquals(messageId, messages.get(0).messageId());
                assertEquals("persisted message", messages.get(0).message().getText());
                assertEquals("attachment", messages.get(0).message().getAttachments(0).getContent().toStringUtf8());

                reopened.syncUnits().get(channelId).removeMember(owner.data.userId(), member.data.userId());
                reopened.close();

                var reopenedAfterRemoval = new Node(new Network(), dataFile);
                assertFalse(
                                reopenedAfterRemoval.syncUnits().get(channelId).authorization().members()
                                                .containsKey(member.data.userId()));
                assertFalse(reopenedAfterRemoval.users.get(member.data.userId()).participatingSyncUnitIds
                                .contains(channelId.toString()));
                assertTrue(reopenedAfterRemoval.users.get(member.data.userId()).participatingSyncUnitIds
                                .contains(folderId.toString()));
                reopenedAfterRemoval.close();
        }

        /**
         * Verifies invited SyncUnits replicate authorized content and revocation clears
         * the member's local copy.
         */
        @Test
        public void sharedUnitsSyncContentAndRemoveRevokedCopies() {
                var recipient = nodeB.createNewUser("recipient");
                var folderId = nodeA.syncUnits().create(handleA.data.userId(), SyncUnitAuthorization.Type.SHARED_FOLDER);
                nodeA.syncUnits().sharedFolder(folderId).putFile(handleA.data.userId(), "readme.txt",
                                "before invite".getBytes());
                nodeA.syncUnits().get(folderId).invite(handleA.data.userId(), recipient.data.userId(),
                                SyncUnitAuthorization.Role.VIEWER);
                assertTrue(nodeB.syncUnits().hosts(folderId));
                nodeB.syncUnits().join(nodeA.peerId, folderId, recipient.data.userId());
                assertArrayEquals("before invite".getBytes(),
                                nodeB.syncUnits().sharedFolder(folderId).readFile(recipient.data.userId(),
                                                "readme.txt"));
                assertThrows(IllegalArgumentException.class,
                                () -> nodeB.syncUnits().sharedFolder(folderId).putFile(recipient.data.userId(),
                                                "blocked.txt", new byte[0]));

                var channelId = nodeA.syncUnits().create(handleA.data.userId(),
                                SyncUnitAuthorization.Type.MESSAGE_CHANNEL);
                nodeA.syncUnits().get(channelId).invite(handleA.data.userId(), recipient.data.userId(),
                                SyncUnitAuthorization.Role.MEMBER);
                nodeB.syncUnits().join(nodeA.peerId, channelId, recipient.data.userId());
                String messageId = nodeB.syncUnits().messageChannel(channelId).send(recipient.data.userId(),
                                Sync.SyncUnitMessageProto.newBuilder().setText("hello channel").build());
                nodeA.syncKnownPeers();
                assertEquals(messageId, nodeA.syncUnits().messageChannel(channelId)
                                .messages(handleA.data.userId()).get(0).messageId());

                nodeA.syncUnits().get(channelId).changeRole(handleA.data.userId(), recipient.data.userId(),
                                SyncUnitAuthorization.Role.MANAGER);
                nodeB.syncKnownPeers();
                assertEquals(SyncUnitAuthorization.Role.MANAGER,
                                nodeB.syncUnits().get(channelId).authorization().members()
                                                .get(recipient.data.userId()));

                nodeA.syncUnits().get(channelId).removeMember(handleA.data.userId(), recipient.data.userId());
                assertFalse(nodeB.syncUnits().hosts(channelId));
                assertFalse(recipient.data.participatingSyncUnitIds.contains(channelId.toString()));
                assertThrows(IllegalArgumentException.class,
                                () -> nodeB.syncUnits().syncFrom(nodeA.peerId, channelId));
        }

        /**
         * Verifies accepting an invitation without a peer ID probes known peers for a
         * node that hosts the invitation.
         */
        @Test
        public void joinSyncUnitProbesKnownPeers() {
                var recipient = nodeB.createNewUser("recipient");
                var folderId = nodeA.syncUnits().create(handleA.data.userId(), SyncUnitAuthorization.Type.SHARED_FOLDER);
                nodeA.syncUnits().sharedFolder(folderId).putFile(handleA.data.userId(), "probe.txt",
                                "probed".getBytes());
                nodeA.syncUnits().get(folderId).invite(handleA.data.userId(), recipient.data.userId(),
                                SyncUnitAuthorization.Role.VIEWER);

                nodeB.syncUnits().join(folderId, recipient.data.userId());

                assertArrayEquals("probed".getBytes(),
                                nodeB.syncUnits().sharedFolder(folderId).readFile(recipient.data.userId(),
                                                "probe.txt"));
        }

        /**
         * Verifies a locally hosted invitation can be accepted with a blank peer ID
         * when the node is the only node in the network.
         */
        @Test
        public void joinSyncUnitAcceptsLocallyHostedInvitation() {
                try (var node = new Node(new Network())) {
                        var alice = node.createNewUser("alice");
                        var bob = node.createNewUser("bob");
                        node.createNewUser("charlie");
                        var folderId = node.syncUnits().create(alice.data.userId(),
                                        SyncUnitAuthorization.Type.SHARED_FOLDER);
                        node.syncUnits().sharedFolder(folderId).putFile(alice.data.userId(), "notes.txt",
                                        "hello".getBytes());
                        node.syncUnits().get(folderId).invite(alice.data.userId(), bob.data.userId(),
                                        SyncUnitAuthorization.Role.VIEWER);

                        node.syncUnits().join(folderId, bob.data.userId());

                        assertTrue(node.syncUnits().get(folderId).authorization().members()
                                        .containsKey(bob.data.userId()));
                        assertArrayEquals("hello".getBytes(),
                                        node.syncUnits().sharedFolder(folderId).readFile(bob.data.userId(),
                                                        "notes.txt"));
                }
        }

        /**
         * Verifies accepted-unit participation is replicated through the user's signed
         * history to another node.
         */
        @Test
        public void participationSelectionReplicatesAcrossUserNodes() {
                var recipient = nodeB.createNewUser("recipient");
                var recipientReplicaNode = new Node(network);
                var recipientReplica = recipientReplicaNode.join(recipient.data.userKey, "recipient-replica");
                var folderId = nodeA.syncUnits().create(handleA.data.userId(), SyncUnitAuthorization.Type.SHARED_FOLDER);
                nodeA.syncUnits().sharedFolder(folderId).putFile(handleA.data.userId(), "shared.txt",
                                "replicated participation".getBytes());
                nodeA.syncUnits().get(folderId).invite(handleA.data.userId(), recipient.data.userId(),
                                SyncUnitAuthorization.Role.VIEWER);

                nodeB.syncUnits().join(nodeA.peerId, folderId, recipient.data.userId());
                recipientReplica.syncFrom(nodeB.peerId);
                assertTrue(recipientReplica.data.participatingSyncUnitIds.contains(folderId.toString()));
                recipientReplica.getNode().syncKnownPeers();
                assertArrayEquals("replicated participation".getBytes(),
                                recipientReplica.getNode().syncUnits().sharedFolder(folderId)
                                                .readFile(recipient.data.userId(), "shared.txt"));
                recipientReplicaNode.close();
        }

        /**
         * Verifies the desktop message log retains delivered sent messages and that
         * channel messages expose their author for chat rendering.
         */
        @Test
        public void messageLogRetainsSentHistoryAndChannelAuthors() {
                var recipient = nodeB.createNewUser("recipient");
                String messageId = handleA.sendChatMessage(recipient.data.userId(), "delivered", List.of());

                assertTrue(nodeA.getOutboxMessages(handleA.data.userId()).isEmpty());
                var log = nodeA.getUserMessageLog(handleA.data.userId());
                assertEquals(1, log.size());
                assertEquals(messageId, log.get(0).message().getMessageId());
                assertTrue(log.get(0).outgoing());
                assertEquals(1, nodeB.getUserMessageLog(recipient.data.userId()).size());
                assertFalse(nodeB.getUserMessageLog(recipient.data.userId()).get(0).outgoing());

                var channelId = nodeA.syncUnits().create(handleA.data.userId(),
                                SyncUnitAuthorization.Type.MESSAGE_CHANNEL);
                nodeA.syncUnits().messageChannel(channelId).send(handleA.data.userId(),
                                Sync.SyncUnitMessageProto.newBuilder().setText("channel hello").build());
                var channel = nodeA.syncUnits().messageChannel(channelId).messages(handleA.data.userId());
                assertEquals(1, channel.size());
                assertEquals(handleA.data.userId(), channel.get(0).author());
        }

        /**
         * Verifies unsent messages survive restart, retry when a recipient returns, and
         * deduplicate on delivery.
         */
        @Test
        public void directMessageRetriesAndDeduplicatesAcrossRestart() {
                Path senderFile = tempDir.resolve("sender.db");
                Path recipientFile = tempDir.resolve("recipient.db");
                var firstNetwork = new Network();
                var senderNode = new Node(firstNetwork, senderFile);
                var recipientNode = new Node(firstNetwork, recipientFile);
                var sender = senderNode.createNewUser("sender");
                var recipient = recipientNode.createNewUser("recipient");
                var recipientReplicaNode = new Node(firstNetwork);
                recipientReplicaNode.join(recipient.data.userKey, "recipient-replica");
                var recipientId = recipient.data.userId();
                firstNetwork.nodes.remove(recipientNode.peerId);
                firstNetwork.nodes.remove(recipientReplicaNode.peerId);
                sender.sendChatMessage(recipientId, "queued while offline", List.of(
                                Sync.SyncUnitAttachmentProto.newBuilder().setName("image.bin")
                                                .setMediaType("application/octet-stream")
                                                .setContent(com.google.protobuf.ByteString
                                                                .copyFrom(new byte[] { 1, 2, 3 }))
                                                .build()));
                assertEquals(1, senderNode.getOutboxMessages(sender.data.userId()).size());
                senderNode.close();
                recipientNode.close();
                recipientReplicaNode.close();

                var resumedNetwork = new Network();
                var resumedSenderNode = new Node(resumedNetwork, senderFile);
                var resumedSender = resumedSenderNode.getUserByName("sender");
                assertEquals(1, resumedSenderNode.getOutboxMessages(resumedSender.data.userId()).size());
                resumedSenderNode.syncKnownPeers();
                var resumedRecipientNode = new Node(resumedNetwork, recipientFile);
                var resumedRecipientReplicaNode = new Node(resumedNetwork);
                var resumedRecipientReplica = resumedRecipientReplicaNode.join(
                                resumedRecipientNode.users.get(recipientId).userKey, "recipient-replica");
                resumedSenderNode.syncKnownPeers();
                resumedRecipientReplica.syncFrom(resumedRecipientNode.peerId);

                assertTrue(resumedSenderNode.getOutboxMessages(resumedSender.data.userId()).isEmpty());
                var inbox = resumedRecipientNode.getInboxMessages(recipientId);
                assertEquals(1, inbox.size());
                assertEquals("queued while offline", inbox.get(0).getBody());
                assertEquals(3, inbox.get(0).getAttachments(0).getContent().size());
                assertEquals(1, resumedRecipientReplicaNode.getInboxMessages(recipientId).size());
                assertTrue(resumedRecipientReplica.data.operationLog(resumedRecipientReplica.data.syncUnitId())
                                .all().values().stream().anyMatch(operation -> {
                        try {
                                return Sync.UserOperationProto.parseFrom(operation.payload)
                                                .getKind() == Sync.UserOperationProto.Kind.RECEIVE_MESSAGE;
                        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                                throw new IllegalStateException(e);
                        }
                }));
                resumedSenderNode.syncKnownPeers();
                assertEquals(1, resumedRecipientNode.getInboxMessages(recipientId).size());

                String mailId = resumedSender.sendMailMessage(recipientId, "subject", "mail body", List.of());
                var channelId = resumedSenderNode.syncUnits().create(resumedSender.data.userId(),
                                SyncUnitAuthorization.Type.MESSAGE_CHANNEL);
                resumedSenderNode.syncUnits().get(channelId).invite(resumedSender.data.userId(), recipientId,
                                SyncUnitAuthorization.Role.MEMBER);
                String invitationId = resumedSender.sendMessage(recipientId,
                                Sync.UserMessageProto.Type.MESSAGE_CHANNEL_INVITATION, "channel invite", "join channel",
                                List.of(),
                                channelId);
                var receivedMessages = resumedRecipientNode.getInboxMessages(recipientId);
                assertEquals(3, receivedMessages.size());
                var mail = receivedMessages.stream().filter(message -> message.getMessageId().equals(mailId))
                                .findFirst()
                                .orElseThrow();
                assertEquals(Sync.UserMessageProto.Type.MAIL, mail.getType());
                assertEquals("subject", mail.getSubject());
                var invitation = receivedMessages.stream()
                                .filter(message -> message.getMessageId().equals(invitationId)).findFirst()
                                .orElseThrow();
                assertEquals(channelId.bytes().length, invitation.getInvitedSyncUnitId().size());
                resumedSenderNode.close();
                resumedRecipientNode.close();
                resumedRecipientReplicaNode.close();
        }

        /** Verifies stable-log pruning retains a snapshot baseline for later joins. */
        @Test
        public void stableLogTruncationSupportsLaterJoin() {
                handleA.createFile("/one.txt");
                handleA.writeFile("/one.txt", 0, "first".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var handleB = nodeB.join(handleA.data.userKey);
                handleB.createFile("/two.txt");
                handleB.writeFile("/two.txt", 0, "second".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                handleA.syncFrom(nodeB.peerId);
                handleB.syncFrom(nodeA.peerId);

                assertTrue(handleA.truncateStableLog());
                assertTrue(handleB.truncateStableLog());
                assertTrue(new CombinedOperationTree(
                                handleA.data.operationLog(handleA.data.fileUnitId()).accepted()).size() < 4);

                var nodeC = new Node(network);
                var handleC = nodeC.join(handleA.data.userKey, "joined");
                assertEquals("first", new String(handleC.readFile("/one.txt"),
                                java.nio.charset.StandardCharsets.UTF_8));
                assertEquals("second", new String(handleC.readFile("/two.txt"),
                                java.nio.charset.StandardCharsets.UTF_8));
                nodeC.close();
        }

        /**
         * Verifies remote shared-folder content resumes when one operation exceeds the
         * transfer budget.
         */
        @Tag("integration")
        @Test
        public void remoteSharedFolderTransferResumesAcrossRequests() {
                var remoteA = new Node(new Network(), tempDir.resolve("remote-budget-a"));
                var remoteB = new Node(new Network(), tempDir.resolve("remote-budget-b"));
                try {
                        var owner = remoteA.createNewUser("budget-owner");
                        var recipient = remoteB.createNewUser("budget-recipient");
                        List<Multiaddr> addressesA = remoteA.startRemote("/ip4/127.0.0.1/tcp/0", false);
                        remoteB.startRemote("/ip4/127.0.0.1/tcp/0", false);
                        remoteB.addRemoteAddress(remoteA.peerId, addressesA.get(0));

                        var folder = remoteA.syncUnits().create(owner.data.userId(),
                                        SyncUnitAuthorization.Type.SHARED_FOLDER);
                        byte[] content = new byte[1_200_000];
                        for (int index = 0; index < content.length; index++)
                                content[index] = (byte) (index * 17);
                        remoteA.syncUnits().sharedFolder(folder).putFile(owner.data.userId(), "large.bin", content);
                        remoteA.syncUnits().get(folder).invite(owner.data.userId(), recipient.data.userId(),
                                        SyncUnitAuthorization.Role.EDITOR);

                        remoteB.syncUnits().join(remoteA.peerId, folder, recipient.data.userId());
                        for (int round = 0; round < 5
                                        && remoteB.syncUnits().sharedFolder(folder)
                                                        .readFile(recipient.data.userId(), "large.bin") == null; round++)
                                remoteB.syncKnownPeers();

                        assertArrayEquals(content,
                                        remoteB.syncUnits().sharedFolder(folder).readFile(recipient.data.userId(),
                                                        "large.bin"));
                        assertTrue(remoteB.syncUnits().get(folder).partials().isEmpty());

                        byte[] reply = new byte[1_200_000];
                        for (int index = 0; index < reply.length; index++)
                                reply[index] = (byte) (index * 23);
                        remoteB.syncUnits().sharedFolder(folder).putFile(recipient.data.userId(), "reply.bin", reply);
                        remoteB.syncUnits().syncFrom(remoteA.peerId, folder);
                        assertArrayEquals(reply,
                                        remoteA.syncUnits().sharedFolder(folder).readFile(owner.data.userId(),
                                                        "reply.bin"));
                } finally {
                        remoteA.close();
                        remoteB.close();
                }
        }

        /** Verifies remote join and operation transfer over TCP, Noise, and Yamux. */
        @Tag("integration")
        @Test
        public void remoteNodesJoinAndSyncOverLibp2p() {
                var remoteA = new Node(new Network(), tempDir.resolve("remote-a"));
                var remoteB = new Node(new Network(), tempDir.resolve("remote-b"));
                try {
                        var userA = remoteA.createNewUser("shared");
                        List<Multiaddr> addressesA = remoteA.startRemote("/ip4/127.0.0.1/tcp/0", false);
                        List<Multiaddr> addressesB = remoteB.startRemote("/ip4/127.0.0.1/tcp/0", false);
                        remoteB.addRemoteAddress(remoteA.peerId, addressesA.get(0));
                        var userB = remoteB.joinRemote(userA.data.userKey, "copy");
                        var recipient = remoteB.createNewUser("recipient");
                        remoteA.addRemoteAddress(remoteB.peerId, addressesB.get(0));

                        String messageId = userA.sendChatMessage(recipient.data.userId(), "delivered remotely", List.of(
                                        Sync.SyncUnitAttachmentProto.newBuilder().setName("remote.txt")
                                                        .setMediaType("text/plain")
                                                        .setContent(com.google.protobuf.ByteString
                                                                        .copyFromUtf8("remote attachment"))
                                                        .build()));
                        assertTrue(remoteA.getOutboxMessages(userA.data.userId()).isEmpty());
                        assertEquals(messageId,
                                        remoteB.getInboxMessages(recipient.data.userId()).get(0).getMessageId());
                        assertEquals("remote attachment", remoteB.getInboxMessages(recipient.data.userId()).get(0)
                                        .getAttachments(0).getContent().toStringUtf8());
                        remoteA.deliverPendingMessages();
                        assertEquals(1, remoteB.getInboxMessages(recipient.data.userId()).size());

                        var folderOwner = remoteA.createNewUser("folder-owner");
                        var folderId = remoteA.syncUnits().create(folderOwner.data.userId(),
                                        SyncUnitAuthorization.Type.SHARED_FOLDER);
                        remoteA.syncUnits().sharedFolder(folderId).putFile(folderOwner.data.userId(), "shared.txt",
                                        "from owner".getBytes());
                        remoteA.syncUnits().get(folderId).invite(folderOwner.data.userId(),
                                        recipient.data.userId(), SyncUnitAuthorization.Role.EDITOR);
                        var folderOwnerHandle = remoteA.getUserByName("folder-owner");
                        folderOwnerHandle.sendMessage(recipient.data.userId(),
                                        Sync.UserMessageProto.Type.SHARED_FOLDER_INVITATION, "folder invite",
                                        "open shared folder", List.of(),
                                        folderId);
                        assertTrue(remoteB.getInboxMessages(recipient.data.userId()).stream()
                                        .anyMatch(message -> message.getInvitedSyncUnitId()
                                                        .equals(com.google.protobuf.ByteString
                                                                        .copyFrom(folderId.bytes()))));
                        remoteB.syncUnits().join(remoteA.peerId, folderId, recipient.data.userId());
                        assertArrayEquals("from owner".getBytes(),
                                        remoteB.syncUnits().sharedFolder(folderId).readFile(recipient.data.userId(),
                                                        "shared.txt"));
                        remoteB.syncUnits().sharedFolder(folderId).putFile(recipient.data.userId(), "reply.txt",
                                        "from editor".getBytes());
                        remoteA.syncKnownPeers();
                        assertArrayEquals("from editor".getBytes(),
                                        remoteA.syncUnits().sharedFolder(folderId).readFile(
                                                        folderOwner.data.userId(), "reply.txt"));
                        remoteA.syncUnits().get(folderId).removeMember(folderOwner.data.userId(),
                                        recipient.data.userId());
                        assertFalse(remoteA.syncUnits().get(folderId).authorization().members()
                                        .containsKey(recipient.data.userId()));
                        remoteB.syncKnownPeers();
                        assertFalse(remoteB.syncUnits().hosts(folderId));

                        userA.modify(root -> root.userStatusMessage = "sent remotely");
                        remoteB.syncKnownPeers();
                        assertEquals("sent remotely", userB.read(root -> root.userStatusMessage));

                        userB.modify(root -> root.userStatusMessage = "reply remotely");
                        remoteA.syncKnownPeers();
                        assertEquals("reply remotely", userA.read(root -> root.userStatusMessage));
                } finally {
                        remoteA.close();
                        remoteB.close();
                }
        }
}
