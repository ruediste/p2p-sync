package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.folder.FileRange;
import com.github.ruediste.p2psync.folder.FolderStore;
import com.github.ruediste.p2psync.folder.SharedFolderSyncUnit;
import com.github.ruediste.p2psync.folder.TestFolders;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.node.NetworkConfig;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.TestNodes;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotChunkProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotIdProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.google.protobuf.ByteString;

/** Tests synchronizing shared folders over the network. */
class FolderSyncTest {
    @TempDir
    Path tempDir;

    private final Map<String, Node> nodes = new HashMap<>();
    private UserId alice;
    private FullGuid folder;

    @AfterEach
    void tearDown() {
        for (Node node : nodes.values())
            node.close();
        for (String name : nodes.keySet()) {
            var storage = new DataStorage();
            TestNodes.registerRoots(storage);
            var report = StorageCheck.check(storage, file(name));
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private String file(String name) {
        return tempDir.resolve(name + ".db").toString();
    }

    private Node start(String name) {
        Node previous = nodes.get(name);
        if (previous != null)
            previous.close();
        Node node = new Node();
        nodes.put(name, node);
        node.start(file(name));
        node.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return node;
    }

    private Node startFirst() {
        Node node = start("a");
        alice = node.createUser("Alice");
        folder = TestFolders.create(node, alice, "folder");
        return node;
    }

    /** Starts a node which has the user already, but not the folder. */
    private Node startSecond(Node first) {
        Node node = start("b");
        node.importUserKeyPair(first.exportUserKeyPair(alice));
        assertTrue(retrieve(node, first, () -> false));
        assertEquals("folder", node.read(() -> node.userSyncUnit(alice).folders.get(folder)).label());
        node.modify(() -> node.joinFolder(folder));
        return node;
    }

    private static Connection connect(Node node, Node peer) {
        node.network().peerFound(peer.network().self());
        return node.network().connect(peer.network().self().getPeerId());
    }

    private static boolean retrieve(Node target, Node source, RetrievalObserver observer) {
        return target.network().sync.retrieveAll(connect(target, source), observer);
    }

    /** Has to yield as soon as a part of the data has arrived. */
    private static RetrievalObserver yieldAfter(long limit) {
        return new RetrievalObserver() {
            private long bytes;

            @Override
            public boolean isStopped() {
                return false;
            }

            @Override
            public void received(FullGuid unit, int operations, long received) {
                bytes = received;
            }

            @Override
            public boolean hasToYield() {
                return bytes > limit;
            }
        };
    }

    /** Has package-private methods, which are only accessible in the base class. */
    private OperationBasedSyncUnit<?> baseUnit(Node node) {
        return node.findAnyUnit(folder);
    }

    private SharedFolderSyncUnit unit(Node node) {
        return (SharedFolderSyncUnit) node.findAnyUnit(folder);
    }

    private FullGuid createFile(Node node, String name, byte[] content) {
        return node.modify(() -> TestFolders.createFile(unit(node), alice, FolderStore.ROOT, name, content));
    }

    private static byte[] random(int size) {
        byte[] result = new byte[size];
        new Random(size).nextBytes(result);
        return result;
    }

    private void createContact(Node node, String name) {
        node.modify(() -> node.userSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private String describe(Node node) {
        return node.read(() -> TestFolders.describe(unit(node)));
    }

    /**
     * A node joins a folder with a large file and one with a hole. The transfer is
     * interrupted several times, with a restart in between. Verifies that the
     * operation adding a contact in the meantime arrives anyway, that the transfer
     * continues where it stopped, and that both nodes have the same files.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void joiningIsInterrupted() {
        Node a = startFirst();
        createFile(a, "large", random(12_000_000));
        var sparse = createFile(a, "sparse", random(100_000));
        a.modify(() -> {
            TestFolders.write(unit(a), alice, sparse, 1L << 40, List.of(new FileRange(1L << 30, 5)), random(5));
            // files which are read completely when comparing them
            TestFolders.write(unit(a), alice, sparse, 5_000_000L, List.of(), new byte[0]);
        });
        a.modify(() -> unit(a).acknowledge(1));
        Node b = startSecond(a);
        long previous = -1;
        int interruptions = 0;
        while (unit(b).isJoining()) {
            createContact(a, "contact" + interruptions);
            Node target = b;
            try {
                retrieve(target, a, yieldAfter(3_000_000));
            } catch (SyncService.TransferYieldedException e) {
                interruptions++;
                assertEquals(interruptions, target.read(() -> target.userSyncUnit(alice).contacts.list()).size());
                long size = baseUnit(b).joinState().getPosition().getOffset();
                assertTrue(size != previous);
                previous = size;
            }
            if (interruptions == 2)
                b = start("b");
            assertTrue(interruptions < 10, "no progress");
        }
        assertTrue(interruptions >= 2, interruptions + " interruptions");
        assertEquals(describe(a), describe(b));
        assertNotNull(b.findFolder(folder));
    }

    /**
     * Adds a large file to a folder both nodes have. The transfer of the operation
     * is interrupted for a change of the user, and completed with the next one.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void largeOperationIsInterrupted() {
        Node a = startFirst();
        Node b = startSecond(a);
        assertTrue(retrieve(b, a, () -> false));
        assertNotNull(b.findFolder(folder));
        createFile(a, "large", random(10_000_000));
        createContact(a, "contact");
        assertThrows(SyncService.TransferYieldedException.class, () -> retrieve(b, a, yieldAfter(3_000_000)));
        assertEquals(1, b.read(() -> b.userSyncUnit(alice).contacts.list()).size());
        assertEquals(0, b.read(() -> unit(b).files.list(FolderStore.ROOT, -1, 10)).size());
        var received = b.read(() -> unit(b).incompleteOperations());
        assertTrue(received.values().iterator().next().getOffset() >= 3_000_000);
        assertTrue(retrieve(b, a, () -> false));
        assertEquals(describe(a), describe(b));

        // back to the first node
        createFile(b, "small", random(100));
        assertTrue(retrieve(a, b, () -> false));
        assertEquals(describe(b), describe(a));
    }

    /**
     * Leaves out, repeats, or changes parts of the snapshot of a folder. Verifies
     * that the checks notice it, apart from missing or changed content, and that
     * no exception is thrown which would block the node.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void damagedSnapshotsAreNoticed() throws Exception {
        Node a = startFirst();
        a.modify(() -> {
            var directory = unit(a).files.createDirectory(alice, FolderStore.ROOT, "directory");
            TestFolders.createFile(unit(a), alice, directory, "file", random(100_000));
            TestFolders.createFile(unit(a), alice, directory, "file", random(10));
        });
        Node b = startSecond(a);
        var chunks = new ArrayList<SnapshotChunkProto>();
        var clocks = new HashMap<ParticipantId, Long>();
        a.modify(() -> unit(a).addParticipant(unit(b).participantId, "b", alice));
        try (var reader = baseUnit(a).openBaseSnapshot()) {
            clocks.putAll(reader.clocks);
            for (var chunk = reader.next(null); chunk != null; chunk = reader
                    .next(SnapshotReader.positionAfter(chunk)))
                chunks.add(chunk);
        }
        assertTrue(chunks.size() > 10, chunks.size() + " chunks");
        assertTrue(isAccepted(b, chunks, clocks));
        int noticed = 0;
        for (int i = 0; i < chunks.size(); i++) {
            var without = new ArrayList<>(chunks);
            without.remove(i);
            if (!isAccepted(b, without, clocks))
                noticed++;
            for (String data : List.of("", "x", "garbage which is longer")) {
                var changed = new ArrayList<>(chunks);
                changed.set(i, chunks.get(i).toBuilder().setData(ByteString.copyFromUtf8(data)).build());
                isAccepted(b, changed, clocks); // must not fail
            }
            assertNull(b.blockedBy());
        }
        // all but the root directory, the members and the content
        assertTrue(noticed >= chunks.size() - 6, noticed + " of " + chunks.size());
        assertTrue(retrieve(b, a, () -> false));
        assertEquals(describe(a), describe(b));
    }

    /** Whether a node would accept a snapshot consisting of the chunks. */
    private boolean isAccepted(Node node, List<SnapshotChunkProto> chunks, Map<ParticipantId, Long> clocks) {
        return node.modify(() -> {
            var unit = baseUnit(node);
            unit.startSnapshot(SnapshotIdProto.getDefaultInstance(), JoinSupplierProto.getDefaultInstance());
            try {
                for (var chunk : chunks) {
                    var trees = unit.snapshotTrees();
                    byte[] key = chunk.getKey().toByteArray();
                    var tree = trees.get(chunk.getTree());
                    if (!tree.isValidKey(key) || !tree.canWrite(key, chunk.getPart(), chunk.getOffset(),
                            chunk.getData().toByteArray(), chunk.getLastOfPart()))
                        return false;
                    unit.receiveSnapshot(List.of(chunk));
                }
                for (var check : unit.snapshotChecks(clocks)) {
                    if (!check.next(Integer.MAX_VALUE))
                        return false;
                }
                return true;
            } finally {
                unit.discardJoining();
            }
        });
    }

    /**
     * A node leaves a folder. Its files are only removed once the other node has
     * received the last change.
     */
    @Test
    void leavingRemovesTheFolder() throws Exception {
        Node a = startFirst();
        Node b = startSecond(a);
        assertTrue(retrieve(b, a, () -> false));
        createFile(b, "last", random(10));
        b.folders.setOnlySelected(true);
        b.folders.select(folder, false);
        assertNull(b.findFolder(folder));
        assertNotNull(b.findAnyUnit(folder));
        assertTrue(retrieve(a, b, () -> false));
        for (int i = 0; i < 100 && b.read(() -> b.findAnyUnit(folder)) != null; i++) {
            var clocks = a.read(() -> unit(a).receivedClocks());
            b.network().sync.removeAfterLeaving(UnitChangedProto.newBuilder().setUnitId(folder.toProto())
                    .addAllClocks(AuthorClocksHelper.toProto(clocks)).build());
        }
        assertNull(b.read(() -> b.findAnyUnit(folder)));
        assertEquals(1, a.read(() -> unit(a).files.list(FolderStore.ROOT, -1, 10)).size());
        assertEquals(1, a.read(() -> unit(a).participantStore.active()).size());
    }
}
