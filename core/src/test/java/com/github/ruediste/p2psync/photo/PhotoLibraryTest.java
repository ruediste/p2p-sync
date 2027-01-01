package com.github.ruediste.p2psync.photo;

import static com.github.ruediste.p2psync.photo.TestPhotos.hash;
import static com.github.ruediste.p2psync.photo.TestPhotos.isStored;
import static com.github.ruediste.p2psync.photo.TestPhotos.photo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/**
 * Tests changing a photo library on several devices. There is no network: the
 * operations and full files are transferred directly.
 */
class PhotoLibraryTest extends PhotoReplicas {
    /**
     * Performs random operations on three devices and exchanges them in random order, so
     * they have to be applied again. Verifies that all devices have the same state, that
     * the holdings match the contents, no photo was lost, and that a new device
     * accepts the snapshot.
     */
    @Test
    void randomOperations() {
        var random = new Random(3);
        for (int i = 0; i < 3; i++)
            new Replica(i == 0 ? PhotoKeep.IMPORTED : PhotoKeep.ALL);
        var originals = new ArrayList<PhotoHash>();
        for (int i = 0; i < 8; i++)
            originals.add(hash(photo(i)));
        for (int step = 0; step < 400; step++) {
            var replica = replicas.get(random.nextInt(3));
            var original = originals.get(random.nextInt(originals.size()));
            switch (random.nextInt(12)) {
                case 0, 1, 2 -> replica.addConverted(original, photo(100 + random.nextInt(8)), random.nextBoolean());
                case 3 -> TestPhotos.add(replica.device, alice, photo(random.nextInt(8)), step);
                case 4 -> replica.device.photos.delete(alice, List.of(original));
                case 5 -> replica.device.photos.restore(alice, List.of(original));
                case 6 -> replica.device.photos.purge(alice, List.of(original));
                case 7 -> replica.compare();
                case 8 -> replica.retrieve();
                case 9 -> replica.acknowledge();
                default -> replica.sync(replicas.get(random.nextInt(3)));
            }
        }
        settle();
        new Replica(PhotoKeep.ALL);
        settle();
        int count = 0;
        for (var original : originals) {
            var entry = replicas.get(0).entry(original);
            if (entry == null)
                continue;
            count++;
            for (var replica : replicas) {
                boolean stored = isStored(replica.device, entry.fullHash());
                assertEquals(stored, replica.device.read(() -> replica.unit().holdings
                        .holders(entry.fullHash(), false).contains(replica.unit().participantId)));
                if (replica != replicas.get(0))
                    assertTrue(stored);
            }
        }
        assertTrue(count > 1 && count < originals.size(), count + " photos");
        // nothing else remains
        for (var replica : replicas) {
            var held = replica.device.read(() -> replica.device.photoContentStore().held(replica.unit().id, null, 100));
            held.forEach(key -> assertTrue(replica.device.read(() -> replica.unit().photos.isUsed(key.fullHash()))));
        }
    }

    /** Verifies that the format of all trees of the state is checked when joining. */
    @Test
    void allTreesAreChecked() {
        var a = new Replica(PhotoKeep.ALL);
        var counts = a.device.read(() -> TestSyncUnits.treeAndCheckCount(a.unit()));
        assertEquals(counts.get(0), counts.get(1));
    }

    /**
     * Creates a profile, imports it on two devices and adds a photo on each of them. Verifies
     * that there is a single library with all photos, and when they are backed up.
     */
    @Test
    void singleLibrary() {
        var a = new Replica(PhotoKeep.IMPORTED);
        var b = new Replica(PhotoKeep.ALL);
        var c = new Replica(PhotoKeep.ALL);
        var first = a.add(1);
        b.add(2);
        c.add(3);
        syncAll();
        assertEquals(List.of(3L, 2L, 1L), a.device.photos.timeline(alice).stream().map(PhotoStore.Position::time)
                .toList());
        var entry = a.entry(hash(first));
        assertFalse(a.device.photos.isBackedUp(alice, entry));
        b.retrieve();
        a.sync(b);
        assertTrue(a.device.photos.isBackedUp(alice, entry));
        a.device.modify(() -> a.unit().removeParticipant(b.unit().participantId, alice));
        assertFalse(a.device.photos.isBackedUp(alice, entry));
    }

    /**
     * Two devices add the same photo with different full files, and the earlier operation
     * arrives last. Verifies that all use the earlier one, and that the other file is only
     * removed once the earlier one is stored.
     */
    @Test
    void differentFullFiles() {
        var a = new Replica(PhotoKeep.ALL);
        var b = new Replica(PhotoKeep.ALL);
        var original = hash(photo(1));
        a.addConverted(original, photo(10), true);
        b.device.photos.delete(alice, List.of(original)); // later than the one of a
        b.addConverted(original, photo(11), true);
        assertEquals(hash(photo(11)), b.entry(original).fullHash());
        syncAll();
        assertEquals(hash(photo(10)), b.entry(original).fullHash());
        b.compare();
        assertTrue(isStored(b.device, hash(photo(11))));
        b.retrieve();
        b.compare();
        assertFalse(isStored(b.device, hash(photo(11))));
        assertTrue(isStored(b.device, hash(photo(10))));
        settle();
        assertTrue(a.device.photos.isBackedUp(alice, a.entry(original)));
    }

    /**
     * As before, but the device with the earlier operation is removed before anybody has
     * retrieved its full file. Verifies that the one of the other device is used, and
     * that a photo in the recycle bin remains there.
     */
    @Test
    void fullFileOfRemovedDeviceIsReplaced() {
        var b = new Replica(PhotoKeep.ALL);
        var a = new Replica(PhotoKeep.ALL);
        var original = hash(photo(1));
        a.addConverted(original, photo(10), true);
        b.device.photos.delete(alice, List.of(original));
        b.addConverted(original, photo(11), true);
        syncAll();
        b.device.photos.delete(alice, List.of(original));
        b.device.modify(() -> b.unit().removeParticipant(a.unit().participantId, alice));
        b.compare();
        assertEquals(hash(photo(11)), b.entry(original).fullHash());
        assertNotNull(b.entry(original).deletedAt());
        int operations = TestSyncUnits.operations(b.unit()).size();
        b.compare();
        assertEquals(operations, TestSyncUnits.operations(b.unit()).size());
    }

    /**
     * Purges a photo on one device while another one restores it. The operation of the
     * latter arrives after the purge has been applied. Verifies that the photo is back
     * with its full file.
     */
    @Test
    void restoreArrivesAfterPurge() {
        var a = new Replica(PhotoKeep.ALL);
        var b = new Replica(PhotoKeep.ALL);
        var original = hash(a.add(1));
        a.device.photos.delete(alice, List.of(original));
        settle();
        b.device.photos.restore(alice, List.of(original));
        a.device.modify(() -> a.unit().setQuality(PhotoQuality.NO_VISIBLE_DIFFERENCE)); // the purge is the later operation
        a.device.photos.purge(alice, List.of(original));
        assertNull(a.entry(original));
        assertTrue(isStored(a.device, original));
        settle();
        assertNotNull(a.entry(original));
        assertNull(a.entry(original).deletedAt());
        assertTrue(isStored(a.device, original));
        assertTrue(isStored(b.device, original));
    }

    /**
     * Purges a photo, while another device stores it and a third one imports it. Verifies
     * that finally no device has its content, that the backup does not add it
     * again, but the user can.
     */
    @Test
    void purgedPhotoIsRemovedEverywhere() {
        var a = new Replica(PhotoKeep.ALL);
        var b = new Replica(PhotoKeep.ALL);
        var c = new Replica(PhotoKeep.IMPORTED);
        byte[] data = a.add(1);
        var original = hash(data);
        syncAll();
        a.device.photos.delete(alice, List.of(original));
        a.device.photos.purge(alice, List.of(original));
        b.retrieve();
        c.addConverted(original, data, true);
        c.addConverted(original, photo(2), true);
        settle();
        for (var replica : replicas) {
            assertNull(replica.entry(original));
            assertFalse(isStored(replica.device, original));
            assertFalse(isStored(replica.device, hash(photo(2))));
            assertTrue(replica.device.read(() -> replica.unit().holdings.holders(original, false)).isEmpty());
        }
        c.addConverted(original, data, true);
        assertNull(c.entry(original));
        assertEquals(AddResult.ADDED, TestPhotos.add(b.device, alice, data, 1));
        settle();
        assertTrue(isStored(a.device, original));
        assertNotNull(a.entry(original));
    }

    /**
     * Removes full files from a computer, as if they were damaged. Verifies that the photos
     * do not count as backed up until they have been retrieved again.
     */
    @Test
    void missingFullFilesAreRetrievedAgain() {
        var a = new Replica(PhotoKeep.IMPORTED);
        var b = new Replica(PhotoKeep.ALL);
        var original = hash(a.add(1));
        settle();
        assertTrue(a.device.photos.isBackedUp(alice, a.entry(original)));
        b.device.modify(() -> b.device.photoContentStore().removeDamaged(original, Kind.FULL));
        b.compare();
        a.sync(b);
        assertFalse(a.device.photos.isBackedUp(alice, a.entry(original)));
        settle();
        assertTrue(a.device.photos.isBackedUp(alice, a.entry(original)));
    }

    /**
     * Two phones which keep nothing have the same photo, and computers appear one after the
     * other. Verifies that the phones only remove it once two computers keep it, and
     * can still show the preview afterwards.
     */
    @Test
    void passingOn() {
        var a = new Replica(PhotoKeep.NONE);
        var b = new Replica(PhotoKeep.NONE);
        var original = hash(a.add(1));
        b.addConverted(original, photo(1), true);
        new Replica(PhotoKeep.ALL);
        settle();
        assertTrue(isStored(a.device, original));
        assertTrue(isStored(b.device, original));
        var d = new Replica(PhotoKeep.ALL);
        settle();
        assertFalse(isStored(a.device, original));
        assertFalse(isStored(b.device, original));
        assertTrue(a.device.photos.isBackedUp(alice, a.entry(original)));
        assertNotNull(a.device.photoContents.displayPreview(PhotoFormat.JPEG, original, null));
        // the last copies are not removed
        d.device.photos.setKeep(alice, PhotoKeep.NONE);
        settle();
        assertTrue(isStored(d.device, original));
    }

    /**
     * Changes a computer from keeping all photos to those imported on it. Verifies that it
     * only passes on the others.
     */
    @Test
    void keepingImportedPhotosOnly() {
        var a = new Replica(PhotoKeep.ALL);
        var b = new Replica(PhotoKeep.ALL);
        new Replica(PhotoKeep.ALL);
        var own = hash(a.add(1));
        var other = hash(b.add(2));
        settle();
        a.device.photos.setKeep(alice, PhotoKeep.IMPORTED);
        settle();
        assertTrue(isStored(a.device, own));
        assertFalse(isStored(a.device, other));
        a.device.photos.setKeep(alice, PhotoKeep.ALL);
        settle();
        assertTrue(isStored(a.device, other));
    }

    /**
     * Adds files which are present already, not supported, or do not fit onto the disk.
     * Verifies the results, and that nothing remains of the files which were not added.
     */
    @Test
    void resultsOfAdding() {
        var a = new Replica(PhotoKeep.ALL);
        byte[] data = a.add(1);
        assertEquals(AddResult.PRESENT, TestPhotos.add(a.device, alice, data, 2));
        a.device.photos.delete(alice, List.of(hash(data)));
        assertEquals(AddResult.PRESENT, TestPhotos.add(a.device, alice, data, 2));
        assertNull(a.entry(hash(data)).deletedAt());
        assertEquals(List.of(AddResult.ADDED, AddResult.PRESENT, AddResult.UNSUPPORTED), a.device.photos.add(alice,
                List.of(TestPhotos.file(photo(2), 2), TestPhotos.file(photo(2), 2), TestPhotos.file(new byte[50], 2))));
        a.device.photoContents.setDisk(() -> 0, () -> 10_000_000_000L);
        byte[] large = TestPhotos.jpeg(10, 10, 5_000_000, 1);
        assertEquals(AddResult.NO_SPACE, TestPhotos.add(a.device, alice, large, 2));
        assertEquals(2, a.device.photos.timeline(alice).size());
        assertNull(a.device.read(() -> a.device.photoContentStore().nextIncoming(null)));
    }

    /**
     * Adds more photos than fit into an operation. Verifies that all are added, and that
     * they are still there after a restart.
     */
    @Test
    void manyPhotos() {
        var a = new Replica(PhotoKeep.ALL);
        var files = new ArrayList<PhotoService.PhotoFile>();
        for (int i = 0; i < 120; i++)
            files.add(TestPhotos.file(photo(i), i));
        a.device.photos.add(alice, files);
        a.device.close();
        try (var device = new Device()) {
            device.start(a.path);
            assertEquals(120, device.photos.timeline(alice).size());
            assertEquals(120, device.photos.countOnlyCopies(alice));
            assertNotNull(device.photos.thumbnail(alice, hash(photo(3))));
        }
    }
}
