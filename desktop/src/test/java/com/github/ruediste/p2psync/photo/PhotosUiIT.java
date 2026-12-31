package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
    private DesktopPhotoSource source;
    private ProfileId alice;
    private final CountDownLatch closed = new CountDownLatch(1);
    private DesktopApp app;
    private SwingDriveServer server;
    private SwingDriveClient ui;
    private final PhotoViewer.Opener opener = PhotoViewer.opener;

    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        source = new DesktopPhotoSource(tempDir.resolve("work"));
        device.photoContents.setSource(source);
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
        source.close();
        device.close();
        PhotoViewer.opener = opener;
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
            if (component instanceof JList<?> list && (list instanceof PhotoList))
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

    private void selectPhotos(int count) throws Exception {
        SwingUtilities.invokeAndWait(() -> find(app.frame().getContentPane()).setSelectionInterval(0, count - 1));
    }

    /**
     * Saves two photos with the same name to a directory, deletes them everywhere, restores
     * one from the recycle bin and removes the other for good. Verifies the files, that deleting has to be
     * confirmed, and the state of the library after each step.
     */
    @Test
    void savingAndDeleting() throws Exception {
        byte[] first = TestImages.encode(TestImages.image(600, 400, Color.RED, Color.BLUE), "jpeg");
        byte[] second = TestImages.encode(TestImages.image(600, 400, Color.GREEN, Color.BLUE), "jpeg");
        device.photos.add(alice, List.of(TestImages.file("1.jpg", first, 1_000_000), TestImages.file("1.jpg", second,
                2_000_000)));
        ui.waitForText("photosState", "2 photos");
        selectPhotos(2);
        ui.click("savePhotos");
        var directory = java.nio.file.Files.createDirectory(tempDir.resolve("saved"));
        ui.chooseFile(directory);
        waitFor(() -> directory.resolve("1 (2).jpg").toFile().length() == first.length);
        assertArrayEquals(second, java.nio.file.Files.readAllBytes(directory.resolve("1.jpg")));
        assertArrayEquals(first, java.nio.file.Files.readAllBytes(directory.resolve("1 (2).jpg")));
        waitFor(() -> ui.dialogs().isEmpty());

        ui.click("deletePhotos");
        ui.waitForDialog("Delete 2 photos everywhere?");
        ui.clickText("Cancel");
        assertEquals(2, device.photos.timeline(alice).size());
        ui.click("deletePhotos");
        ui.clickText("Delete everywhere");
        ui.waitForText("photosState", "There are no photos yet");

        ui.click("openRecycleBin");
        ui.waitForText("recycleBinState", "2 photos");
        var restored = device.photos.bin(alice).get(0).original();
        SwingUtilities.invokeAndWait(() -> find(recycleBin()).setSelectedIndex(0));
        ui.waitForText("recycleBinState", "30 days left");
        ui.click("restorePhotos");
        ui.waitForText("recycleBinState", "1 photo.");
        assertEquals(restored, device.photos.timeline(alice).get(0).original());
        SwingUtilities.invokeAndWait(() -> find(recycleBin()).setSelectedIndex(0));
        ui.click("purgePhotos");
        ui.waitForDialog("Delete 1 photo for good?");
        // the button of the confirmation
        ui.send("POST", "/ui/click", Map.of("text", "Delete now"));
        ui.waitForText("recycleBinState", "There are no deleted photos");
        ui.click("closeRecycleBin");
        assertEquals(1, device.photos.timeline(alice).size());
    }

    /**
     * Imports a directory with photos of different formats, a text, a damaged photo and a hidden
     * file, then one of the files again. Verifies the summary, that the files are unchanged, and the photos
     * in the library.
     */
    @Test
    void importing() throws Exception {
        var directory = java.nio.file.Files.createDirectories(tempDir.resolve("pictures/2024"));
        byte[] jpeg = TestImages.encode(TestImages.image(600, 400, Color.RED, Color.BLUE), "jpeg");
        var file = java.nio.file.Files.write(directory.resolve("1.jpg"), jpeg);
        java.nio.file.Files.write(directory.resolve("2.gif"), TestImages.encode(TestImages.image(60, 40, Color.RED,
                Color.BLUE), "gif"));
        java.nio.file.Files.writeString(directory.resolve("notes.txt"), "Some text");
        java.nio.file.Files.write(directory.resolve("damaged.jpg"), java.util.Arrays.copyOf(jpeg, 100));
        java.nio.file.Files.write(directory.resolve(".hidden.jpg"), jpeg);
        ui.waitForText("photosState", "There are no photos yet");
        ui.click("importPhotos");
        ui.chooseFile(directory.getParent());
        ui.waitForDialog("2 files imported. 1 file has a format which is not supported. "
                + "1 file could not be read.");
        ui.clickText("OK");
        ui.waitForText("photosState", "2 photos");
        assertEquals(java.util.Set.of(PhotoFormat.JPEG, PhotoFormat.PNG), device.photos.timeline(alice).stream()
                .map(photo -> device.photos.get(alice, photo.original()).format())
                .collect(java.util.stream.Collectors.toSet()));
        assertArrayEquals(jpeg, java.nio.file.Files.readAllBytes(file));

        ui.click("importPhotos");
        ui.chooseFile(file);
        ui.waitForDialog("0 files imported. 1 file was already in the library.");
        ui.clickText("OK");
        assertEquals(2, device.photos.timeline(alice).size());
    }

    /** Fails like a computer without the library for all formats except for JPEG. */
    private static final class IncompleteSource implements PhotoSource {
        private final ImageIoPhotoSource source = new ImageIoPhotoSource();
        boolean installed = true;

        private void check(PhotoFormat format) throws MissingLibraryException {
            if (!installed && format != PhotoFormat.JPEG)
                throw new MissingLibraryException("the test library");
        }

        @Override
        public boolean canDecode(PhotoFormat format) {
            return true;
        }

        @Override
        public Metadata readMetadata(PhotoFormat format, PhotoData data) throws UnreadablePhotoException {
            check(format);
            return source.readMetadata(format, data);
        }

        @Override
        public byte[] createPreview(PhotoFormat format, PhotoData data, int maxPixels)
                throws UnreadablePhotoException {
            check(format);
            return source.createPreview(format, data, maxPixels);
        }
    }

    /**
     * Imports files and shows a photo while a library is missing. Verifies that it is named, that
     * the other file is imported, and that everything works as soon as it is installed.
     */
    @Test
    void missingLibrary() throws Exception {
        var incomplete = new IncompleteSource();
        incomplete.installed = false;
        device.photoContents.setSource(incomplete);
        var directory = java.nio.file.Files.createDirectory(tempDir.resolve("pictures"));
        var image = TestImages.image(600, 400, Color.RED, Color.BLUE);
        java.nio.file.Files.write(directory.resolve("1.jpg"), TestImages.encode(image, "jpeg"));
        java.nio.file.Files.write(directory.resolve("2.png"), TestImages.encode(image, "png"));
        ui.waitForText("photosState", "There are no photos yet");
        ui.click("importPhotos");
        ui.chooseFile(directory);
        ui.waitForDialog("1 file imported. 1 file could not be imported, as something is not installed on this "
                + "computer:");
        ui.clickText("OK");
        incomplete.installed = true;
        ui.click("importPhotos");
        ui.chooseFile(directory.resolve("2.png"));
        ui.waitForDialog("1 file imported.");
        ui.clickText("OK");
        ui.waitForText("photosState", "2 photos");

        incomplete.installed = false;
        int index = device.photos.get(alice, device.photos.timeline(alice).get(0).original())
                .format() == PhotoFormat.PNG ? 0 : 1;
        SwingUtilities.invokeAndWait(() -> find(app.frame().getContentPane()).setSelectedIndex(index));
        ui.send("POST", "/ui/key", Map.of("name", "photoList", "key", "ENTER"));
        ui.waitForText("photoViewerStatus", "Install the test library to see it in full quality.");
        incomplete.installed = true;
        ui.click("photoViewerSize");
        ui.waitForText("photoViewerSize", "Fit to window");
    }

    /**
     * Shows a large WebP photo in its actual size, and opens it with another application.
     * Verifies the number of pixels, and that the copy has the extension of the format.
     */
    @Test
    void viewingAndOpening() throws Exception {
        byte[] file;
        try (var in = getClass().getResourceAsStream("/photo/sample.webp")) {
            file = in.readAllBytes();
        }
        // other devices can choose any name
        var results = device.photos.add(alice, List.of(TestImages.file("1.desktop", file, 1)));
        org.junit.jupiter.api.Assumptions.assumeTrue(results.get(0) != AddResult.MISSING_LIBRARY);
        assertEquals(List.of(AddResult.ADDED), results);
        ui.waitForText("photosState", "1 photo");
        SwingUtilities.invokeAndWait(() -> find(app.frame().getContentPane()).setSelectedIndex(0));
        ui.send("POST", "/ui/key", Map.of("name", "photoList", "key", "ENTER"));
        ui.waitForText("photoViewerStatus", "2024");
        ui.click("photoViewerSize");
        ui.waitForText("photoViewerSize", "Fit to window");
        var opened = new java.util.concurrent.CompletableFuture<java.io.File>();
        PhotoViewer.opener = opened::complete;
        ui.click("photoViewerOpen");
        var copy = opened.get(10, TimeUnit.SECONDS);
        assertEquals("1.webp", copy.getName());
        assertArrayEquals(file, java.nio.file.Files.readAllBytes(copy.toPath()));
        TemporaryDirectory.delete(copy.getParentFile().toPath());
        ui.waitForText("photoViewerStatus", "2024");

        var entry = device.photos.get(alice, device.photos.timeline(alice).get(0).original());
        var image = PhotosPage.decode(device.photos.fullImage(alice, entry, PhotoActions.observer(() -> false)));
        // the orientation is applied
        assertEquals(200, image.getWidth());
        assertEquals(400, image.getHeight());
    }

    /** Selects a month. Verifies that its latest photo is at the top of the visible part. */
    @Test
    void months() throws Exception {
        var files = new ArrayList<PhotoService.PhotoFile>();
        long day = TimeUnit.DAYS.toMillis(1);
        for (int i = 0; i < 90; i++)
            files.add(TestImages.file(i + ".png", TestImages.encode(TestImages.image(40, 30, new Color(i, 0, 0), Color.BLUE),
                    "png"), 1_709_290_800_000L - i * day)); // 1 March 2024
        device.photos.add(alice, files);
        ui.waitForText("photosState", "90 photos");
        assertEquals(List.of("March 2024", "February 2024", "January 2024", "December 2023"), ui.items("photoMonths"));
        ui.select("photoMonths", "January 2024");
        SwingUtilities.invokeAndWait(() -> {
            var list = find(app.frame().getContentPane());
            // the photo of January 31
            assertEquals(list.getCellBounds(30, 30).y, list.getVisibleRect().y);
        });
    }

    private static Container recycleBin() {
        return java.util.Arrays.stream(java.awt.Window.getWindows())
                .filter(window -> window instanceof RecycleBinDialog && window.isShowing()).findFirst().orElseThrow();
    }
}
