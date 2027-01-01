package com.github.ruediste.p2psync.folder;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.proto.SharedFolder.FileMoveOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderOperationProto;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/**
 * Tests changing a shared folder on several devices of a profile, and merging the
 * operations. There is no network: they are transferred directly between the
 * sync units.
 */
class SharedFolderMergeTest {
    @TempDir
    Path tempDir;

    private final List<Replica> replicas = new ArrayList<>();
    private ProfileId alice;
    private byte[] aliceAccessKey;
    private FullGuid folder;

    /** A device of alice. */
    private final class Replica {
        final String path;
        Device device = new Device();
        SharedFolderSyncUnit.OperationMerger merger;

        Replica(String name) {
            path = tempDir.resolve(name + ".db").toString();
            device.start(path);
            if (replicas.isEmpty()) {
                alice = device.createProfile("Alice");
                aliceAccessKey = device.exportAccessKey(alice);
                folder = TestSharedFolders.create(device, alice, "folder");
            } else {
                var source = replicas.getFirst();
                TestDevices.importAndJoin(device, aliceAccessKey, source.device);
                join(source);
            }
            replicas.add(this);
        }

        private void join(Replica source) {
            device.modify(() -> device.joinFolder(folder));
            source.device.modify(() -> source.unit().addParticipant(unit().participantId, "device", alice, 1));
            assertTrue(device.modify(() -> TestSyncUnits.transferSnapshot(source.unit(), unit())));
            sync(source);
            device.modify(() -> unit().completeJoining());
        }

        SharedFolderSyncUnit unit() {
            return (SharedFolderSyncUnit) device.findAnyUnit(folder);
        }

        void restart() {
            device.close();
            merger = null;
            device = new Device();
            device.start(path);
        }

        void retrieve(Replica source, int limit) {
            device.modify(() -> source.device.read(() -> TestSyncUnits.transfer(source.unit(), unit(), limit)));
        }

        void merge() {
            merger = null;
            device.modify(() -> TestSyncUnits.merge(unit()));
        }

        void mergeNext(int maxOperations) {
            if (merger == null)
                merger = unit().startMerge();
            if (!device.modify(() -> merger.next(maxOperations)))
                merger = null;
        }

        void sync(Replica source) {
            retrieve(source, Integer.MAX_VALUE);
            merge();
        }

        FullGuid directory(FullGuid parent, String name) {
            return device.modify(() -> unit().files.createDirectory(alice, parent, name));
        }

        FullGuid file(FullGuid parent, String name, String content) {
            return device.modify(() -> TestSharedFolders.createFile(unit(), alice, parent, name, content.getBytes()));
        }

        void write(FullGuid file, Long truncateTo, long offset, String data) {
            device.modify(() -> TestSharedFolders.write(unit(), alice, file, truncateTo,
                    List.of(new FileRange(offset, data.length())), data.getBytes()));
        }

        void move(FullGuid id, FullGuid parent, String name) {
            device.modify(() -> unit().files.move(alice, id, parent, name));
        }

        void delete(FullGuid id) {
            device.modify(() -> unit().files.delete(alice, id));
        }

        SharedFolderEntry get(FullGuid id) {
            return device.read(() -> unit().files.get(id));
        }

        String content(FullGuid file) {
            return device.read(() -> new String(unit().files.read(file, 0, 1000)));
        }

        List<String> names(FullGuid directory) {
            return device.read(() -> unit().files.list(directory, -1, 1000).stream().map(SharedFolderEntry::name)
                    .toList());
        }

        String state() {
            return device.read(() -> TestSharedFolders.describe(unit()));
        }
    }

    @AfterEach
    void checkStorage() {
        for (Replica replica : replicas) {
            assertNull(replica.device.haltedBy());
            replica.device.close();
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, replica.path);
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    /** Exchanges all operations, in both directions. All must have the same state. */
    private void syncAll() {
        for (Replica target : replicas) {
            for (Replica source : replicas)
                target.sync(source);
        }
        for (Replica target : replicas) {
            for (Replica source : replicas)
                target.sync(source);
        }
        for (Replica replica : replicas)
            assertEquals(replicas.getFirst().state(), replica.state());
    }

    private static <T> T pick(Random random, List<T> list) {
        return list.get(random.nextInt(list.size()));
    }

    /** Performs a random change as a profile would do, which can be impossible. */
    private void change(Replica replica, Random random, List<FullGuid> ids) {
        var unit = replica.unit();
        var existing = replica.device.read(() -> ids.stream().map(unit.files::get).filter(Objects::nonNull).toList());
        var directories = new ArrayList<FullGuid>(
                existing.stream().filter(SharedFolderEntry::directory).map(SharedFolderEntry::id).toList());
        directories.add(SharedFolderStore.ROOT);
        var files = existing.stream().filter(entry -> !entry.directory()).toList();
        String name = "name" + random.nextInt(8) + (random.nextBoolean() ? ".txt" : "");
        byte[] data = new byte[random.nextInt(8) == 0 ? random.nextInt(3_000_000) : random.nextInt(8000)];
        random.nextBytes(data);
        switch (random.nextInt(10)) {
            case 0 -> ids.add(replica.directory(pick(random, directories), name));
            case 1, 2 -> ids.add(replica.device
                    .modify(() -> TestSharedFolders.createFile(unit, alice, pick(random, directories), name, data)));
            case 3, 4, 5 -> {
                if (files.isEmpty())
                    return;
                var file = pick(random, files);
                var ranges = new ArrayList<FileRange>();
                for (int position = 0; position < data.length;) {
                    int length = 1 + random.nextInt(data.length - position);
                    ranges.add(new FileRange(random.nextInt((int) file.size() + 10_000), length));
                    position += length;
                }
                Long truncate = random.nextBoolean() ? null : random.nextLong(file.size() + 10_000);
                replica.device.modify(() -> TestSharedFolders.write(unit, alice, file.id(), truncate, ranges, data));
            }
            case 6, 7 -> {
                if (!existing.isEmpty())
                    try {
                        replica.move(pick(random, existing).id(), pick(random, directories), name);
                    } catch (IllegalArgumentException e) {
                        // into itself
                    }
            }
            case 8 -> {
                if (existing.size() > 5)
                    replica.delete(pick(random, existing).id());
            }
            default -> {
                if (random.nextInt(3) > 0 && !existing.isEmpty())
                    replica.device.modify(() -> unit.files.modify(alice, pick(random, existing).id(),
                            random.nextBoolean() ? null : random.nextLong(1000),
                            random.nextBoolean() ? null : random.nextBoolean()));
                else if (replica.device.read(unit::needsAcknowledgment))
                    replica.device.modify(() -> unit.acknowledge(1));
            }
        }
    }

    /**
     * Three devices make random changes, exchange some of the operations, merge them
     * partially, remove old ones, and restart. In the end, all have to show the same
     * files. The same applies to further devices, which join using the snapshot of
     * each of them, and to one of them after a restart.
     */
    @Tag("integration")
    @ParameterizedTest
    @ValueSource(longs = { 1, 2, 3 })
    void randomConcurrentChangesConverge(long seed) {
        var random = new Random(seed);
        for (String name : List.of("a", "b", "c"))
            new Replica(name);
        syncAll();
        var ids = new ArrayList<FullGuid>();
        for (int i = 0; i < 500; i++) {
            Replica replica = pick(random, replicas);
            switch (random.nextInt(20)) {
                case 0, 1 -> replica.retrieve(pick(random, replicas), 1 + random.nextInt(60));
                case 2 -> replica.mergeNext(1 + random.nextInt(50));
                case 3 -> replica.merge();
                case 4 -> replica.device.modify(() -> replica.unit().truncate(1 + random.nextInt(50)));
                case 5 -> {
                    if (random.nextInt(4) == 0)
                        replica.restart();
                }
                default -> change(replica, random, ids);
            }
        }
        syncAll();
        String expected = replicas.getFirst().state();
        assertTrue(expected.lines().count() > 10, expected);
        for (Replica source : List.copyOf(replicas)) {
            var joined = new Replica("joined" + replicas.size());
            assertEquals(expected, joined.state());
            joined.restart();
            assertEquals(expected, joined.state());
            source.sync(joined);
        }
    }

    /**
     * Two devices create entries with the same name. Both are kept, the later one has
     * a number. It gets its own name back once the other one is renamed.
     */
    @Test
    void sameName() {
        var a = new Replica("a");
        var b = new Replica("b");
        var first = a.file(SharedFolderStore.ROOT, "file.txt", "a");
        b.directory(SharedFolderStore.ROOT, "other");
        var second = b.file(SharedFolderStore.ROOT, "file.txt", "b");
        syncAll();
        assertEquals(Set.of("file.txt", "file (2).txt", "other"), Set.copyOf(a.names(SharedFolderStore.ROOT)));
        assertEquals("file.txt", a.get(first).name());
        assertEquals("file (2).txt", a.get(second).name());
        assertEquals(second, a.device.read(() -> a.unit().files.lookup(SharedFolderStore.ROOT, "file (2).txt")).id());
        a.move(first, SharedFolderStore.ROOT, "renamed");
        syncAll();
        assertEquals("file.txt", b.get(second).name());
    }

    /**
     * Two devices move two directories into each other. Only the first move has an
     * effect, so there is no cycle.
     */
    @Test
    void cycles() {
        var a = new Replica("a");
        var x = a.directory(SharedFolderStore.ROOT, "x");
        var y = a.directory(SharedFolderStore.ROOT, "y");
        var b = new Replica("b");
        a.move(x, y, "x");
        b.move(y, x, "y");
        syncAll();
        assertEquals(1, a.names(SharedFolderStore.ROOT).size());
        boolean firstWins = a.get(x).parent().equals(y);
        assertEquals(SharedFolderStore.ROOT, a.get(firstWins ? y : x).parent());
        assertEquals(firstWins ? y : x, a.get(firstWins ? x : y).parent());
        assertThrows(IllegalArgumentException.class, () -> a.move(firstWins ? y : x, firstWins ? x : y, "z"));
    }

    /**
     * A device deletes a directory. Another one concurrently changes a file in it,
     * adds one, and moves one out of it and another one into it. Whatever is in the
     * directory when it is deleted is lost, and entries cannot be moved into a
     * deleted directory.
     */
    @Test
    void deletions() {
        var a = new Replica("a");
        var directory = a.directory(SharedFolderStore.ROOT, "directory");
        var changed = a.file(directory, "changed", "1");
        var outside = a.file(SharedFolderStore.ROOT, "outside", "2");
        var b = new Replica("b");
        a.delete(directory);
        // later than the deletion
        for (int i = 0; i < 5; i++)
            b.file(SharedFolderStore.ROOT, "other" + i, "");
        b.write(changed, null, 0, "changed");
        var added = b.file(directory, "added", "3");
        b.move(outside, directory, "outside");
        syncAll();
        for (var id : List.of(directory, changed, added))
            assertNull(a.get(id));
        assertEquals("outside", a.get(outside).name());
        assertEquals("2", a.content(outside));
        assertThrows(NoSuchElementException.class, () -> b.delete(changed));
        assertThrows(NoSuchElementException.class, () -> b.directory(directory, "x"));
    }

    /**
     * Two devices write to the same file. Different ranges are both kept. A later
     * write of the whole file replaces the earlier one. The ranges of a single
     * operation are applied in order.
     */
    @Test
    void concurrentWrites() {
        var a = new Replica("a");
        var file = a.file(SharedFolderStore.ROOT, "file", "0123456789");
        var b = new Replica("b");
        a.write(file, null, 1, "AA");
        b.write(file, null, 7, "BB");
        syncAll();
        assertEquals("0AA3456BB9", a.content(file));

        a.write(file, 0L, 0, "earlier version");
        b.directory(SharedFolderStore.ROOT, "so the clock is higher");
        b.write(file, 0L, 0, "later");
        syncAll();
        assertEquals("later", a.content(file));

        a.device.modify(() -> TestSharedFolders.write(a.unit(), alice, file, null,
                List.of(new FileRange(0, 4), new FileRange(2, 3)), "abcdefg".getBytes()));
        syncAll();
        assertEquals("abefg", b.content(file));
    }

    /** The size of all blocks with data. Restarts the device. */
    private long dataSize(Replica replica) {
        replica.device.close();
        var storage = new DataStorage();
        TestDevices.registerRoots(storage);
        var report = StorageCheck.check(storage, replica.path);
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        replica.restart();
        return report.stats.get(Area.DATA).allocatedBlocks() * storage.blockSize(Area.DATA);
    }

    /**
     * Creates and overwrites a large file, and transfers it to another device. The
     * number of blocks in use shows that the content is stored only once, although
     * it is part of the operation, the state and the collected data.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void contentIsStoredOnce() {
        int size = 30_000_000;
        byte[] content = new byte[size];
        new Random(1).nextBytes(content);
        var a = new Replica("a");
        var file = a.device.modify(
                () -> TestSharedFolders.createFile(a.unit(), alice, SharedFolderStore.ROOT, "large", content));
        assertEquals(1, dataSize(a) / (double) size, 0.1);
        var b = new Replica("b");
        assertArrayEquals(content, b.device.read(() -> b.unit().files.read(file, 0, size)));
        assertEquals(1, dataSize(b) / (double) size, 0.1);
        a.device.modify(() -> TestSharedFolders.write(a.unit(), alice, file, 0L, List.of(new FileRange(0, size)),
                content));
        // the previous content is still part of an operation
        assertEquals(2, dataSize(a) / (double) size, 0.1);
        syncAll();
    }

    /**
     * Applies operations which other devices could have authored, but which are not
     * possible or malformed. They have no effect, and the device keeps working. Those
     * whose data does not match are already refused when receiving them.
     */
    @Test
    void invalidOperationsAreIgnored() {
        var a = new Replica("a");
        var directory = a.directory(SharedFolderStore.ROOT, "directory");
        var file = a.file(directory, "file", "content");
        String before = a.state();
        var missing = new FullGuid(directory.participantId(), 999);
        var data = DataPart.of(new byte[10]);
        var malformed = SharedFolderOperationProto.newBuilder().setMove(FileMoveOperationProto.newBuilder()
                .setName("x"))
                .build();
        a.device.modify(() -> {
            long counter = 1000;
            for (var operation : List.of(
                    SharedFolderOperationProto.getDefaultInstance(), malformed,
                    SharedFolderOperations.create(missing, file, "x", false, false, 1, null, null),
                    SharedFolderOperations.create(missing, missing, "x", false, false, 1, null, null),
                    SharedFolderOperations.create(missing, SharedFolderStore.ROOT, "a/b", false, false, 1, null, null),
                    SharedFolderOperations.create(file, SharedFolderStore.ROOT, "x", false, false, 1, null, null),
                    SharedFolderOperations.create(SharedFolderStore.ROOT, SharedFolderStore.ROOT, "x", true, false, 1,
                            null, null),
                    SharedFolderOperations.write(directory, 5L, List.of(), null, 1),
                    SharedFolderOperations.write(missing, 5L, List.of(), null, 1),
                    SharedFolderOperations.modify(missing, 1L, true),
                    SharedFolderOperations.move(file, directory, "..", 1),
                    SharedFolderOperations.move(directory, directory, "x", 1),
                    SharedFolderOperations.delete(SharedFolderStore.ROOT, 1),
                    SharedFolderOperations.delete(missing, 1)))
                TestSyncUnits.apply(a.unit(), new TimestampP2P(counter++, missing.participantId()), operation);
        });
        assertEquals(before, a.state());

        for (var operation : List.of(
                SharedFolderOperations.create(missing, SharedFolderStore.ROOT, "x", true, false, 1, null, data),
                SharedFolderOperations.write(file, null, List.of(new FileRange(0, 10)), null, 1),
                SharedFolderOperations.write(file, null, List.of(), data, 1),
                SharedFolderOperations.write(file, null, List.of(new FileRange(0, 9)), data, 1),
                SharedFolderOperations.write(file, null, List.of(new FileRange(-1, 10)), data, 1),
                SharedFolderOperations.write(file, null, List.of(new FileRange(0, 11), new FileRange(0, -1)), data, 1),
                SharedFolderOperations.write(file, null, List.of(new FileRange(Long.MAX_VALUE, 10)), data, 1),
                SharedFolderOperations.write(file, -1L, List.of(), null, 1)))
            assertThrows(IllegalArgumentException.class, () -> SharedFolderOperations.dataParts(operation));
    }

    /**
     * Three profiles use each of the devices. They change their roles, two of them are
     * removed and return, and create directories, whenever this is possible according to the
     * state of the device. The operations are only exchanged partially, so many of
     * them turn out to be without the necessary role after merging. Verifies that
     * the files, members and profiles of the devices are the same on all devices in the
     * end, that a manager is left, and that a further device joining gets them too.
     */
    @Tag("integration")
    @ParameterizedTest
    @ValueSource(longs = { 1, 2, 3 })
    void randomMemberChangesConverge(long seed) {
        var random = new Random(seed);
        for (String name : List.of("a", "b", "c"))
            new Replica(name);
        syncAll();
        var first = replicas.getFirst().device;
        var profiles = new ArrayList<ProfileId>(List.of(alice));
        for (String name : List.of("Bob", "Carol")) {
            var profile = first.createProfile(name);
            profiles.add(profile);
            for (Replica replica : replicas) {
                if (replica.device != first)
                    TestDevices.importAndJoin(replica.device, first.exportAccessKey(profile), first);
                replica.device.modify(() -> replica.device.profileSyncUnit(profile).folders.set(folder, "folder"));
            }
        }
        int refused = 0;
        for (int i = 0; i < 600; i++) {
            Replica replica = pick(random, replicas);
            var unit = replica.unit();
            ProfileId profile = pick(random, profiles);
            ProfileId member = pick(random, profiles);
            String name = "name" + i;
            try {
                switch (random.nextInt(12)) {
                    case 0, 1 -> replica.retrieve(pick(random, replicas), 1 + random.nextInt(20));
                    case 2 -> replica.merge();
                    case 3 -> replica.device.modify(() -> unit.truncate(1 + random.nextInt(20)));
                    case 4, 5, 6 -> replica.device.modify(
                            () -> unit.setMember(profile, member, pick(random, List.of(SharedUnitRole.values()))));
                    case 7 -> {
                        // otherwise, devices could be left without profiles. These are not
                        // synchronized anymore, which is not checked when transferring the
                        // operations directly
                        if (!member.equals(alice))
                            replica.device.modify(() -> unit.removeMember(profile, member));
                    }
                    case 8 -> replica.device.modify(() -> {
                        if (unit.members.role(profile) != null
                                && !unit.participantProfiles(unit.participantId).contains(profile))
                            unit.addParticipantProfile(profile);
                    });
                    case 9 -> replica.device.modify(() -> {
                        if (unit.needsAcknowledgment())
                            unit.acknowledge(1);
                    });
                    default -> replica.device.modify(
                            () -> unit.files.createDirectory(profile, SharedFolderStore.ROOT, name));
                }
            } catch (IllegalArgumentException | IllegalStateException e) {
                refused++; // not allowed for the profile
            }
        }
        syncAll();
        assertTrue(refused > 0 && refused < 400, "refused: " + refused);
        String expected = replicas.getFirst().state();
        assertTrue(expected.contains(SharedUnitRole.MANAGER.toString()), expected);
        for (Replica replica : replicas) {
            for (Replica other : replicas)
                assertEquals(replicas.getFirst().unit().participantProfiles(other.unit().participantId),
                        replica.unit().participantProfiles(other.unit().participantId));
        }
        assertEquals(expected, new Replica("joined").state());
    }

    /**
     * A profile which is not a member of the folder changes it, on the same device. The
     * device refuses it. If such an operation is received from another device, it has no
     * effect.
     */
    @Test
    void onlyMembersCanWrite() {
        var a = new Replica("a");
        var bob = a.device.createProfile("Bob");
        assertThrows(IllegalStateException.class,
                () -> a.device.modify(() -> a.unit().files.createDirectory(bob, SharedFolderStore.ROOT, "x")));
        a.device.modify(() -> a.unit().record(SharedFolderOperations.create(a.unit().nextGuid(), SharedFolderStore.ROOT,
                "x", true, false, 1, null, null), bob, null));
        assertEquals(List.of(), a.names(SharedFolderStore.ROOT));
        var b = new Replica("b");
        assertEquals(a.state(), b.state());
        assertEquals(SharedUnitRole.MANAGER, b.unit().members.role(alice));
    }

    /**
     * Collects data for a change, and restarts the device before the change was
     * recorded. The data is removed.
     */
    @Test
    void pendingDataIsDiscarded() {
        var a = new Replica("a");
        long key = a.device.modify(() -> TestSharedFolders.pending(a.unit(), new byte[1000]));
        assertEquals(1000, a.device.read(() -> a.unit().readPending(key, 0, 2000)).length);
        a.restart();
        assertThrows(NoSuchElementException.class, () -> a.device.read(() -> a.unit().readPending(key, 0, 2000)));
    }
}
