package com.github.ruediste.p2psync.photo;

import static com.github.ruediste.p2psync.photo.TestPhotos.hash;
import static com.github.ruediste.p2psync.photo.TestPhotos.isStored;
import static com.github.ruediste.p2psync.photo.TestPhotos.photo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.folder.SharedFolderRole;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Addition;
import com.github.ruediste.p2psync.proto.Photo.PhotoStorageProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderMemberSetOperationProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/**
 * Tests which changes of the members of an album have an effect. There is no network: the
 * operations are transferred directly.
 */
class PhotoAlbumMergeTest {
    @TempDir
    Path tempDir;

    private final List<Replica> replicas = new ArrayList<>();
    private FullGuid album;

    /** A device of a member. */
    private final class Replica {
        final Device device = new Device();
        final String path;
        final ProfileId profile;

        /** Creates the album. */
        Replica(PhotoKeep keep) {
            path = start(keep);
            profile = device.createProfile("Person");
            device.photos.update();
            album = device.albums.create(profile, "Trip");
            replicas.add(this);
        }

        /** Joins the album. */
        Replica(PhotoKeep keep, SharedFolderRole role) {
            path = start(keep);
            profile = device.createProfile("Person");
            setRole(replicas.get(0), profile, role);
            join();
        }

        /** Another device of the same person. */
        Replica(PhotoKeep keep, Replica other) {
            path = start(keep);
            profile = other.profile;
            TestDevices.importAndJoin(device, other.device.exportAccessKey(profile), other.device);
            // what the device keeps is decided by the library
            var library = TestPhotos.unit(device, profile);
            var source = TestPhotos.unit(other.device, profile);
            other.device.modify(() -> source.addParticipant(library.participantId, "device", profile));
            assertTrue(device.modify(() -> other.device.read(() -> TestSyncUnits.transferSnapshot(source, library))));
            device.modify(() -> other.device.read(() -> TestSyncUnits.transfer(source, library, Integer.MAX_VALUE)));
            device.modify(() -> TestSyncUnits.merge(library));
            device.modify(() -> library.completeJoining());
            join();
        }

        private String start(PhotoKeep keep) {
            String result = tempDir.resolve(replicas.size() + ".db").toString();
            device.photoContents.setSource(new TestPhotos.TestSource());
            device.photoContents.setDisk(() -> 100_000_000_000L, () -> 100_000_000_000L);
            device.photos.setDefaultKeep(keep);
            device.start(result);
            return result;
        }

        private void join() {
            device.photos.update();
            var source = replicas.get(0);
            device.modify(() -> {
                if (device.profileSyncUnit(profile).albums.get(album) == null)
                    device.profileSyncUnit(profile).albums.set(album, "Trip");
                device.joinAlbum(album);
            });
            source.device.modify(() -> source.unit().addParticipant(unit().participantId, "device", profile));
            assertTrue(device.modify(() -> source.device.read(() -> TestSyncUnits.transferSnapshot(source.unit(),
                    unit()))));
            sync(source);
            device.modify(() -> unit().completeJoining());
            device.albums.update();
            replicas.add(this);
        }

        PhotoSyncUnit unit() {
            return (PhotoSyncUnit) device.findAnyUnit(album);
        }

        PhotoCollection collection() {
            return PhotoCollection.album(profile, album);
        }

        void sync(Replica source) {
            device.modify(() -> source.device.read(() -> TestSyncUnits.transfer(source.unit(), unit(),
                    Integer.MAX_VALUE)));
            device.modify(() -> TestSyncUnits.merge(unit()));
        }

        /** Without checking whether this is permitted, like a manipulated device. */
        void add(PhotoHash original, long seed, boolean backup) {
            device.modify(() -> unit().add(profile, List.of(new Addition(PhotoReplicas.converted(original, photo(seed)),
                    TestPhotos.jpeg(320, 200, 500, seed), PhotoStorageProto.PHOTO_NOT_STORED)), backup));
        }

        void addFile(long seed) {
            assertEquals(PhotoService.AddResult.ADDED,
                    device.photos.add(collection(), List.of(TestPhotos.file(photo(seed), seed))).get(0));
        }

        void compare() {
            device.photoContents.compare(unit());
        }

        void retrieve() {
            for (var missing : device.photoContents.missing(unit())) {
                for (var source : replicas) {
                    var data = source.device.photoContents.fullFile(missing.fullHash());
                    if (data == null)
                        continue;
                    var writer = device.photoContents.startRetrieval(unit(), missing.fullHash(), missing.size(), () -> {
                    });
                    writer.write(data.read(0, Integer.MAX_VALUE));
                    assertTrue(device.photoContents.completeRetrieval(unit(), missing.fullHash(), writer));
                    device.photoContents.recordHoldings(unit(), List.of(missing.fullHash()));
                    break;
                }
            }
        }

        PhotoEntry entry(PhotoHash original) {
            return device.photos.get(collection(), original);
        }

        boolean holds(PhotoHash fullHash) {
            return device.read(() -> device.photoContentStore().isHeld(album, fullHash, Kind.FULL));
        }

        String state() {
            return device.read(() -> TestPhotos.describe(unit()) + unit().members.profiles().stream().sorted()
                    .map(member -> "\n" + member + " " + unit().members.role(member)).toList());
        }
    }

    private static void setRole(Replica replica, ProfileId member, SharedFolderRole role) {
        replica.device.modify(() -> replica.unit().recordSetMember(replica.profile, SharedFolderMemberSetOperationProto
                .newBuilder().setProfileId(member.toProto()).setRole(role.toProto()).build()));
    }

    private void syncAll() {
        for (int i = 0; i < 2; i++) {
            for (var target : replicas) {
                for (var source : replicas)
                    target.sync(source);
            }
        }
        for (var replica : replicas)
            assertEquals(replicas.get(0).state(), replica.state());
    }

    /** Exchanges the operations and full files, as the application does. */
    private void settle() {
        for (int i = 0; i < 4; i++) {
            syncAll();
            for (var replica : replicas) {
                replica.compare();
                replica.retrieve();
            }
        }
        syncAll();
    }

    @AfterEach
    void checkStorage() {
        for (var replica : replicas) {
            assertNull(replica.device.blockedBy());
            replica.device.close();
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, replica.path);
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    /**
     * The members make random changes, also those they are not permitted to make, while a
     * manager changes their roles. Some of the operations are exchanged in between.
     * Verifies that all devices, also one joining later, finally have the same state.
     */
    @Tag("integration") // takes longer than a second
    @ParameterizedTest
    @ValueSource(longs = { 1, 2, 3 })
    void randomChanges(long seed) {
        var random = new Random(seed);
        new Replica(PhotoKeep.ALL);
        var bob = new Replica(PhotoKeep.NONE, SharedFolderRole.EDITOR);
        new Replica(PhotoKeep.NONE, SharedFolderRole.VIEWER);
        new Replica(PhotoKeep.ALL, bob);
        for (int step = 0; step < 400; step++) {
            var replica = replicas.get(random.nextInt(4));
            var originals = List.of(hash(photo(random.nextInt(6))));
            switch (random.nextInt(12)) {
                case 0, 1, 2 -> replica.add(originals.get(0), 100 + random.nextInt(4), random.nextBoolean());
                case 3 -> replica.device.modify(() -> replica.unit().delete(replica.profile, originals, 1));
                case 4 -> replica.device.modify(() -> replica.unit().restore(replica.profile, originals));
                case 5 -> replica.device.modify(() -> replica.unit().purge(replica.profile, originals));
                case 6 -> setRole(replica, replicas.get(random.nextInt(4)).profile,
                        SharedFolderRole.values()[random.nextInt(3)]);
                case 7 -> replica.device.modify(() -> {
                    if (replica.unit().needsAcknowledgment())
                        replica.unit().acknowledge(1);
                });
                default -> replica.sync(replicas.get(random.nextInt(4)));
            }
        }
        syncAll();
        assertTrue(replicas.get(0).device.photos.timeline(replicas.get(0).collection()).size() > 1);
        new Replica(PhotoKeep.NONE, SharedFolderRole.VIEWER);
        syncAll();
    }

    /** Verifies that the format of all trees of the state is checked when joining. */
    @Test
    void allTreesAreChecked() {
        var alice = new Replica(PhotoKeep.ALL);
        var counts = alice.device.read(() -> TestSyncUnits.treeAndCheckCount(alice.unit()));
        assertEquals(counts.get(0), counts.get(1));
    }

    /**
     * Two editors and a viewer delete, restore and purge the photos of the others, without
     * the application preventing this. Verifies that this has no effect, while the
     * manager can do it, and that everybody only sees the photos which can be restored in
     * the recycle bin.
     */
    @Test
    void onlyOwnPhotosCanBeDeleted() {
        var alice = new Replica(PhotoKeep.ALL);
        var bob = new Replica(PhotoKeep.ALL, SharedFolderRole.EDITOR);
        var carol = new Replica(PhotoKeep.ALL, SharedFolderRole.VIEWER);
        alice.addFile(1);
        bob.addFile(2);
        carol.add(hash(photo(3)), 3, false);
        syncAll();
        assertNull(alice.entry(hash(photo(3))));
        var both = List.of(hash(photo(1)), hash(photo(2)));
        assertFalse(bob.device.photos.mayModify(bob.collection(), both.get(0)));
        assertTrue(bob.device.photos.mayModify(bob.collection(), both.get(1)));

        carol.device.modify(() -> carol.unit().delete(carol.profile, both, 1));
        bob.device.photos.delete(bob.collection(), both);
        syncAll();
        assertNull(alice.entry(both.get(0)).deletedAt());
        assertNotNull(alice.entry(both.get(1)).deletedAt());
        assertEquals(1, bob.device.photos.bin(bob.collection()).size());
        assertEquals(0, carol.device.photos.bin(carol.collection()).size());
        alice.device.photos.restore(alice.collection(), both);
        syncAll();
        assertEquals(2, carol.device.photos.timeline(carol.collection()).size());

        alice.device.photos.delete(alice.collection(), both);
        syncAll();
        bob.device.photos.restore(bob.collection(), both);
        assertNotNull(bob.entry(both.get(0)).deletedAt());
        assertNull(bob.entry(both.get(1)).deletedAt());
        bob.device.photos.purge(bob.collection(), both);
        syncAll();
        assertNotNull(alice.entry(both.get(0)));
        alice.device.photos.purge(alice.collection(), both);
        settle();
        assertNull(carol.entry(both.get(0)));
        assertNotNull(carol.entry(both.get(1)));
    }

    /**
     * An editor adds the same photo as another member with another full file. Verifies that
     * the one of the latter is used, also after it is lost, but that the photo is taken
     * over if it was deleted.
     */
    @Test
    void photosOfOthersAreNotReplaced() {
        var alice = new Replica(PhotoKeep.ALL);
        var bob = new Replica(PhotoKeep.ALL, SharedFolderRole.EDITOR);
        var original = hash(photo(1));
        alice.add(original, 10, false);
        bob.sync(alice);
        bob.add(original, 11, false);
        syncAll();
        assertEquals(hash(photo(10)), alice.entry(original).fullHash());
        assertEquals(alice.profile, alice.entry(original).addedBy());

        alice.device.photos.delete(alice.collection(), List.of(original));
        syncAll();
        bob.add(original, 11, false);
        syncAll();
        assertEquals(hash(photo(11)), alice.entry(original).fullHash());
        assertEquals(bob.profile, alice.entry(original).addedBy());
        assertNull(alice.entry(original).deletedAt());
    }

    /**
     * The phone of an editor passes on a photo, which the two computers of another member
     * keep. Verifies that it is not removed from the phone and does not count as backed up
     * until the computers of the editor keep it too.
     */
    @Test
    void devicesOfOthersDoNotCount() {
        var alice = new Replica(PhotoKeep.ALL);
        new Replica(PhotoKeep.ALL, alice);
        var phone = new Replica(PhotoKeep.NONE, SharedFolderRole.EDITOR);
        assertEquals(PhotoKeep.NONE, phone.device.read(() -> phone.unit().keep()));
        phone.addFile(1);
        var photo = hash(photo(1));
        settle();
        assertTrue(alice.holds(photo));
        assertTrue(phone.holds(photo));
        assertFalse(alice.device.photos.isBackedUp(alice.collection(), alice.entry(photo)));

        new Replica(PhotoKeep.ALL, phone);
        settle();
        assertTrue(phone.holds(photo));
        assertTrue(alice.device.photos.isBackedUp(alice.collection(), alice.entry(photo)));
        new Replica(PhotoKeep.ALL, phone);
        settle();
        assertFalse(phone.holds(photo));
        assertTrue(alice.device.photos.isBackedUp(alice.collection(), alice.entry(photo)));
    }

    /**
     * Adds a photo of the library to an album. Verifies that it is stored once and held by
     * both, that it remains after removing it from one of them, and that it is removed
     * after removing it from the other one too. Also verifies that adding the file to the
     * album uses the photo of the library.
     */
    @Test
    void fullFileIsSharedWithTheLibrary() {
        var alice = new Replica(PhotoKeep.ALL);
        var photo = hash(photo(1));
        var other = hash(photo(2));
        TestPhotos.add(alice.device, alice.profile, photo(1), 1);
        TestPhotos.add(alice.device, alice.profile, photo(2), 2);
        alice.device.albums.addFromLibrary(alice.profile, album, List.of(photo));
        alice.addFile(2);
        for (var hash : List.of(photo, other)) {
            assertTrue(alice.holds(hash));
            assertEquals(2, alice.device.read(() -> alice.device.photoContentStore().holdings(hash, Kind.FULL)));
        }
        var containing = alice.device.albums.containing(alice.profile, List.of(photo));
        assertEquals(List.of(photo), containing.get(0).photos());
        assertTrue(containing.get(0).mayDelete());

        alice.device.photos.delete(alice.profile, List.of(photo));
        alice.device.photos.purge(alice.profile, List.of(photo));
        assertTrue(isStored(alice.device, photo));
        assertNotNull(alice.entry(photo));
        alice.device.photos.delete(alice.collection(), List.of(photo, other));
        alice.device.photos.purge(alice.collection(), List.of(photo, other));
        assertFalse(isStored(alice.device, photo));
        assertTrue(isStored(alice.device, other));
        assertEquals(1, alice.device.read(() -> alice.device.photoContentStore().holdings(other, Kind.FULL)));
        assertEquals(List.of(), alice.device.albums.containing(alice.profile, List.of(other)));
    }

    /**
     * A photo is in the recycle bins of an album for 30 days. Verifies that the device of a
     * viewer does not purge it, while the one of the member who added it does.
     */
    @Test
    void expiredPhotosArePurgedByPermittedDevices() {
        var alice = new Replica(PhotoKeep.ALL);
        var bob = new Replica(PhotoKeep.ALL, SharedFolderRole.EDITOR);
        var carol = new Replica(PhotoKeep.ALL, SharedFolderRole.VIEWER);
        bob.addFile(1);
        bob.device.photos.delete(bob.collection(), List.of(hash(photo(1))));
        syncAll();
        for (var replica : replicas)
            replica.device.photos.maintainBin();
        var later = java.time.Clock.offset(java.time.Clock.systemUTC(), java.time.Duration.ofDays(31));
        carol.device.photoContents.setClock(later);
        carol.device.photos.maintainBin();
        assertNotNull(carol.entry(hash(photo(1))));
        bob.device.photoContents.setClock(later);
        bob.device.photos.maintainBin();
        assertNull(bob.entry(hash(photo(1))));
        syncAll();
        assertNull(alice.entry(hash(photo(1))));
    }
}
