package com.github.ruediste.p2psync.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;
import com.github.ruediste.p2psync.syncunit.sharedfolder.SharedFolderUnit;

class SharedFolderContentTest {
    @TempDir
    Path tempDir;

    /**
     * Verifies shared-folder content is materialized in the FileTree by storing,
     * reading and deleting a nested path without an in-memory map.
     */
    @Test
    void deleteNestedFile() {
        try (var node = new Node(new Node.Network())) {
            var handle = node.createNewUser("alice");
            var userId = handle.data.userId();
            var folder = node.syncUnits().sharedFolder(
                    node.syncUnits().create(userId, SyncUnitAuthorization.Type.SHARED_FOLDER));
            folder.putFile(userId, "notes/todo.txt", "shared todo".getBytes());
            assertArrayEquals("shared todo".getBytes(), folder.readFile(userId, "notes/todo.txt"));
            assertEquals(1, folder.listFiles(userId).size());
            folder.deleteFile(userId, "notes/todo.txt");
            assertEquals(0, folder.listFiles(userId).size());
            assertNull(folder.readFile(userId, "notes/todo.txt"));
        }
    }

    /**
     * Verifies empty shared-folder directories are real FileTree entries: they
     * are visible through stat/list, are deleted explicitly, and survive a
     * restart because the per-unit FileTree root is persisted.
     */
    @Test
    void emptyDirectoriesArePersistentFileTreeEntries() {
        Path dataFile = tempDir.resolve("node.db");
        SyncUnitId folder;
        UserId userId;
        try (var node = new Node(new Node.Network(), dataFile)) {
            var handle = node.createNewUser("alice");
            userId = handle.data.userId();
            folder = node.syncUnits().create(userId, SyncUnitAuthorization.Type.SHARED_FOLDER);
            var shared = node.syncUnits().sharedFolder(folder);
            shared.createDirectory(userId, "docs");
            shared.createDirectory(userId, "docs/empty");

            assertTrue(shared.stat(userId, "docs").directory());
            assertTrue(shared.stat(userId, "docs/empty").directory());
            List<SharedFolderUnit.Entry> rootEntries = shared.listDirectory(userId, "");
            assertEquals(1, rootEntries.size());
            assertEquals("docs", rootEntries.get(0).path());
            List<SharedFolderUnit.Entry> docsEntries = shared.listDirectory(userId, "docs");
            assertEquals(1, docsEntries.size());
            assertEquals("docs/empty", docsEntries.get(0).path());
        }

        try (var node = new Node(new Node.Network(), dataFile)) {
            var shared = node.syncUnits().sharedFolder(folder);
            assertTrue(shared.stat(userId, "docs/empty").directory());
            shared.deleteDirectory(userId, "docs");
            assertNull(shared.stat(userId, "docs"));
        }
    }

    /**
     * Verifies shared-folder directory operations are signed content operations
     * and materialize on the peer's own per-unit FileTree.
     */
    @Test
    void directoryOperationsSyncBetweenNodes() {
        var network = new Node.Network();
        try (var nodeA = new Node(network); var nodeB = new Node(network)) {
            var owner = nodeA.createNewUser("owner");
            var member = nodeB.createNewUser("member");
            var folder = nodeA.syncUnits().create(owner.data.userId(), SyncUnitAuthorization.Type.SHARED_FOLDER);
            nodeA.syncUnits().get(folder).invite(owner.data.userId(), member.data.userId(),
                    SyncUnitAuthorization.Role.EDITOR);
            nodeB.syncUnits().join(nodeA.peerId, folder, member.data.userId());

            nodeA.syncUnits().sharedFolder(folder).createDirectory(owner.data.userId(), "docs/empty");
            nodeB.syncKnownPeers();
            assertTrue(nodeB.syncUnits().sharedFolder(folder).stat(member.data.userId(), "docs/empty").directory());

            nodeB.syncUnits().sharedFolder(folder).deleteDirectory(member.data.userId(), "docs");
            nodeA.syncKnownPeers();
            assertNull(nodeA.syncUnits().sharedFolder(folder).stat(owner.data.userId(), "docs"));
        }
    }

    /**
     * Verifies a shared file larger than one META leaf (many DATA blocks) keeps
     * its operation payload in a block chain, so the value stored in the
     * operation B-tree stays small and the file survives a restart.
     */
    @Test
    void largeSharedFileSurvivesRestart() {
        Path dataFile = tempDir.resolve("node.db");
        byte[] content = new byte[12 * 1024 * 1024];
        for (int index = 0; index < content.length; index++)
            content[index] = (byte) (index * 31);
        SyncUnitId folder;
        UserId userId;
        try (var node = new Node(new Node.Network(), dataFile)) {
            var handle = node.createNewUser("alice");
            userId = handle.data.userId();
            folder = node.syncUnits().create(userId, SyncUnitAuthorization.Type.SHARED_FOLDER);
            node.syncUnits().sharedFolder(folder).putFile(userId, "big.bin", content);
        }

        try (var node = new Node(new Node.Network(), dataFile)) {
            var shared = node.syncUnits().sharedFolder(folder);
            assertNotNull(shared.stat(userId, "big.bin"));
            assertArrayEquals(content, shared.readFile(userId, "big.bin"));
        }
    }
}
