package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.MissingPhotos.Reason;
import com.github.ruediste.p2psync.reception.ReceptionWarning;
import com.github.ruediste.p2psync.status.StatusService;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/**
 * Which photos are missing on which device. Device a adds photos, and both devices keep all of
 * them. Operations are only exchanged explicitly, and the photo files never.
 */
class MissingPhotosTest {
    private static final long DAY = Duration.ofDays(1).toMillis();

    @TempDir
    Path tempDir;
    private Device a;
    private Device b;
    private ProfileId alice;
    private MissingPhotosService service;

    @BeforeEach
    void setUp() {
        a = start("a");
        b = start("b");
        alice = a.createProfile("Alice");
        b.importAccessKey(a.exportAccessKey(alice));
        sync();
        for (var device : List.of(a, b))
            setDevice(device, PhotoKeep.ALL, false);
        sync();
        service = new MissingPhotosService(a);
    }

    @AfterEach
    void tearDown() {
        a.close();
        b.close();
    }

    private Device start(String name) {
        var device = new Device();
        device.start(tempDir.resolve(name + ".db").toString(), name);
        device.photoContents.setSource(new TestPhotos.TestSource());
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    private void sync() {
        for (int i = 0; i < 3; i++) {
            retrieve(b, a);
            retrieve(a, b);
        }
    }

    private static void retrieve(Device target, Device source) {
        target.network().peerFound(source.network().self());
        var connection = target.network().connect(source.network().self().getPeerId());
        assertTrue(TestSyncUnits.retrieveAll(target, connection));
        target.network().exchangeReception(connection);
    }

    private PhotoSyncUnit unit(Device device) {
        return TestPhotos.unit(device, alice);
    }

    private void setDevice(Device device, PhotoKeep keep, boolean noSpace) {
        device.modify(() -> unit(device).setDevice(keep, noSpace));
    }

    /** What a knows about a device. */
    private MissingPhotos missing(Device device, long now) {
        return service.missing(alice, now).get(device.profileSyncUnit(alice).participantId);
    }

    private MissingPhotos missing(Device device) {
        return missing(device, System.currentTimeMillis());
    }

    /**
     * Adds photos on a, and deletes one of them. Verifies that all of them are missing on b,
     * including the one in the recycle bin, that they become overdue after a week, and that
     * nothing is missing once b stores them or does not keep all photos anymore.
     */
    @Test
    void missingPhotosAreCounted() {
        long before = System.currentTimeMillis();
        var first = TestPhotos.photo(1);
        TestPhotos.add(a, alice, first, 1);
        TestPhotos.add(a, alice, TestPhotos.photo(2), 2);
        a.modify(() -> unit(a).delete(alice, List.of(TestPhotos.hash(first)), System.currentTimeMillis()));
        long now = System.currentTimeMillis();
        var missing = missing(b, now);
        assertEquals(2, missing.files());
        assertEquals(10_000, missing.bytes());
        assertEquals(Reason.NOT_TRANSFERRED, missing.reason());
        assertEquals(0, missing.overdue());
        assertTrue(missing.since().toEpochMilli() >= before && missing.since().toEpochMilli() <= now);
        assertNotNull(missing.asOf());
        assertEquals(0, missing(a, now).files());
        assertNull(missing(a, now).since());
        assertEquals(2, missing(b, now + 8 * DAY).overdue());
        a.reception.setWarningDays(alice, 0);
        assertEquals(0, missing(b, now + 8 * DAY).overdue());

        sync();
        b.modify(() -> unit(b).hold(List.of(TestPhotos.hash(first)), true));
        assertEquals(2, missing(b).files());
        sync();
        assertEquals(1, missing(b).files());
        setDevice(b, PhotoKeep.NONE, false);
        sync();
        assertEquals(0, missing(b).files());
    }

    /**
     * Uses a third device c, which only ever connects to b. Verifies that a shows the photo
     * which is missing on c, and that the number drops to zero once c stores it.
     */
    @Test
    void devicesNeverConnectingAreIncluded() {
        try (var c = start("c")) {
            c.importAccessKey(a.exportAccessKey(alice));
            var photo = TestPhotos.photo(1);
            TestPhotos.add(a, alice, photo, 1);
            syncThroughB(c);
            setDevice(c, PhotoKeep.ALL, false);
            syncThroughB(c);
            assertEquals(1, missing(c).files());
            assertNotNull(missing(c).asOf());
            c.modify(() -> unit(c).hold(List.of(TestPhotos.hash(photo)), true));
            assertEquals(1, missing(c).files());
            syncThroughB(c);
            assertEquals(0, missing(c).files());
            assertTrue(a.network().connections().stream().noneMatch(connection -> connection.secureSession()
                    .getRemoteId().equals(c.network().self().getPeerId())));
        }
    }

    private void syncThroughB(Device c) {
        for (int i = 0; i < 3; i++) {
            retrieve(b, a);
            retrieve(c, b);
            retrieve(b, c);
            retrieve(a, b);
        }
    }

    /**
     * Lets b keep all photos only after one has been added. Verifies that the photo counts as
     * missing since this decision, and that reporting a lack of space does not change it.
     */
    @Test
    void missingSinceTheDeviceKeepsAllPhotos() throws Exception {
        setDevice(b, PhotoKeep.NONE, false);
        sync();
        TestPhotos.add(a, alice, TestPhotos.photo(1), 1);
        Thread.sleep(5);
        long decided = System.currentTimeMillis();
        setDevice(b, PhotoKeep.ALL, false);
        sync();
        var since = missing(b).since();
        assertTrue(since.toEpochMilli() >= decided);
        Thread.sleep(5);
        setDevice(b, PhotoKeep.ALL, true);
        sync();
        assertEquals(since, missing(b).since());
    }

    /**
     * Lets b report that it has no space left, and a lose the only file. Verifies the reasons,
     * and that the file is then missing on both devices.
     */
    @Test
    void reasonIsDetermined() {
        var photo = TestPhotos.photo(1);
        TestPhotos.add(a, alice, photo, 1);
        a.modify(() -> unit(a).lost(List.of(TestPhotos.hash(photo))));
        assertEquals(Reason.NOT_AVAILABLE, missing(a).reason());
        assertEquals(Reason.NOT_AVAILABLE, missing(b).reason());
        setDevice(b, PhotoKeep.ALL, true);
        sync();
        assertEquals(Reason.NO_SPACE, missing(b).reason());
        assertEquals(Reason.NOT_AVAILABLE, missing(a).reason());
    }

    /**
     * Lets a only pass on its photos. Verifies that a photo nobody else stores yet is counted
     * as waiting there, and not as missing.
     */
    @Test
    void waitingPhotosAreCounted() {
        var photo = TestPhotos.photo(1);
        TestPhotos.add(a, alice, photo, 1);
        setDevice(a, PhotoKeep.NONE, false);
        a.modify(() -> unit(a).hold(List.of(TestPhotos.hash(photo)), false));
        var missing = missing(a);
        assertEquals(1, missing.waiting());
        assertEquals(5000, missing.waitingBytes());
        assertEquals(0, missing.files());
    }

    /**
     * Asks for the results in the background while a photo is missing for a long time. Verifies
     * that they arrive, that they are updated after a change, and that the status contains a
     * warning with the number of photos.
     */
    @Test
    void resultsAreUpdatedAndCauseAWarning() throws Exception {
        var photo = TestPhotos.photo(1);
        TestPhotos.add(a, alice, photo, 1);
        var id = b.profileSyncUnit(alice).participantId;
        var ctrl = new MissingPhotosAppCtrl(a, service, 0);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (ctrl.missing(alice).isEmpty() || ctrl.missing(alice).get(id).files() != 1) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
        TestPhotos.add(a, alice, TestPhotos.photo(2), 2);
        while (ctrl.missing(alice).get(id).files() != 2) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }

        long now = System.currentTimeMillis();
        var photos = service.missing(alice, now + 8 * DAY);
        var warnings = StatusService.warnings(a.reception.overview(alice, now), photos);
        assertEquals(List.of(new ReceptionWarning.MissingFiles("b", false, 2, Reason.NOT_TRANSFERRED,
                photos.get(id).since())), warnings);
    }
}
