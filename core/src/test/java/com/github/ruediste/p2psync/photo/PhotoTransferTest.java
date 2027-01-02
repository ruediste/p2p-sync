package com.github.ruediste.p2psync.photo;

import static com.github.ruediste.p2psync.photo.TestPhotos.hash;
import static com.github.ruediste.p2psync.photo.TestPhotos.isStored;
import static com.github.ruediste.p2psync.photo.TestPhotos.photo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.photo.PhotoContentService.Missing;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoTransferService.InvalidContentException;
import com.github.ruediste.p2psync.photo.PhotoTransferService.TransferObserver;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentItemProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentRequestProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentResponseProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentStatusProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoIncomingContentProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.status.SyncOverview;
import com.github.ruediste.p2psync.sync.SyncProblem;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/** Tests libraries of devices which are connected by the network. */
class PhotoTransferTest {
    private static final TransferObserver CONTINUE = new TransferObserver() {
        @Override
        public boolean isStopped() {
            return false;
        }

        @Override
        public void received(long bytes) {
        }
    };

    @TempDir
    Path tempDir;

    private final Map<String, Device> devices = new HashMap<>();
    private ProfileId alice;
    private byte[] accessKey;

    /** @param automatic whether the device synchronizes by itself */
    private Device start(String name, boolean automatic) {
        var device = new Device();
        devices.put(name, device);
        device.photoContents.setSource(new TestPhotos.TestSource());
        device.photoContents.setDisk(() -> 100_000_000_000L, () -> 100_000_000_000L);
        device.start(tempDir.resolve(name + ".db").toString());
        if (alice == null) {
            alice = device.createProfile("Alice");
            accessKey = device.exportAccessKey(alice);
        }
        device.startNetwork(automatic ? NetworkConfig.loopback() : NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    /** Starts a device which only does what the test asks for. */
    private Device startManual(String name, Device source) {
        var device = start(name, false);
        if (source != null) {
            device.importAccessKey(accessKey);
            sync(device, source);
            sync(source, device);
        }
        device.photos.update();
        return device;
    }

    private static Connection connect(Device device, Device peer) {
        device.network().peerFound(peer.network().self());
        return device.network().connect(peer.network().self().getPeerId());
    }

    private void sync(Device target, Device source) {
        assertTrue(TestSyncUnits.retrieveAll(target, connect(target, source)));
        assertNull(target.haltedBy());
        target.photos.update();
    }

    private static PhotoContentProtocol protocol(Device device) {
        return new PhotoContentProtocol(new PhotoTransferService(device), device.network().profileProofs);
    }

    private List<Missing> retrieve(Device target, Device source, TransferObserver observer) {
        var unit = unit(target);
        var connection = connect(target, source);
        target.network().profileProofs.hostedProfiles(connection, Set.of(alice));
        return new PhotoTransferService(target).retrieve(connection, protocol(target), unit,
                target.photoContents.missing(unit), observer);
    }

    private PhotoSyncUnit unit(Device device) {
        return TestPhotos.unit(device, alice);
    }

    @AfterEach
    void tearDown() {
        devices.forEach((name, device) -> {
            assertNull(device.haltedBy());
            device.close();
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, tempDir.resolve(name + ".db").toString());
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        });
    }

    /** Why the synchronization is not complete, as a failed attempt is only repeated after a minute. */
    private String status() {
        var result = new StringBuilder();
        devices.forEach((name, device) -> {
            var sync = device.network().syncCtrl;
            if (sync != null)
                result.append("\n").append(name).append(": profile ").append(sync.status(alice)).append(", library ")
                        .append(sync.status(PhotoSyncUnit.libraryId(alice)));
        });
        return result.toString();
    }

    private void waitFor(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 15_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, () -> "Timeout: " + description + status());
            Thread.sleep(5);
        }
    }

    /**
     * Two running devices. Verifies that photos added on either of them before and after
     * connecting arrive at the other one and are backed up, that a preview and
     * a full file can be retrieved from the other device, and that a purged photo is removed from both.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void photosAreBackedUp() throws Exception {
        var a = start("a", true);
        var before = photo(1);
        TestPhotos.add(a, alice, before, 1);
        var b = start("b", true);
        b.importAccessKey(accessKey);
        b.network().peerFound(a.network().self());
        waitFor("the library", () -> b.photos.isAvailable(alice));
        waitFor("the first photo", () -> isStored(b, hash(before)));
        var after = photo(2);
        TestPhotos.add(b, alice, after, 2);
        waitFor("the second photo", () -> isStored(a, hash(after)));
        for (var device : List.of(a, b)) {
            for (var photo : List.of(before, after))
                waitFor("the backup", () -> device.photos.isBackedUp(alice, device.photos.get(alice, hash(photo))));
        }
        assertArrayEquals(before, b.photoContents.fullFile(hash(before)).read(0, 10_000));

        b.photos.setKeep(alice, PhotoKeep.NONE);
        a.modify(() -> a.photoContentStore().removeCached(hash(before), Kind.DISPLAY));
        assertNotNull(b.network().photos.displayPreview(unit(b), b.photos.get(alice, hash(before))));

        // retrieved again for exporting it
        b.photos.setSettings(alice, settings -> settings.withOneOtherDevice(true));
        waitFor("passing on", () -> !b.read(() -> b.photoContentStore().isHeld(unit(b).id, hash(before), Kind.FULL)));
        b.modify(() -> {
            if (b.photoContentStore().contains(hash(before), Kind.FULL))
                b.photoContentStore().removeCached(hash(before), Kind.FULL);
        });
        var exported = new java.io.ByteArrayOutputStream();
        assertTrue(b.photos.export(alice, b.photos.get(alice, hash(before)), exported, CONTINUE));
        assertArrayEquals(before, exported.toByteArray());
        assertTrue(isStored(b, hash(before)));
        assertFalse(b.read(() -> b.photoContentStore().isHeld(unit(b).id, hash(before), Kind.FULL)));

        a.photos.delete(alice, List.of(hash(before)));
        a.photos.purge(alice, List.of(hash(before)));
        waitFor("the removal", () -> {
            a.network().maintainLogNow();
            b.network().maintainLogNow();
            return !isStored(a, hash(before)) && !isStored(b, hash(before));
        });
    }

    /**
     * Retrieves a large photo by a running device, and closes the connection when a part of it
     * has been written. Verifies that the transfer of photo files is reported until then, and
     * its failure as a problem of the photo files afterwards, which disappears after the
     * transfer has been completed.
     */
    @Test
    void transferAndProblemAreReported() throws Exception {
        var a = start("a", true);
        var b = start("b", true);
        b.importAccessKey(accessKey);
        b.network().peerFound(a.network().self());
        waitFor("the library", () -> b.photos.isAvailable(alice));
        var reported = new AtomicReference<PhotoContentAppCtrl.Transfer>();
        TestDevices.failCommits(b, () -> {
            if (b.network() == null)
                return false; // being closed
            var transfer = b.network().photos.transfer().orElse(null);
            if (transfer != null && reported.compareAndSet(null, transfer))
                b.network().connections().forEach(Connection::close);
            return false;
        });
        var photo = java.util.Arrays.copyOf(photo(1), 5_000_000);
        TestPhotos.add(a, alice, photo, 1);
        waitFor("the transfer", () -> reported.get() != null);
        assertEquals(a.network().self().getPeerId(), reported.get().peer());
        waitFor("the problem", () -> b.network().photos.problem(reported.get().peer()) != null);
        var problem = b.network().photos.problem(reported.get().peer());
        assertEquals(SyncProblem.Kind.TRANSFER_FAILED, problem.kind());
        assertTrue(problem.photoFiles());

        b.network().syncNow();
        waitFor("the photo", () -> isStored(b, hash(photo)));
        waitFor("no problem", () -> b.network().photos.problem(reported.get().peer()) == null);
        assertTrue(b.network().photos.transfer().isEmpty());
    }

    /**
     * Retrieves a large photo by a running device, slowed down while writing it. Verifies that
     * the status of the profile names the transfer and the other device until the photo is
     * stored, and then only tells that the devices are connected.
     */
    @Test
    void statusContainsTheTransfer() throws Exception {
        var a = start("a", true);
        var b = start("b", true);
        a.modify(() -> a.profileSyncUnit(alice).renameParticipant(a.profileSyncUnit(alice).participantId,
                "Computer at home", alice));
        b.importAccessKey(accessKey);
        b.network().peerFound(a.network().self());
        waitFor("the library", () -> b.photos.isAvailable(alice));
        TestDevices.failCommits(b, () -> {
            try {
                if (b.network() != null && b.network().photos.transfer().isPresent())
                    Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return false;
        });
        var photo = java.util.Arrays.copyOf(photo(1), 20_000_000);
        TestPhotos.add(a, alice, photo, 1);
        var during = new AtomicReference<SyncOverview>();
        waitFor("the status", () -> {
            var overview = b.status.syncOverview(alice);
            if (overview.transfers().stream().noneMatch(transfer -> transfer.type() == null))
                return false;
            during.set(overview);
            return true;
        });
        assertEquals(SyncOverview.State.SYNCHRONIZING, during.get().state());
        assertEquals("Computer at home", during.get().transfers().get(0).deviceName());
        waitFor("the photo", () -> isStored(b, hash(photo)));
        waitFor("the end", () -> b.status.syncOverview(alice).state() == SyncOverview.State.CONNECTED);
    }

    /** A device which keeps nothing retrieves the preview of a photo of another one. */
    @Test
    void previewIsRetrieved() throws Exception {
        var a = startManual("a", null);
        TestPhotos.add(a, alice, photo(1), 1);
        var b = startManual("b", a);
        var connection = connect(b, a);
        b.network().profileProofs.hostedProfiles(connection, Set.of(alice));
        var transfers = new PhotoTransferService(b);
        byte[] preview = transfers.retrievePreview(connection, protocol(b), unit(b), hash(photo(1)));
        assertArrayEquals(preview, a.photoContents.displayPreview(PhotoFormat.JPEG, hash(photo(1)), null));
        assertArrayEquals(preview, b.photoContents.displayPreview(PhotoFormat.JPEG, hash(photo(1)), null));
        assertFalse(isStored(b, hash(photo(1))));
        assertNull(transfers.retrievePreview(connection, protocol(b), unit(b), hash(photo(2))));
    }

    /**
     * Stops a transfer in the middle of a file and restarts the device. Verifies that the
     * next transfer only retrieves the rest, and that the content is correct.
     */
    @Test
    void interruptedTransferIsContinued() {
        var a = startManual("a", null);
        byte[] large = TestPhotos.jpeg(4000, 3000, 5_000_000, 1);
        TestPhotos.add(a, alice, photo(1), 1);
        TestPhotos.add(a, alice, large, 0);
        var b = startManual("b", a);
        var received = new AtomicLong();
        assertThrows(IllegalStateException.class, () -> retrieve(b, a, new TransferObserver() {
            @Override
            public boolean isStopped() {
                return received.get() > 2_000_000;
            }

            @Override
            public void received(long bytes) {
                received.addAndGet(bytes);
            }
        }));
        assertTrue(isStored(b, hash(photo(1))));
        assertNotNull(b.read(() -> unit(b).holdings.get(hash(photo(1)), unit(b).participantId)));
        assertFalse(isStored(b, hash(large)));
        b.close();

        var restarted = startManual("b", null);
        var remaining = new AtomicLong();
        assertEquals(List.of(), retrieve(restarted, a, new TransferObserver() {
            @Override
            public boolean isStopped() {
                return false;
            }

            @Override
            public void received(long bytes) {
                remaining.addAndGet(bytes);
            }
        }));
        assertEquals(large.length + photo(1).length, received.get() + remaining.get());
        var content = restarted.photoContents.fullFile(hash(large));
        assertEquals(hash(large), hashOf(content));
        assertEquals(List.of(), restarted.photoContents.missing(unit(restarted)));
    }

    private static PhotoHash hashOf(PhotoData data) {
        var out = new java.io.ByteArrayOutputStream();
        while (out.size() < data.size())
            out.writeBytes(data.read(out.size(), 1_000_000));
        return hash(out.toByteArray());
    }

    /**
     * The file of a device is damaged. Verifies that the other one does not accept it, and
     * that the first one records that it does not have it anymore.
     */
    @Test
    void damagedFileIsNotAccepted() {
        var a = startManual("a", null);
        TestPhotos.add(a, alice, photo(1), 1);
        var fullHash = hash(photo(1));
        a.modify(() -> {
            var store = a.photoContentStore();
            store.removeDamaged(fullHash, Kind.FULL);
            long id = store.startIncoming(
                    PhotoIncomingContentProto.newBuilder().setKind(Kind.FULL.toProto()).build());
            store.append(id, photo(2));
            store.completeIncoming(id, fullHash, unit(a).id, 1);
        });
        var b = startManual("b", a);
        assertThrows(InvalidContentException.class, () -> retrieve(b, a, CONTINUE));
        assertFalse(isStored(b, fullHash));
        assertNull(b.read(() -> b.photoContentStore().nextIncoming(null)));
        assertNull(b.read(() -> unit(b).holdings.get(fullHash, unit(b).participantId)));
        var damaged = new AtomicBoolean();
        for (long end = System.nanoTime() + 5_000_000_000L; !damaged.get() && System.nanoTime() < end;)
            damaged.set(a.read(() -> unit(a).holdings.get(fullHash, unit(a).participantId) == null));
        assertTrue(damaged.get());
    }

    /**
     * A device without the profile requests content, and one with it requests content
     * which is not in the library. Verifies that nothing is sent, and that the answers are
     * the same as for an unknown library.
     */
    @Test
    void contentIsOnlySentToDevicesOfTheProfile() {
        var a = startManual("a", null);
        TestPhotos.add(a, alice, photo(1), 1);
        a.modify(() -> {
            // in the cache, of another library
            var store = a.photoContentStore();
            long id = store.startIncoming(
                    PhotoIncomingContentProto.newBuilder().setKind(Kind.FULL.toProto()).build());
            store.append(id, photo(2));
            store.completeIncoming(id, hash(photo(2)), null, 1);
        });
        var service = new PhotoTransferService(a);
        for (boolean proven : new boolean[] { false, true }) {
            for (var photo : List.of(photo(1), photo(2))) {
                for (var kind : Kind.values()) {
                    var responses = new ArrayList<PhotoContentResponseProto>();
                    service.respond(PhotoContentRequestProto.newBuilder().setUnitId(unit(a).id.toProto())
                            .addItems(PhotoContentItemProto.newBuilder().setFullHash(hash(photo).toProto())
                                    .setKind(kind.toProto()))
                            .build(), profiles -> proven ? profiles : Set.of(), responses::add);
                    boolean expected = proven && hash(photo).equals(hash(photo(1)));
                    assertEquals(expected ? PhotoContentStatusProto.PHOTO_CONTENT_AVAILABLE
                            : PhotoContentStatusProto.PHOTO_CONTENT_NOT_AVAILABLE,
                            responses.get(0).getStart().getStatus());
                    assertEquals(expected, responses.size() > 1);
                }
            }
        }
    }

    private void remove(Device device, Device removed) {
        device.modify(() -> unit(device).removeParticipant(unit(removed).participantId, alice));
    }

    /**
     * Removes a device from the library which has a photo nobody else has. Verifies that it
     * does not join again before the user has agreed, that nothing is lost until then, and
     * that it has the photos of the others afterwards.
     */
    @Test
    void excludedDeviceWithOnlyCopiesAsks() {
        var a = startManual("a", null);
        TestPhotos.add(a, alice, photo(1), 1);
        var b = startManual("b", a);
        TestPhotos.add(b, alice, photo(2), 1);
        var previous = unit(b).participantId;
        remove(a, b);
        for (int i = 0; i < 3; i++) {
            TestSyncUnits.retrieveAll(b, connect(b, a));
            b.photos.update();
        }
        assertEquals(new PhotoService.LibraryInfo(PhotoService.State.REPLACEABLE, 1), b.photos.info(alice));
        assertEquals(previous, unit(b).participantId);
        b.photoContents.compare(unit(b));
        assertTrue(isStored(b, hash(photo(2))));
        assertEquals(1, b.photos.timeline(alice).size() - 1);
        b.photos.replaceLibrary(alice);
        for (int i = 0; i < 3; i++) {
            TestSyncUnits.retrieveAll(b, connect(b, a));
            b.photos.update();
        }
        assertEquals(PhotoService.State.AVAILABLE, b.photos.info(alice).state());
        assertNotEquals(previous, unit(b).participantId);
        assertEquals(1, b.photos.timeline(alice).size());
    }

    /**
     * Removes a device from the library whose photos are all stored by the others. Verifies
     * that it joins again without asking, and that its full files count again without
     * retrieving them.
     */
    @Test
    void excludedDeviceWithoutOnlyCopiesJoinsAgain() {
        var a = startManual("a", null);
        TestPhotos.add(a, alice, photo(1), 1);
        var b = startManual("b", a);
        retrieve(b, a, CONTINUE);
        sync(a, b);
        var previous = unit(b).participantId;
        remove(a, b);
        assertFalse(a.photos.isBackedUp(alice, a.photos.get(alice, hash(photo(1)))));
        for (int i = 0; i < 3; i++) {
            TestSyncUnits.retrieveAll(b, connect(b, a));
            b.photos.update();
        }
        assertEquals(PhotoService.State.AVAILABLE, b.photos.info(alice).state());
        assertNotEquals(previous, unit(b).participantId);
        assertEquals(List.of(), b.photoContents.missing(unit(b)));
        b.photoContents.compare(unit(b));
        sync(a, b);
        assertTrue(a.photos.isBackedUp(alice, a.photos.get(alice, hash(photo(1)))));
    }

    /**
     * Removes the profile from one of two running devices. Verifies that it leaves the
     * library before the profile disappears, that its holdings are gone on the other device,
     * and that its contents become part of the cache.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void removingProfileLeavesTheLibrary() throws Exception {
        var a = start("a", true);
        TestPhotos.add(a, alice, photo(1), 1);
        var b = start("b", true);
        b.importAccessKey(accessKey);
        b.network().peerFound(a.network().self());
        a.network().peerFound(b.network().self());
        waitFor("the backup", () -> a.photos.isBackedUp(alice, a.photos.get(alice, hash(photo(1)))));
        var library = unit(b).id;
        b.folders.startRemovingProfile(alice);
        waitFor("the removal", () -> b.profileConfigurations().isEmpty());
        assertNull(b.read(() -> b.findAnyUnit(library)));
        waitFor("the holding ends", () -> !a.photos.isBackedUp(alice, a.photos.get(alice, hash(photo(1)))));
        waitFor("the release", () -> b.read(() -> b.photoContentStore().heldUnits()).isEmpty());
        assertTrue(a.read(() -> unit(a).participants().size()) == 1);
    }

    /**
     * The disk of a device is full. Verifies that it retrieves nothing but tells the others,
     * and continues when there is space again.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void fullDisk() throws Exception {
        var a = start("a", true);
        TestPhotos.add(a, alice, photo(1), 1);
        var b = start("b", true);
        var free = new AtomicLong();
        b.photoContents.setDisk(free::get, () -> 100_000_000_000L);
        b.importAccessKey(accessKey);
        b.network().peerFound(a.network().self());
        waitFor("the state", () -> a.read(() -> unit(a).participants().stream()
                .anyMatch(device -> unit(a).holdings.hasNoSpace(device.id()))));
        assertFalse(isStored(b, hash(photo(1))));
        free.set(100_000_000_000L);
        TestPhotos.add(a, alice, photo(2), 1);
        waitFor("the photos", () -> isStored(b, hash(photo(1))) && isStored(b, hash(photo(2))));
        waitFor("the state", () -> a.read(() -> unit(a).participants().stream()
                .noneMatch(device -> unit(a).holdings.hasNoSpace(device.id()))));
    }

    /**
     * A device in a sync window transfers more than the limit. Verifies that it stops sending
     * in the middle of a file, answers "not now" until the next window, and that the
     * transfer continues then. The previews are not affected.
     */
    @Test
    void windowLimitsTheTransfer() {
        var a = startManual("a", null);
        byte[] large = TestPhotos.jpeg(4000, 3000, 5_000_000, 1);
        TestPhotos.add(a, alice, large, 1);
        TestPhotos.add(a, alice, photo(1), 0);
        var b = startManual("b", a);
        var limit = a.photoContents.windowLimit;
        limit.setUnlimited(() -> false);
        limit.add(PhotoWindowLimit.MAX_BYTES - 2_000_000);
        assertThrows(RuntimeException.class, () -> retrieve(b, a, CONTINUE));
        long received = b.photoContents.retrievedBytes(unit(b), hash(large));
        assertTrue(received > 0 && received <= 2_000_000 + 64 * 1024, () -> "Received " + received);
        assertEquals(2, retrieve(b, a, CONTINUE).size());
        assertFalse(isStored(b, hash(photo(1))));
        assertNotNull(new PhotoTransferService(b).retrievePreview(connect(b, a), protocol(b), unit(b),
                hash(photo(1))));

        limit.startWindow();
        assertEquals(List.of(), retrieve(b, a, CONTINUE));
        assertTrue(isStored(b, hash(large)) && isStored(b, hash(photo(1))));
    }

    /**
     * A device downloads the previews in advance, first of the last 12 months only, then all
     * and finally none. Verifies which ones it holds, that those not held become part of the
     * cache, and that the one of a deleted photo is not held.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void previewsAreDownloadedInAdvance() throws Exception {
        var a = start("a", true);
        long now = System.currentTimeMillis();
        TestPhotos.add(a, alice, photo(1), now);
        TestPhotos.add(a, alice, photo(2), now - 1);
        TestPhotos.add(a, alice, photo(3), 1000);
        var b = start("b", true);
        b.photos.setDefaultKeep(PhotoKeep.IMPORTED);
        b.importAccessKey(accessKey);
        b.network().peerFound(a.network().self());
        waitFor("the library", () -> b.photos.isAvailable(alice));
        assertFalse(isPreviewHeld(b, 1));
        b.photos.setSettings(alice, settings -> settings.withPreviews(PhotoPreviews.YEAR));
        waitFor("the recent previews", () -> isPreviewHeld(b, 1) && isPreviewHeld(b, 2));
        assertFalse(isPreviewHeld(b, 3));
        a.photos.delete(alice, List.of(hash(photo(2))));
        waitFor("the release", () -> !isPreviewHeld(b, 2));
        assertEquals(1000, b.read(() -> b.photoContentStore().cacheSize()));
        b.photos.setSettings(alice, settings -> settings.withPreviews(PhotoPreviews.ALL));
        waitFor("all previews", () -> isPreviewHeld(b, 1) && isPreviewHeld(b, 3));
        assertFalse(isStored(b, hash(photo(1))));
        b.photos.setSettings(alice, settings -> settings.withPreviews(PhotoPreviews.OFF));
        waitFor("the release", () -> !isPreviewHeld(b, 1) && !isPreviewHeld(b, 3));
        assertEquals(3000, b.read(() -> b.photoContentStore().cacheSize()));
        b.photoContents.setCacheBytes(1500);
        assertEquals(1000, b.read(() -> b.photoContentStore().cacheSize()));
    }

    private boolean isPreviewHeld(Device device, long photo) {
        return device.read(() -> device.photoContentStore().isHeld(unit(device).id, hash(photo(photo)), Kind.DISPLAY));
    }

    /**
     * Removes a lost device from the profile. Verifies that it is removed from the library
     * too, so its photos do not count as backed up anymore, and that the number of photos
     * concerned was known before.
     */
    @Test
    void lostDeviceIsRemovedFromTheLibrary() {
        var a = startManual("a", null);
        TestPhotos.add(a, alice, photo(1), 1);
        var b = startManual("b", a);
        retrieve(b, a, CONTINUE);
        TestPhotos.add(b, alice, photo(2), 1);
        sync(a, b);
        assertTrue(a.photos.isBackedUp(alice, a.photos.get(alice, hash(photo(1)))));
        var profile = a.profileSyncUnit(alice);
        var lost = b.profileSyncUnit(alice).participantId;
        assertEquals(new PhotoSyncUnit.Remaining(1, 1), a.photoOverview.withoutDevice(profile.id, lost));
        a.modify(() -> profile.removeParticipant(lost, alice));
        a.photos.update();
        assertTrue(a.read(() -> unit(a).isRemoved(unit(b).participantId)));
        assertFalse(a.photos.isBackedUp(alice, a.photos.get(alice, hash(photo(1)))));
        assertEquals(1, a.photoOverview.overview(alice).notBackedUp().size() - 1);
    }

    /**
     * A phone passes on the photos of its gallery to two running computers, with a small
     * limit. Verifies that this completes without anything else having to be done.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void galleryIsPassedOn() throws Exception {
        var phone = start("phone", true);
        phone.photos.setKeep(alice, PhotoKeep.NONE);
        phone.photoContents.setMaxWaitingBytes(20_000);
        var gallery = new TestPhotos.TestGallery();
        for (int i = 0; i < 12; i++)
            gallery.add("camera", photo(i));
        var backup = new PhotoBackupAppCtrl(phone, gallery, 0);
        backup.start();
        try {
            backup.request(this);
            phone.photos.setSettings(alice, settings -> settings.withBackup(true, Set.of("camera")));
            var computers = List.of(start("a", true), start("b", true));
            for (var computer : computers) {
                computer.importAccessKey(accessKey);
                computer.network().peerFound(phone.network().self());
                waitFor("the library", () -> computer.photos.isAvailable(alice));
            }
            waitFor("the backup", () -> {
                var overview = phone.photoOverview.overview(alice);
                return overview.count() == 12 && overview.notBackedUp().isEmpty()
                        && overview.missingBytes() == overview.bytes();
            });
            assertEquals(new PhotoBackupAppCtrl.Status(0, PhotoBackupAppCtrl.Waiting.NOTHING), backup.status(alice));
        } finally {
            backup.stop();
        }
    }
}
