package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.Container;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import javax.swing.JList;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.ui.DesktopApp;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

/** Tests the photos page by operating the real window. */
@Tag("integration")
class PhotosUiIT {
    @TempDir
    Path tempDir;

    private final Device device = new Device();
    private ProfileId alice;
    private final CountDownLatch closed = new CountDownLatch(1);
    private DesktopApp app;
    private SwingDriveServer server;
    private SwingDriveClient ui;

    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        device.photoContents.setSource(new ImageIoPhotoSource());
        device.start(tempDir.resolve("device.db").toString());
        alice = device.createProfile("Alice");
        app = new DesktopApp(device, closed::countDown);
        app.showWindow();
        server = SwingDriveServer.start(0, app::frame, app::saveInput);
        ui = new SwingDriveClient(server.port());
        waitFor(() -> app.frame() != null && app.frame().isShowing());
        ui.click("nav-photos");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null)
            server.close();
        if (app != null) {
            app.close();
            assertTrue(closed.await(10, TimeUnit.SECONDS));
        }
        device.close();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    private static JList<?> find(Container container) {
        for (var component : container.getComponents()) {
            if (component instanceof JList<?> list && "photoList".equals(list.getName()))
                return list;
            if (component instanceof Container child) {
                var result = find(child);
                if (result != null)
                    return result;
            }
        }
        return null;
    }

    /**
     * Adds photos while the page is shown, opens one, and deletes it. Verifies that the page
     * shows the number of photos, and the viewer the time and that the photo was found.
     */
    @Test
    void photosAreShown() throws Exception {
        ui.waitForText("photosState", "There are no photos yet");
        var files = new ArrayList<PhotoService.PhotoFile>();
        for (int i = 0; i < 12; i++) {
            var image = TestImages.image(i % 2 == 0 ? 1200 : 600, 800, Color.getHSBColor(i / 12f, 1, 1),
                    Color.getHSBColor(i / 12f, 0.3f, 0.8f));
            files.add(TestImages.file(i + ".jpg", TestImages.encode(image, "jpeg"), 1_700_000_000_000L + i));
        }
        assertTrue(device.photos.add(alice, files).stream().allMatch(AddResult.ADDED::equals));
        ui.waitForText("photosState", "12 photos");
        SwingUtilities.invokeAndWait(() -> find(app.frame().getContentPane()).setSelectedIndex(0));
        ui.send("POST", "/ui/key", Map.of("name", "photoList", "key", "ENTER"));
        ui.waitForText("photoViewerStatus", "2023");
        var latest = device.photos.timeline(alice).get(0).original();
        device.photos.delete(alice, List.of(latest));
        ui.waitForText("photosState", "11 photos");
        assertEquals(11, device.photos.timeline(alice).size());
    }

    /**
     * Changes the photo settings while no other device exists. Verifies that the page tells
     * that the photo is not backed up, that not keeping all photos has to be confirmed, that
     * the settings are stored, and that removing the profile warns about the photo.
     */
    @Test
    void settingsAndWarnings() throws Exception {
        var image = TestImages.image(600, 400, Color.RED, Color.BLUE);
        device.photos.add(alice, List.of(TestImages.file("1.jpg", TestImages.encode(image, "jpeg"), 1)));
        ui.waitForText("photosBackup", "1 photo is not backed up yet. Add another device");
        ui.click("openPhotoSettings");
        ui.click("keepNONE");
        ui.select("photoPreviews", "All photos");
        ui.click("savePhotoSettings");
        ui.waitForDialog("No other device keeps all photos");
        assertEquals(PhotoKeep.ALL, device.photoOverview.overview(alice).keep());
        ui.clickText("Change anyway");
        waitFor(() -> device.photoOverview.overview(alice).keep() == PhotoKeep.NONE);
        waitFor(() -> device.photos.settings(alice).previews() == PhotoPreviews.ALL);

        ui.click("nav-devices");
        ui.click("devicesDetails");
        ui.click("removeProfile-0");
        ui.waitForDialog("1 photo is only on this device, and is lost.");
        ui.clickText("Cancel");
        assertEquals(1, device.photos.timeline(alice).size());
    }
}
