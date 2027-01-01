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

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.folder.FileRange;
import com.github.ruediste.p2psync.folder.SharedFolderStore;
import com.github.ruediste.p2psync.folder.SharedFolderSyncUnit;
import com.github.ruediste.p2psync.folder.TestSharedFolders;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotChunkProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotIdProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.google.protobuf.ByteString;

/** Tests synchronizing shared folders over the network. */
class SharedFolderSyncTest {
    @TempDir
    Path tempDir;

    private final Map<String, Device> devices = new HashMap<>();
    private ProfileId alice;
    private FullGuid folder;

    @AfterEach
    void tearDown() {
        for (Device device : devices.values())
            device.close();
        for (String name : devices.keySet()) {
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, file(name));
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private String file(String name) {
        return tempDir.resolve(name + ".db").toString();
    }

    private Device start(String name) {
        Device previous = devices.get(name);
        if (previous != null)
            previous.close();
        Device device = new Device();
        devices.put(name, device);
        device.start(file(name));
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    private Device startFirst() {
        Device device = start("a");
        alice = device.createProfile("Alice");
        folder = TestSharedFolders.create(device, alice, "folder");
        return device;
    }

    /** Starts a device which has the profile already, but not the folder. */
    private Device startSecond(Device first) {
        Device device = start("b");
        device.importAccessKey(first.exportAccessKey(alice));
        assertTrue(retrieve(device, first, () -> false));
        assertEquals("folder", device.read(() -> device.profileSyncUnit(alice).folders.get(folder)).label());
        device.modify(() -> device.joinFolder(folder));
        return device;
    }

    private static Connection connect(Device device, Device peer) {
        device.network().peerFound(peer.network().self());
        return device.network().connect(peer.network().self().getPeerId());
    }

    private static boolean retrieve(Device target, Device source, RetrievalObserver observer) {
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
    private OperationBasedSyncUnit<?> baseUnit(Device device) {
        return device.read(() -> device.findAnyUnit(folder));
    }

    private SharedFolderSyncUnit unit(Device device) {
        return (SharedFolderSyncUnit) device.read(() -> device.findAnyUnit(folder));
    }

    /** {@code null} if the folder is not available, unlike {@link #unit}. */
    private SharedFolderSyncUnit findFolder(Device device) {
        return device.read(() -> device.findFolder(folder));
    }

    private FullGuid createFile(Device device, String name, byte[] content) {
        return device.modify(() -> TestSharedFolders.createFile(unit(device), alice, SharedFolderStore.ROOT, name,
                content));
    }

    private static byte[] random(int size) {
        byte[] result = new byte[size];
        new Random(size).nextBytes(result);
        return result;
    }

    private void createContact(Device device, String name) {
        device.modify(() -> device.profileSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private String describe(Device device) {
        return device.read(() -> TestSharedFolders.describe(unit(device)));
    }

    /**
     * A device joins a folder with a large file and one with a hole. The transfer is
     * interrupted several times, with a restart in between. Verifies that the
     * operation adding a contact in the meantime arrives anyway, that the transfer
     * continues where it stopped, and that both devices have the same files.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void joiningIsInterrupted() {
        Device a = startFirst();
        createFile(a, "large", random(12_000_000));
        var sparse = createFile(a, "sparse", random(100_000));
        a.modify(() -> {
            TestSharedFolders.write(unit(a), alice, sparse, 1L << 40, List.of(new FileRange(1L << 30, 5)), random(5));
            // files which are read completely when comparing them
            TestSharedFolders.write(unit(a), alice, sparse, 5_000_000L, List.of(), new byte[0]);
        });
        a.modify(() -> unit(a).acknowledge(1));
        Device b = startSecond(a);
        long previous = -1;
        int interruptions = 0;
        while (unit(b).isJoining()) {
            createContact(a, "contact" + interruptions);
            Device target = b;
            try {
                retrieve(target, a, yieldAfter(3_000_000));
            } catch (SyncService.TransferYieldedException e) {
                interruptions++;
                assertEquals(interruptions, target.read(() -> target.profileSyncUnit(alice).contacts.list()).size());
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
        assertNotNull(findFolder(b));
    }

    /**
     * Adds a large file to a folder both devices have. The transfer of the operation
     * is interrupted for a change of the profile, and completed with the next one.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void largeOperationIsInterrupted() {
        Device a = startFirst();
        Device b = startSecond(a);
        assertTrue(retrieve(b, a, () -> false));
        assertNotNull(findFolder(b));
        createFile(a, "large", random(10_000_000));
        createContact(a, "contact");
        assertThrows(SyncService.TransferYieldedException.class, () -> retrieve(b, a, yieldAfter(3_000_000)));
        assertEquals(1, b.read(() -> b.profileSyncUnit(alice).contacts.list()).size());
        assertEquals(0, b.read(() -> unit(b).files.list(SharedFolderStore.ROOT, -1, 10)).size());
        var received = b.read(() -> unit(b).incompleteOperations());
        assertTrue(received.values().iterator().next().getOffset() >= 3_000_000);
        assertTrue(retrieve(b, a, () -> false));
        assertEquals(describe(a), describe(b));

        // back to the first device
        createFile(b, "small", random(100));
        assertTrue(retrieve(a, b, () -> false));
        assertEquals(describe(b), describe(a));
    }

    /**
     * Leaves out, repeats, or changes parts of the snapshot of a folder. Verifies
     * that the checks notice it, apart from missing or changed content, and that
     * no exception is thrown which would halt the device.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void damagedSnapshotsAreNoticed() throws Exception {
        Device a = startFirst();
        a.modify(() -> {
            var directory = unit(a).files.createDirectory(alice, SharedFolderStore.ROOT, "directory");
            TestSharedFolders.createFile(unit(a), alice, directory, "file", random(100_000));
            TestSharedFolders.createFile(unit(a), alice, directory, "file", random(10));
        });
        Device b = startSecond(a);
        var chunks = new ArrayList<SnapshotChunkProto>();
        var clocks = new HashMap<ParticipantId, Long>();
        a.modify(() -> unit(a).addParticipant(unit(b).participantId, "b", alice, 1));
        a.read(() -> {
            try (var reader = baseUnit(a).openBaseSnapshot()) {
                clocks.putAll(reader.clocks);
                for (var chunk = reader.next(null); chunk != null; chunk = reader
                        .next(SnapshotReader.positionAfter(chunk)))
                    chunks.add(chunk);
            }
            return null;
        });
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
            assertNull(b.haltedBy());
        }
        // all but the root directory, the members and the content
        assertTrue(noticed >= chunks.size() - 6, noticed + " of " + chunks.size());
        assertTrue(retrieve(b, a, () -> false));
        assertEquals(describe(a), describe(b));
    }

    /** Whether a device would accept a snapshot consisting of the chunks. */
    private boolean isAccepted(Device device, List<SnapshotChunkProto> chunks, Map<ParticipantId, Long> clocks) {
        return device.modify(() -> {
            var unit = baseUnit(device);
            unit.startSnapshot(SnapshotIdProto.getDefaultInstance(), 1, JoinSupplierProto.getDefaultInstance());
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
     * A device leaves a folder. Its files are only removed once the other device has
     * received the last change.
     */
    @Test
    void leavingRemovesTheFolder() throws Exception {
        Device a = startFirst();
        Device b = startSecond(a);
        assertTrue(retrieve(b, a, () -> false));
        createFile(b, "last", random(10));
        b.folders.setOnlySelected(true);
        b.folders.select(folder, false);
        assertNull(findFolder(b));
        assertNotNull(unit(b));
        assertTrue(retrieve(a, b, () -> false));
        for (int i = 0; i < 100 && b.read(() -> b.findAnyUnit(folder)) != null; i++) {
            var clocks = a.read(() -> unit(a).receivedClocks());
            b.network().sync.removeAfterLeaving(UnitChangedProto.newBuilder().setUnitId(folder.toProto())
                    .addAllClocks(AuthorClocksHelper.toProto(clocks)).build());
        }
        assertNull(unit(b));
        assertEquals(1, a.read(() -> unit(a).files.list(SharedFolderStore.ROOT, -1, 10)).size());
        assertEquals(1, a.read(() -> unit(a).participantStore.active()).size());
    }
}
