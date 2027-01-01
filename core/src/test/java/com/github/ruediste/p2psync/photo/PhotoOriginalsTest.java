package com.github.ruediste.p2psync.photo;

import static com.github.ruediste.p2psync.photo.TestPhotos.hash;
import static com.github.ruediste.p2psync.photo.TestPhotos.isStored;
import static com.github.ruediste.p2psync.photo.TestPhotos.photo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.photo.PhotoOriginalsService.Original;
import com.github.ruediste.p2psync.photo.PhotoOriginalsService.Removal;
import com.github.ruediste.p2psync.photo.PhotoSettings.Originals;
import com.github.ruediste.p2psync.photo.PhotoTransferService.TransferObserver;
import com.github.ruediste.p2psync.photo.TestPhotos.TestGallery;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/** Tests removing originals from the gallery, getting photos back and the recycle bin. */
class PhotoOriginalsTest extends PhotoReplicas {
    private static final String CAMERA = "camera";
    private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");
    private static final Originals KEEP_NOTHING = new Originals(false, 0, Set.of());
    private static final TransferObserver CONTINUE = new TransferObserver() {
        @Override
        public boolean isStopped() {
            return false;
        }

        @Override
        public void received(long bytes) {
        }
    };

    private final TestGallery gallery = new TestGallery();
    private Replica phone;
    private PhotoBackupAppCtrl backup;

    private void startPhone(PhotoKeep keep) throws InterruptedException {
        phone = new Replica(keep);
        setTime(phone, NOW);
        phone.device.photos.setSettings(alice, settings -> settings.withBackup(true, Set.of(CAMERA, "other")));
        backup = new PhotoBackupAppCtrl(phone.device, gallery, 0);
        backup.start();
        backup.request(this);
        scan();
    }

    @AfterEach
    void stopBackup() {
        if (backup != null)
            backup.stop();
    }

    private void scan() throws InterruptedException {
        backup.scan();
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (backup.isWorking()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(2);
        }
    }

    private static void setTime(Replica device, Instant time) {
        device.device.photoContents.setClock(Clock.fixed(time, ZoneOffset.UTC));
    }

    private Removal removable(Originals keep) throws IOException {
        return phone.device.photoOriginals.removable(alice, gallery, keep);
    }

    private static List<Long> ids(List<Original> originals) {
        return originals.stream().map(original -> original.file().id()).sorted().toList();
    }

    private List<Long> verified(List<Original> originals) {
        return ids(phone.device.photoOriginals.verify(alice, originals, () -> false));
    }

    /**
     * The photos are kept on the phone and there is no other device. Verifies that all
     * originals can be removed, that the user is told that these are the only copies, and that a
     * file which is changed just before removing it is not removed, but imported by the next scan.
     */
    @Test
    void changedFileIsNotRemoved() throws Exception {
        long a = gallery.add(CAMERA, photo(1));
        long b = gallery.add(CAMERA, photo(2));
        startPhone(PhotoKeep.IMPORTED);
        long unexamined = gallery.add(CAMERA, photo(3));

        var removal = removable(KEEP_NOTHING);
        assertEquals(List.of(a, b), ids(removal.originals()));
        assertTrue(removal.originals().stream().allMatch(Original::singleCopy));
        assertEquals(1, removal.notStored());
        assertEquals(2 * 5000, removal.bytes());

        gallery.put(b, CAMERA, photo(4), false);
        gallery.remove(unexamined);
        assertEquals(List.of(a), verified(removal.originals()));
        assertEquals(List.of(), phone.device.photoOriginals.verify(alice, removal.originals(), () -> true));
        gallery.remove(a);
        scan();
        assertEquals(Set.of(hash(photo(1)), hash(photo(2)), hash(photo(4))), Set.copyOf(phone.device.photos
                .timeline(alice).stream().map(PhotoStore.Position::original).toList()));
    }

    /**
     * The library is paused, so it is not known anymore what the other devices store. Verifies
     * that no originals can be removed, also if they have been determined before, and that
     * photos are not removed from the recycle bin, neither by the user nor after 30 days.
     */
    @Test
    void nothingIsRemovedWhilePaused() throws Exception {
        gallery.add(CAMERA, photo(1));
        gallery.add(CAMERA, photo(2));
        startPhone(PhotoKeep.IMPORTED);
        var removal = removable(KEEP_NOTHING);
        assertEquals(2, removal.originals().size());
        var deleted = List.of(hash(photo(2)));
        phone.device.photos.delete(alice, deleted);
        setTime(phone, NOW);
        phone.device.photos.maintainBin();

        phone.device.modify(() -> TestSyncUnits.pause(phone.unit()));
        assertTrue(phone.device.photos.isPaused(new PhotoCollection(alice, null)));
        assertNull(removable(KEEP_NOTHING));
        assertEquals(List.of(), verified(removal.originals()));
        assertThrows(IllegalStateException.class, () -> phone.device.photos.purge(alice, deleted));
        setTime(phone, NOW.plus(Duration.ofDays(31)));
        phone.device.photos.maintainBin();
        assertEquals(1, phone.device.photos.bin(alice).size());
        assertNull(phone.device.haltedBy());
    }

    /**
     * Verifies that recently taken or added files, the chosen albums and the favorites
     * remain, that these choices are stored, and that an old photo which is saved back to the
     * gallery is not removed again.
     */
    @Test
    void recentPhotosAndAlbumsAreKept() throws Exception {
        long recent = NOW.minus(Duration.ofDays(29)).toEpochMilli();
        long old = gallery.add(CAMERA, photo(1));
        long other = gallery.add("other", photo(2));
        long favorite = gallery.add(CAMERA, photo(3));
        gallery.favorites.add(favorite);
        // the id is the time when it was taken
        gallery.put(recent, CAMERA, photo(4), false);
        startPhone(PhotoKeep.IMPORTED);

        assertEquals(Originals.DEFAULT, phone.device.photos.settings(alice).originals());
        assertEquals(List.of(old, other, favorite), ids(removable(Originals.DEFAULT).originals()));
        var keep = new Originals(true, 7, Set.of("other", PhotoSettings.FAVORITES));
        phone.device.photos.setSettings(alice, settings -> settings.withOriginals(keep));
        assertEquals(keep, phone.device.photos.settings(alice).originals());
        assertEquals(List.of(old, recent), ids(removable(keep).originals()));

        gallery.addedAt = recent;
        assertEquals(List.of(), removable(Originals.DEFAULT).originals());
    }

    /**
     * The phone passes on the photos. Verifies that originals can only be removed once two
     * devices store the photo, or a single other one if the user has allowed this, that no
     * other device has to be connected for it, and that the photo is imported again if this is
     * not allowed anymore.
     */
    @Test
    void passedOnPhotos() throws Exception {
        long id = gallery.add(CAMERA, photo(1));
        startPhone(PhotoKeep.NONE);
        assertEquals(1, removable(KEEP_NOTHING).notStored());

        var computer = new Replica(PhotoKeep.ALL);
        settle();
        // the phone still has its copy
        var removal = removable(KEEP_NOTHING);
        assertEquals(List.of(id), ids(removal.originals()));
        assertFalse(removal.originals().get(0).singleCopy());

        phone.device.photos.setSettings(alice, settings -> settings.withOneOtherDevice(true));
        settle();
        assertFalse(isStored(phone.device, hash(photo(1))));
        removal = removable(KEEP_NOTHING);
        assertTrue(removal.originals().get(0).singleCopy());
        assertEquals(List.of(id), verified(removal.originals()));

        // a single other device is not enough anymore after listing them
        backup.stop();
        phone.device.photos.setSettings(alice, settings -> settings.withOneOtherDevice(false));
        assertEquals(List.of(), verified(removal.originals()));
        assertTrue(isStored(computer.device, hash(photo(1))));

        // the backup imports it again, so there are two copies
        backup = new PhotoBackupAppCtrl(phone.device, gallery, 0);
        backup.start();
        backup.request(this);
        scan();
        assertTrue(isStored(phone.device, hash(photo(1))));
        assertEquals(List.of(id), verified(removal.originals()));
    }

    /**
     * Removes the original of a converted photo and saves the photo back to the gallery.
     * Verifies that the full file is written, and that the library still contains a single photo
     * after scanning it.
     */
    @Test
    void convertedPhotoIsSavedBack() throws Exception {
        byte[] gif = "GIF with some content".getBytes(StandardCharsets.US_ASCII);
        long id = gallery.add(CAMERA, gif);
        startPhone(PhotoKeep.IMPORTED);
        var removal = removable(KEEP_NOTHING);
        assertTrue(removal.originals().get(0).converted());
        assertEquals(List.of(id), verified(removal.originals()));
        gallery.remove(id);
        scan();

        var entry = phone.entry(hash(gif));
        assertEquals(id + ".jpg", entry.fileName());
        var target = new ByteArrayOutputStream();
        assertTrue(phone.device.photos.export(alice, entry, target, CONTINUE));
        assertArrayEquals(TestPhotos.TestSource.converted(gif), target.toByteArray());
        long saved = gallery.add(CAMERA, target.toByteArray());
        scan();
        assertEquals(1, phone.device.photos.timeline(alice).size());
        removal = removable(KEEP_NOTHING);
        assertEquals(List.of(saved), ids(removal.originals()));
        assertFalse(removal.originals().get(0).converted());
    }

    /**
     * Deletes a photo on another device. Verifies that its original is offered for removal on the
     * phone regardless of what the user keeps in the gallery, and that the photo is not added
     * again by the backup after it has been purged, but when adding it explicitly.
     */
    @Test
    void deletedPhotoIsStillInTheGallery() throws Exception {
        long id = gallery.add(CAMERA, photo(1));
        gallery.addedAt = NOW.toEpochMilli();
        startPhone(PhotoKeep.IMPORTED);
        var computer = new Replica(PhotoKeep.ALL);
        settle();
        computer.device.photos.delete(alice, List.of(hash(photo(1))));
        settle();
        var removal = removable(Originals.DEFAULT);
        assertEquals(List.of(), removal.originals());
        assertEquals(List.of(id), ids(removal.deleted()));
        assertEquals(List.of(id), verified(removal.deleted()));

        computer.device.photos.purge(alice, List.of(hash(photo(1))));
        settle();
        assertEquals(List.of(id), ids(removable(Originals.DEFAULT).deleted()));
        assertEquals(List.of(id), verified(removal.deleted()));
        scan();
        assertEquals(List.of(), phone.device.photos.timeline(alice));
        assertFalse(isStored(phone.device, hash(photo(1))));
        phone.add(1);
        assertEquals(1, phone.device.photos.timeline(alice).size());
        assertEquals(List.of(), removable(Originals.DEFAULT).deleted());
    }

    /**
     * Verifies that a photo is purged by a device 30 days after it has noticed the deletion,
     * also if the clock of the deleting device was wrong, that the time starts again after
     * restoring and deleting it, and that it survives a restart.
     */
    @Test
    void recycleBinIsEmptiedAfter30Days() {
        phone = new Replica(PhotoKeep.ALL);
        var computer = new Replica(PhotoKeep.ALL);
        var photo = List.of(hash(phone.add(1)));
        settle();
        setTime(phone, NOW.minus(Duration.ofDays(1000)));
        phone.device.photos.delete(alice, photo);
        syncAll();

        setTime(computer, NOW);
        computer.device.photos.maintainBin();
        var deleted = computer.device.photos.bin(alice).get(0);
        assertEquals(NOW.minus(Duration.ofDays(1000)).toEpochMilli(), deleted.deletedAt());
        assertEquals(NOW.plus(Duration.ofDays(30)).toEpochMilli(), deleted.purgeAt());
        setTime(computer, NOW.plus(Duration.ofDays(29)));
        computer.device.photos.maintainBin();
        assertEquals(1, computer.device.photos.bin(alice).size());

        computer.device.photos.restore(alice, photo);
        computer.device.photos.delete(alice, photo);
        setTime(computer, NOW.plus(Duration.ofDays(31)));
        computer.device.photos.maintainBin();
        assertEquals(1, computer.device.photos.bin(alice).size());

        computer.restart();
        setTime(computer, NOW.plus(Duration.ofDays(60)));
        computer.device.photos.maintainBin();
        assertEquals(1, computer.device.photos.bin(alice).size());
        setTime(computer, NOW.plus(Duration.ofDays(61)));
        computer.device.photos.maintainBin();
        assertEquals(List.of(), computer.device.photos.bin(alice));
        assertNull(computer.entry(photo.get(0)));
        settle();
        assertNull(phone.entry(photo.get(0)));
        // forgets the deletion
        computer.device.photos.maintainBin();
        assertNull(computer.device.read(() -> computer.device.photoSources().binEntry(computer.unit().id,
                photo.get(0))));
        assertNotNull(computer.unit());
    }
}
