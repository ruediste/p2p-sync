package com.github.ruediste.p2psync.photo;

import static com.github.ruediste.p2psync.photo.TestPhotos.hash;
import static com.github.ruediste.p2psync.photo.TestPhotos.isStored;
import static com.github.ruediste.p2psync.photo.TestPhotos.photo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.photo.PhotoBackupAppCtrl.Status;
import com.github.ruediste.p2psync.photo.PhotoBackupAppCtrl.Waiting;
import com.github.ruediste.p2psync.photo.PhotoService.AddObserver;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Remaining;
import com.github.ruediste.p2psync.photo.TestPhotos.TestGallery;
import com.github.ruediste.p2psync.photo.TestPhotos.TestSource;

/**
 * Tests backing up the photos of a simulated gallery. The first device is always the
 * phone.
 */
class PhotoBackupTest extends PhotoReplicas {
    private static final String CAMERA = "camera";
    private static final Status DONE = new Status(0, Waiting.NOTHING);

    private final TestGallery gallery = new TestGallery();
    private Replica phone;
    private PhotoBackupAppCtrl backup;

    /** Creates the phone, and switches the backup on. */
    private void startPhone(PhotoKeep keep) {
        phone = new Replica(keep);
        phone.device.photos.setSettings(alice, settings -> settings.withBackup(true, Set.of(CAMERA)));
        startBackup();
    }

    private void startBackup() {
        backup = new PhotoBackupAppCtrl(phone.device, gallery, 0);
        backup.start();
        backup.request(this);
    }

    @AfterEach
    void stopBackup() {
        if (backup != null)
            backup.stop();
    }

    private void waitFor(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, () -> "Timeout: " + description + ", the backup is "
                    + (backup == null ? null : backup.status(alice)));
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private void awaitStatus(Status expected) {
        waitFor(expected.toString(), () -> !backup.isWorking() && expected.equals(backup.status(alice)));
    }

    /** Scans the gallery again. */
    private void scan() {
        backup.scan();
        waitFor("the scan", () -> !backup.isWorking());
    }

    private List<byte[]> addToGallery(int count) {
        var result = new ArrayList<byte[]>();
        for (int i = 0; i < count; i++) {
            byte[] data = photo(gallery.generation() + 1);
            gallery.add(CAMERA, data);
            result.add(data);
        }
        return result;
    }

    private long waitingBytes() {
        return phone.device.read(() -> phone.device.photoContents.waitingBytes(phone.unit(), Long.MAX_VALUE));
    }

    private int photos() {
        return phone.device.photos.timeline(alice).size();
    }

    private PhotoOverviewService.Overview overview(Replica device) {
        return device.device.photoOverview.overview(alice);
    }

    /**
     * Passes on ten times as many photos as the phone may store to two computers. Verifies
     * that the limit is never exceeded, that the latest photo is imported first, and that
     * finally both computers have all photos and the phone none.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void photosArePassedOnToTwoComputers() {
        var photos = addToGallery(40);
        startPhone(PhotoKeep.NONE);
        phone.device.photoContents.setMaxWaitingBytes(20_000);
        awaitStatus(new Status(36, Waiting.PASSING_ON));
        assertTrue(isStored(phone.device, hash(photos.get(39))));
        assertFalse(isStored(phone.device, hash(photos.get(35))));
        assertTrue(overview(phone).lacksDestinations());

        var a = new Replica(PhotoKeep.ALL);
        var b = new Replica(PhotoKeep.ALL);
        for (int i = 0; i < 100 && photos() < 40; i++) {
            exchange();
            waitFor("the import", () -> !backup.isWorking());
            assertTrue(waitingBytes() <= 20_000);
        }
        settle();
        awaitStatus(DONE);
        assertEquals(0, waitingBytes());
        for (byte[] photo : photos) {
            assertFalse(isStored(phone.device, hash(photo)));
            assertTrue(isStored(a.device, hash(photo)) && isStored(b.device, hash(photo)));
        }
        assertEquals(40, photos());
        assertEquals(Set.of(), overview(phone).notBackedUp());
        assertFalse(overview(phone).lacksDestinations());
    }

    /**
     * Passes on photos while there is a single computer. Verifies that nothing is removed
     * from the phone until the user allows it, that the photos do not count as backed up
     * then, that they are not imported again, and that a second computer completes the
     * backup without the phone.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void oneOtherDevice() {
        var photos = addToGallery(10);
        startPhone(PhotoKeep.NONE);
        phone.device.photoContents.setMaxWaitingBytes(20_000);
        var computer = new Replica(PhotoKeep.ALL);
        settle();
        awaitStatus(new Status(6, Waiting.PASSING_ON));
        settle();
        assertEquals(20_000, waitingBytes());
        assertEquals(Set.of(), overview(phone).notBackedUp());

        phone.device.photos.setSettings(alice, settings -> settings.withOneOtherDevice(true));
        for (int i = 0; i < 100 && photos() < 10; i++) {
            exchange();
            waitFor("the import", () -> !backup.isWorking());
        }
        settle();
        awaitStatus(DONE);
        assertEquals(0, waitingBytes());
        var overview = overview(phone);
        assertEquals(10, overview.onlyOther().size());
        assertEquals(1, overview.onlyOtherNames().size());
        assertEquals(Set.of(), overview.notBackedUp());
        assertFalse(phone.device.photos.isBackedUp(alice, phone.entry(hash(photos.get(0)))));
        assertEquals(10, overview(computer).notBackedUp().size());

        // compares everything
        gallery.platform = "2";
        gallery.opened.clear();
        scan();
        assertEquals(10, gallery.listed);
        assertEquals(List.of(), gallery.opened);
        assertEquals(0, waitingBytes());

        // two devices are required again: the originals are still in the gallery
        phone.device.photos.setSettings(alice, settings -> settings.withOneOtherDevice(false));
        awaitStatus(new Status(6, Waiting.PASSING_ON));
        assertEquals(20_000, waitingBytes());

        new Replica(PhotoKeep.ALL);
        for (int i = 0; i < 15; i++) {
            exchange();
            waitFor("the import", () -> !backup.isWorking());
        }
        awaitStatus(DONE);
        assertEquals(0, waitingBytes());
        assertEquals(Set.of(), overview(phone).onlyOther());
        assertTrue(phone.device.photos.isBackedUp(alice, phone.entry(hash(photos.get(0)))));
    }

    /**
     * A file is larger than what the phone may store. Verifies that it is imported when
     * nothing else is waiting, and that nothing is added to it.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void largeFileIsImportedAlone() {
        addToGallery(1);
        byte[] large = TestPhotos.jpeg(4000, 3000, 30_000, 1);
        gallery.add(CAMERA, large);
        addToGallery(1);
        startPhone(PhotoKeep.NONE);
        phone.device.photoContents.setMaxWaitingBytes(20_000);
        awaitStatus(new Status(2, Waiting.PASSING_ON));
        assertFalse(isStored(phone.device, hash(large)));
        new Replica(PhotoKeep.ALL);
        new Replica(PhotoKeep.ALL);
        for (int i = 0; i < 20 && !isStored(phone.device, hash(large)); i++) {
            exchange();
            waitFor("the import", () -> !backup.isWorking());
        }
        assertEquals(large.length, waitingBytes());
        awaitStatus(new Status(1, Waiting.PASSING_ON));
        for (int i = 0; i < 10; i++) {
            exchange();
            waitFor("the import", () -> !backup.isWorking());
        }
        awaitStatus(DONE);
        settle();
        assertEquals(0, waitingBytes());
        assertEquals(3, photos());
    }

    /**
     * The photos are kept on the phone. Verifies that they are imported without any other
     * device and without the limit, that only the selected album is used, that a further
     * scan only examines new files, and that emptying the gallery changes nothing.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void photosAreKeptOnThePhone() {
        var photos = addToGallery(60);
        gallery.add("screenshots", photo(1000));
        startPhone(PhotoKeep.IMPORTED);
        phone.device.photoContents.setMaxWaitingBytes(20_000);
        awaitStatus(DONE);
        assertEquals(60, photos());
        assertEquals(60, overview(phone).notBackedUp().size());
        assertEquals(new Remaining(60, 0), phone.device.photoOverview.withoutThisDevice(alice));

        photos.addAll(addToGallery(1));
        gallery.opened.clear();
        scan();
        assertEquals(1, gallery.listed);
        assertEquals(2, gallery.opened.size(), "hashed and imported");
        assertEquals(61, photos());

        phone.device.photos.setSettings(alice, settings -> settings.withBackup(true, Set.of(CAMERA, "screenshots")));
        waitFor("the other album", () -> photos() == 62);

        gallery.clear();
        gallery.version = "2";
        scan();
        assertEquals(62, photos());
        for (byte[] photo : photos)
            assertTrue(isStored(phone.device, hash(photo)));
        assertNull(phone.device.read(() -> phone.device.photoSources().hash(1, 1)));

        new Replica(PhotoKeep.ALL);
        settle();
        assertEquals(Set.of(), overview(phone).notBackedUp());
        assertEquals(new Remaining(0, 62), phone.device.photoOverview.withoutThisDevice(alice));
    }

    /**
     * Deletes and purges photos which are still in the gallery. Verifies that they are not
     * imported again, also if the ids of the gallery have changed.
     */
    @Test
    void deletedPhotosAreNotImportedAgain() {
        var photos = addToGallery(3);
        startPhone(PhotoKeep.IMPORTED);
        awaitStatus(DONE);
        var hashes = photos.stream().map(TestPhotos::hash).toList();
        phone.device.photos.delete(alice, hashes.subList(0, 2));
        phone.device.photos.purge(alice, hashes.subList(0, 1));
        gallery.rebuild();
        gallery.opened.clear();
        scan();
        awaitStatus(DONE);
        assertEquals(3, gallery.opened.size());
        assertEquals(1, photos());
        assertNull(phone.entry(hashes.get(0)));
        // unlike the backup, the user can add them again
        assertEquals(AddResult.ADDED, TestPhotos.add(phone.device, alice, photos.get(0), 1));
        assertEquals(AddResult.PRESENT, TestPhotos.add(phone.device, alice, photos.get(1), 1));
        assertEquals(3, photos());
    }

    /**
     * A file is converted. Verifies that only the result is stored, that the photo is
     * imported again if all devices storing it are lost, and that the converted file is
     * recognized when it is saved to the gallery.
     */
    @Test
    void convertedPhotoIsImportedAgain() {
        byte[] gif = "GIF with some content".getBytes(StandardCharsets.US_ASCII);
        byte[] converted = TestSource.converted(gif);
        gallery.add(CAMERA, gif);
        startPhone(PhotoKeep.NONE);
        awaitStatus(DONE);
        assertEquals(hash(converted), phone.entry(hash(gif)).fullHash());
        assertTrue(isStored(phone.device, hash(converted)));
        assertFalse(isStored(phone.device, hash(gif)));

        var a = new Replica(PhotoKeep.ALL);
        var b = new Replica(PhotoKeep.ALL);
        settle();
        assertFalse(isStored(phone.device, hash(converted)));
        for (var lost : List.of(a, b))
            phone.device.modify(() -> phone.unit().removeParticipant(lost.unit().participantId, alice));
        gallery.platform = "2";
        scan();
        awaitStatus(DONE);
        assertTrue(isStored(phone.device, hash(converted)));

        gallery.clear();
        gallery.add(CAMERA, converted);
        gallery.opened.clear();
        scan();
        assertEquals(1, gallery.opened.size());
        assertEquals(1, photos());

        // only the converted file is left
        phone.device.modify(() -> phone.device.photoContentStore().release(phone.unit().id, hash(converted),
                PhotoContentStore.Kind.FULL, true));
        phone.compare();
        gallery.platform = "3";
        scan();
        assertTrue(isStored(phone.device, hash(converted)));
        assertEquals(1, photos());
        assertEquals(hash(converted), phone.entry(hash(gif)).fullHash());
    }

    /**
     * Reduces the photos of a library after another device has switched it on. Verifies that
     * only photos added afterwards are reduced, that only the result is stored, that a
     * photo which does not get smaller remains, and that a reduced photo is recognized when
     * it is saved to the gallery.
     */
    @Test
    void photosAreReduced() {
        byte[] before = photo(1);
        byte[] after = photo(2);
        byte[] small = TestPhotos.jpeg(4000, 3000, 3000, 3);
        gallery.add(CAMERA, before);
        startPhone(PhotoKeep.IMPORTED);
        awaitStatus(DONE);
        var computer = new Replica(PhotoKeep.ALL);
        settle();
        computer.device.photos.setQuality(alice, PhotoQuality.NO_VISIBLE_DIFFERENCE);
        settle();
        assertEquals(PhotoQuality.NO_VISIBLE_DIFFERENCE, phone.device.photos.quality(alice));
        assertEquals(PhotoQuality.NO_VISIBLE_DIFFERENCE, overview(phone).quality());

        gallery.add(CAMERA, after);
        gallery.add(CAMERA, small);
        scan();
        awaitStatus(DONE);
        byte[] reduced = TestSource.reduced(after, PhotoQuality.NO_VISIBLE_DIFFERENCE);
        assertEquals(hash(before), phone.entry(hash(before)).fullHash());
        assertEquals(hash(small), phone.entry(hash(small)).fullHash());
        assertEquals(hash(reduced), phone.entry(hash(after)).fullHash());
        assertEquals(reduced.length, phone.entry(hash(after)).fullSize());
        assertTrue(isStored(phone.device, hash(reduced)));
        assertFalse(isStored(phone.device, hash(after)));

        gallery.add(CAMERA, reduced);
        scan();
        awaitStatus(DONE);
        assertEquals(3, photos());
    }

    /**
     * Many photos are only reduced while charging, or while the app is open. Verifies that
     * they wait until then, and that few photos do not.
     */
    @Test
    void reducingManyPhotosWaits() {
        phone = new Replica(PhotoKeep.IMPORTED);
        var unlimited = new AtomicInteger();
        phone.device.photoContents.windowLimit.setUnlimited(() -> unlimited.get() > 0);
        phone.device.photos.setQuality(alice, PhotoQuality.NO_VISIBLE_DIFFERENCE);
        phone.device.photos.setSettings(alice, settings -> settings.withBackup(true, Set.of(CAMERA)));
        addToGallery(2);
        startBackup();
        awaitStatus(DONE);
        assertEquals(2, photos());

        int count = PhotoBackupAppCtrl.MAX_REDUCED + 1;
        addToGallery(count);
        scan();
        awaitStatus(new Status(count, Waiting.CHARGING));
        assertEquals(2, photos());
        unlimited.set(1);
        scan();
        awaitStatus(DONE);
        assertEquals(2 + count, photos());
    }

    /**
     * There is not enough memory for the preview of the first photo. Verifies that the backup continues with the others,
     * and that the photo is added by the next scan.
     */
    @Test
    void notEnoughMemoryForAPhoto() {
        phone = new Replica(PhotoKeep.IMPORTED);
        var failing = new AtomicInteger(1);
        phone.device.photoContents.setSource(new TestPhotos.TestSource() {
            @Override
            public byte[] createPreview(PhotoFormat format, PhotoData data, int maxPixels) {
                if (failing.getAndDecrement() == 1)
                    throw new OutOfMemoryError("test");
                return super.createPreview(format, data, maxPixels);
            }
        });
        phone.device.photos.setSettings(alice, settings -> settings.withBackup(true, Set.of(CAMERA)));
        addToGallery(3);
        startBackup();
        awaitStatus(new Status(1, Waiting.UNREADABLE));
        assertEquals(2, photos());
        scan();
        awaitStatus(DONE);
        assertEquals(3, photos());
    }

    /**
     * Cancels adding photos while the second one is being reduced. Verifies that its name was reported, and that it is
     * not added, in particular not without being reduced.
     */
    @Test
    void cancellingWhileReducing() {
        phone = new Replica(PhotoKeep.IMPORTED);
        phone.device.photos.setQuality(alice, PhotoQuality.NO_VISIBLE_DIFFERENCE);
        phone.device.photoContents.setSource(new TestPhotos.TestSource() {
            @Override
            public byte[] reduce(PhotoData jpeg, PhotoQuality quality, PhotoReducer.Observer observer) {
                observer.progress(0.5);
                if (observer.isCancelled())
                    throw new CancellationException();
                return super.reduce(jpeg, quality, observer);
            }
        });
        var reported = new ArrayList<String>();
        var files = List.of(TestPhotos.file(photo(1), 1), TestPhotos.file(photo(2), 2), TestPhotos.file(photo(3), 3));
        assertEquals(List.of(AddResult.ADDED), phone.device.photos.add(alice, files, false, new AddObserver() {
            @Override
            public void progress(int added, boolean waiting) {
                // not needed
            }

            @Override
            public void reducing(int added, String name, double part) {
                reported.add(added + " " + name + " " + part);
            }

            @Override
            public boolean isCancelled() {
                return reported.size() == 2;
            }
        }));
        assertEquals(List.of("0 photo.jpg 0.5", "1 photo.jpg 0.5"), reported);
        assertEquals(1, photos());
    }

    /**
     * Files which cannot be converted, a RAW file which also exists as JPEG, and a video
     * which can only be converted while charging. Verifies that the first ones are listed and
     * not tried again before an update, that the video is converted later, and that the list
     * only contains files of the gallery.
     */
    @Test
    void filesWhichCannotBeConverted() {
        long damaged = gallery.add(CAMERA, new byte[] { 1, 2, 3, 4, 5 });
        gallery.put(100, CAMERA, new byte[] { 6, 7, 8, 9, 0 }, true);
        gallery.add(CAMERA, "VP8 video".getBytes(StandardCharsets.US_ASCII));
        phone = new Replica(PhotoKeep.IMPORTED);
        var unlimited = new AtomicInteger();
        phone.device.photoContents.windowLimit.setUnlimited(() -> unlimited.get() > 0);
        phone.device.photos.setSettings(alice, settings -> settings.withBackup(true, Set.of(CAMERA)));
        startBackup();
        awaitStatus(new Status(1, Waiting.CHARGING));
        assertEquals(List.of(new PhotoOverviewService.Failure("1", false),
                new PhotoOverviewService.Failure("100", false)), phone.device.photoOverview.failures(alice));
        assertEquals(2, overview(phone).failures());
        assertEquals(0, photos());

        unlimited.set(1);
        gallery.opened.clear();
        scan();
        awaitStatus(DONE);
        assertEquals(1, photos());
        assertFalse(gallery.opened.contains(damaged));

        gallery.remove(100);
        gallery.platform = "2";
        gallery.opened.clear();
        scan();
        assertEquals(List.of(damaged), gallery.opened);
        assertEquals(List.of(new PhotoOverviewService.Failure("1", false)),
                phone.device.photoOverview.failures(alice));
    }

    /**
     * Changes a file while it is imported, and deletes another one. Verifies that the
     * content matches the hash, that the backup continues, and that the changed file is
     * imported by the next scan.
     */
    @Test
    void filesChangeWhileImporting() {
        byte[] changed = photo(77);
        long deletedId = gallery.add(CAMERA, photo(1));
        long changedId = gallery.add(CAMERA, photo(2));
        gallery.add(CAMERA, photo(3));
        var count = new AtomicInteger();
        gallery.beforeOpen = () -> {
            // the last file is hashed and imported first
            if (count.incrementAndGet() == 4)
                gallery.put(changedId, CAMERA, changed, false);
            if (count.get() == 5)
                gallery.remove(deletedId);
        };
        startPhone(PhotoKeep.IMPORTED);
        awaitStatus(new Status(1, Waiting.UNREADABLE));
        assertEquals(2, photos());
        scan();
        awaitStatus(DONE);
        for (var photo : phone.device.photos.timeline(alice)) {
            var content = phone.device.photoContents.fullFile(photo.original());
            assertEquals(photo.original(), hash(content.read(0, 10_000)));
        }
        assertTrue(isStored(phone.device, hash(changed)));
        assertTrue(isStored(phone.device, hash(photo(3))));
        assertEquals(2, photos());
    }

    /**
     * Stops the backup in the middle, and lets it continue after a restart of the device.
     * Verifies that everything is imported exactly once, and that nothing incomplete
     * remains.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void interruptedBackupIsContinued() {
        addToGallery(120);
        var count = new AtomicInteger();
        gallery.beforeOpen = () -> {
            if (count.incrementAndGet() == 150)
                backup.release(this);
        };
        startPhone(PhotoKeep.IMPORTED);
        waitFor("the interruption", () -> count.get() >= 150);
        backup.stop();
        int imported = photos();
        assertTrue(imported >= 50 && imported < 120, () -> "Imported " + imported);
        phone.restart();
        assertEquals(imported, photos());
        gallery.opened.clear();
        startBackup();
        awaitStatus(DONE);
        assertEquals(120, photos());
        assertTrue(gallery.opened.size() < 2 * 120, "the hashes are known");
        assertNull(phone.device.read(() -> phone.device.photoContentStore().nextIncoming(null)));
    }

    /**
     * The disk is almost full, the permission is missing, and then the backup is switched
     * off. Verifies the status, and that the import continues once there is space.
     */
    @Test
    void obstaclesAreReported() {
        addToGallery(2);
        phone = new Replica(PhotoKeep.IMPORTED);
        phone.device.photoContents.setDisk(() -> 0, () -> 100_000_000_000L);
        phone.device.photos.setSettings(alice, settings -> settings.withBackup(true, Set.of(CAMERA)));
        startBackup();
        awaitStatus(new Status(2, Waiting.SPACE));
        gallery.permitted = false;
        scan();
        awaitStatus(new Status(2, Waiting.NOT_PERMITTED));
        gallery.permitted = true;
        phone.device.photoContents.setDisk(() -> 100_000_000_000L, () -> 100_000_000_000L);
        scan();
        awaitStatus(DONE);
        assertEquals(2, photos());
        phone.device.photos.setSettings(alice, settings -> settings.withBackup(false, Set.of()));
        waitFor("the end of the backup", () -> backup.status(alice) == null);
    }

    /**
     * Compares only the changed files until a day has passed. Verifies this by losing a
     * stored photo, which is then imported again.
     */
    @Test
    void everythingIsComparedOnceADay() {
        var photos = addToGallery(2);
        startPhone(PhotoKeep.IMPORTED);
        awaitStatus(DONE);
        phone.device.modify(() -> phone.device.photoContentStore().removeDamaged(hash(photos.get(0)),
                PhotoContentStore.Kind.FULL));
        phone.compare();
        scan();
        assertEquals(0, gallery.listed);
        phone.device.photoContents.setClock(Clock.fixed(Instant.now().plus(Duration.ofHours(25)), ZoneOffset.UTC));
        scan();
        awaitStatus(DONE);
        assertTrue(isStored(phone.device, hash(photos.get(0))));
    }

    /**
     * Imports more than the limit on a computer which keeps nothing. Verifies that it waits
     * until the photos have been passed on, that finally all of them have been, and that
     * cancelling ends the import.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void importingOnComputerWaits() throws Exception {
        var importing = new Replica(PhotoKeep.NONE);
        importing.device.photoContents.setMaxWaitingBytes(20_000);
        new Replica(PhotoKeep.ALL);
        new Replica(PhotoKeep.ALL);
        var files = new ArrayList<PhotoService.PhotoFile>();
        for (int i = 0; i < 12; i++)
            files.add(TestPhotos.file(photo(i), i));
        var waits = new AtomicInteger();
        var results = importing.device.photos.add(alice, files, true, new AddObserver() {
            @Override
            public void progress(int added, boolean waiting) {
                assertEquals(waiting && added % 4 == 0, waiting);
                if (waiting) {
                    waits.incrementAndGet();
                    settle();
                }
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        });
        assertEquals(12, results.stream().filter(AddResult.ADDED::equals).count());
        assertTrue(waits.get() >= 2);
        settle();
        assertEquals(0, importing.device.read(() -> importing.device.photoContents.waitingBytes(importing.unit(),
                Long.MAX_VALUE)));
        assertEquals(Set.of(), overview(importing).notBackedUp());
        files.clear();
        for (int i = 20; i < 30; i++)
            files.add(TestPhotos.file(photo(i), i));
        var cancelled = new AtomicInteger();
        assertEquals(4, importing.device.photos.add(alice, files, true, new AddObserver() {
            @Override
            public void progress(int added, boolean waiting) {
                if (waiting)
                    cancelled.set(1);
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get() > 0;
            }
        }).size());
    }

    /**
     * Three devices store different photos. Verifies how many photos are lost or remain on a
     * single device if one of them is removed, and the effect of not keeping the photos
     * anymore.
     */
    @Test
    void consequencesOfRemovingDevices() {
        phone = new Replica(PhotoKeep.IMPORTED);
        var a = new Replica(PhotoKeep.IMPORTED);
        var b = new Replica(PhotoKeep.ALL);
        phone.add(1);
        a.add(2);
        syncAll();
        assertEquals(new Remaining(1, 0), phone.device.photoOverview.withoutThisDevice(alice));
        b.retrieve();
        settle();
        phone.add(3);
        syncAll();
        assertEquals(new Remaining(1, 1), phone.device.photoOverview.withoutThisDevice(alice));
        phone.device.photos.update();
        b.device.photos.update();
        syncAll();
        var profile = phone.device.profileSyncUnit(alice);
        var other = b.device.profileSyncUnit(alice).participantId;
        // the device is known by its id in the profile
        assertEquals(new Remaining(0, 2), phone.device.photoOverview.withoutDevice(profile.id, other));
        assertNull(phone.device.photoOverview.withoutKeeping(alice));
        assertEquals(3, b.device.photoOverview.withoutKeeping(alice));
        var states = Arrays.asList(phone, a, b).stream().map(this::overview).toList();
        assertEquals(1, states.get(0).destinations().size());
        assertEquals(0, states.get(2).destinations().size());
        assertEquals(3 * 5000, states.get(0).bytes());
        assertEquals(1 * 5000, states.get(0).missingBytes());
    }
}
