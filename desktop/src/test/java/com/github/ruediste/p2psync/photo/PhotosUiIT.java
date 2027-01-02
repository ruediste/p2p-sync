package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.awt.Color;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Point;
import java.awt.Window;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import javax.swing.AbstractButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JScrollBar;
import javax.swing.JViewport;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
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
        device.terms.accept();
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
        ui.click("quality85");
        ui.click("savePhotoSettings");
        ui.waitForDialog("No other device keeps all photos");
        assertEquals(PhotoKeep.ALL, device.photoOverview.overview(alice).keep());
        ui.clickText("Change anyway");
        waitFor(() -> device.photoOverview.overview(alice).keep() == PhotoKeep.NONE);
        waitFor(() -> device.photos.settings(alice).previews() == PhotoPreviews.ALL);
        waitFor(() -> device.photos.quality(alice).equals(PhotoQuality.NO_VISIBLE_DIFFERENCE));

        ui.click("nav-devices");
        ui.click("devicesDetails");
        ui.click("removeProfile-0");
        ui.waitForDialog("1 photo is only on this computer, and is lost.");
        ui.clickText("Cancel");
        assertEquals(1, device.photos.timeline(alice).size());
    }

    /**
     * Enters an own target in the photo settings. Verifies that it is stored and shown with
     * its number, and that an invalid one is refused.
     */
    @Test
    void ownTarget() throws Exception {
        device.photos.add(alice, List.of(TestImages.file("a.jpg", TestImages.detailedPhoto(300, 300, 1), 0)));
        ui.click("openPhotoSettings");
        ui.type("ownTarget", "99");
        ui.click("savePhotoSettings");
        ui.waitForDialog("The own target has to be a number from 50 to 95.");
        ui.clickText("OK");
        ui.type("ownTarget", "80");
        ui.click("savePhotoSettings");
        waitFor(() -> device.photos.quality(alice).equals(new PhotoQuality(80)));
        // the page shows the change after a moment
        waitFor(() -> {
            ui.click("openPhotoSettings");
            boolean shown = ui.texts("ownTarget").equals(List.of("80"));
            if (!shown)
                ui.clickText("Cancel");
            return shown;
        });
        ui.click("quality75");
        ui.click("savePhotoSettings");
        waitFor(() -> device.photos.quality(alice).equals(PhotoQuality.UNLESS_ENLARGED));
    }

    /**
     * Compares two photos on the disk, and one which is not reduced. Swaps the versions, adds
     * an own target, answers a blind test, and uses the own target. Verifies the texts, that
     * the quality is selected in the settings, and that the library is unchanged.
     */
    @Test
    void qualitiesAreCompared() throws Exception {
        assumeTrue(source.reduction().isPresent(), "No encoder for this computer");
        device.photos.add(alice, List.of(TestImages.file("a.jpg", TestImages.detailedPhoto(300, 300, 1), 0)));
        var directory = Files.createDirectory(tempDir.resolve("photos"));
        var files = List.of(directory.resolve("rotated.jpg"), directory.resolve("large.jpg"), directory.resolve("screen.png"));
        Files.write(files.get(0), TestImages.withExif(TestImages.detailedPhoto(1000, 700, 2), 6, "2026:05:01 12:00:00", "+02:00"));
        Files.write(files.get(1), TestImages.detailedPhoto(1600, 1200, 3));
        Files.write(files.get(2), TestImages.encode(TestImages.image(300, 300, Color.RED, Color.BLUE), "png"));

        ui.click("openPhotoSettings");
        ui.click("comparePhotos");
        ui.click("comparisonAdd");
        ui.chooseFile(files.toArray(Path[]::new));
        ui.waitForResult("comparisonProgress", "Nothing is added to your photos.");
        ui.waitForText("comparisonText", "% saved");
        ui.waitForText("comparisonTotal", "All 3 photos");
        var canvas = canvas();
        waitFor(canvas::isReady);
        ui.send("POST", "/ui/key", Map.of("name", "comparisonCanvas", "key", "SPACE"));
        waitFor(canvas::isSwapped);
        ui.select("comparisonPhoto", "screen.png");
        ui.waitForText("comparisonText", "never reduced");
        ui.select("comparisonPhoto", "large.jpg");
        ui.select("comparisonZoom", "400%");

        ui.type("comparisonTarget", "80");
        ui.click("comparisonAddTarget");
        ui.waitForText("comparisonText", "% saved");
        ui.select("comparisonView", "Side by side");
        waitFor(canvas::isReady);

        ui.waitForResult("comparisonProgress", "Nothing is added to your photos.");
        ui.click("comparisonTest");
        ui.waitForText("comparisonText", "Question 1 of 6");
        for (int i = 0; i < 6; i++)
            ui.click(i % 2 == 0 ? "comparisonCannotTell" : "comparisonFirst");
        ui.waitForText("comparisonText", "Target 80 at 400%");
        ui.select("comparisonQuality", "Own target: 80");
        ui.click("comparisonUse");
        ui.waitForText("ownTarget", "80");
        ui.click("savePhotoSettings");
        waitFor(() -> device.photos.quality(alice).equals(new PhotoQuality(80)));
        assertEquals(1, device.photos.timeline(alice).size());
    }

    private static ComparisonCanvas canvas() {
        for (var window : Window.getWindows()) {
            var result = window.isShowing() ? findCanvas(window) : null;
            if (result != null)
                return result;
        }
        throw new AssertionError("No comparison is shown");
    }

    private static ComparisonCanvas findCanvas(Container container) {
        for (var component : container.getComponents()) {
            if (component instanceof ComparisonCanvas canvas)
                return canvas;
            var result = component instanceof Container child ? findCanvas(child) : null;
            if (result != null)
                return result;
        }
        return null;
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
        ui.waitForDialog("Delete 2 photos everywhere?");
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
        ui.waitForDialog("2 files added. 1 file has a format which is not supported. "
                + "1 file could not be read.");
        ui.clickText("OK");
        ui.waitForText("photosState", "2 photos");
        assertEquals(java.util.Set.of(PhotoFormat.JPEG, PhotoFormat.PNG), device.photos.timeline(alice).stream()
                .map(photo -> device.photos.get(alice, photo.original()).format())
                .collect(java.util.stream.Collectors.toSet()));
        assertArrayEquals(jpeg, java.nio.file.Files.readAllBytes(file));

        ui.click("importPhotos");
        ui.chooseFile(file);
        ui.waitForDialog("0 files added. 1 file was already in your photos.");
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
        ui.waitForDialog("1 file added. 1 file could not be added, as something is not installed on this "
                + "computer:");
        ui.clickText("OK");
        incomplete.installed = true;
        ui.click("importPhotos");
        ui.chooseFile(directory.resolve("2.png"));
        ui.waitForDialog("1 file added.");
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

    /** Adds one photo for each day, the latest one at the given time. */
    private void addDays(int count, long latest) throws java.io.IOException {
        var files = new ArrayList<PhotoService.PhotoFile>();
        for (int i = 0; i < count; i++)
            files.add(TestImages.file(i + ".png", TestImages.encode(TestImages.image(40, 30, new Color(i, 0, 0),
                    new Color((int) (latest / 1000 % 0xffffff))), "png"), latest - i * TimeUnit.DAYS.toMillis(1)));
        assertTrue(device.photos.add(alice, files).stream().allMatch(AddResult.ADDED::equals));
    }

    private interface UiTask {
        void run() throws Exception;
    }

    private void onUi(UiTask task) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            try {
                task.run();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    /**
     * Adds photos of other months and an album while the list of the months and then the one of the
     * albums is open. Verifies that both stay open, also if the page shows the change, that
     * the new entries are there after closing the list, and that a month selected in the list shown before
     * leads to the right photo.
     */
    @Test
    void openListsStayOpen() throws Exception {
        long march = 1_709_290_800_000L; // 1 March 2024
        addDays(60, march);
        ui.waitForText("photosState", "60 photos");
        var months = comboBox(app.frame().getContentPane(), "photoMonths");
        onUi(months::showPopup);
        addDays(5, march + TimeUnit.DAYS.toMillis(60));
        ui.waitForText("photosState", "65 photos");
        onUi(() -> {
            assertTrue(months.isPopupVisible());
            assertEquals("March 2024", months.getItemAt(0).toString());
            months.setSelectedIndex(1);
            var list = find(app.frame().getContentPane());
            // February 29, after the other 5 and March 1
            assertTrue(list.getVisibleRect().contains(list.getCellBounds(6, 6)));
            months.hidePopup();
        });
        onUi(() -> {
            assertEquals("April 2024", months.getItemAt(0).toString());
            assertEquals("February 2024", months.getSelectedItem().toString());
        });

        var places = comboBox(app.frame().getContentPane(), "photoPlaces");
        onUi(places::showPopup);
        var album = device.albums.create(alice, "Trip");
        addDays(1, march + TimeUnit.DAYS.toMillis(61));
        ui.waitForText("photosState", "66 photos");
        onUi(() -> {
            assertTrue(places.isPopupVisible());
            assertEquals(1, places.getItemCount());
            places.hidePopup();
        });
        openAlbum("Trip");
        ui.waitForText("photosState", "There are no photos yet");
        assertEquals(album, device.albums.list(alice).getFirst().id());
    }

    /**
     * Scrolls down and selects photos, adds newer ones one by one, and deletes one which is not visible.
     * Verifies that the same photos are selected, also for the keyboard, and that the first visible row still
     * contains the same photo. At the top, the new photos have to appear.
     */
    @Test
    void selectionAndScrollPositionAreKept() throws Exception {
        long latest = 1_709_290_800_000L;
        addDays(90, latest);
        ui.waitForText("photosState", "90 photos");
        var list = find(app.frame().getContentPane());
        var expected = new ArrayList<Object>();
        int[] offset = new int[1];
        onUi(() -> {
            list.setSelectedIndices(new int[] { 41, 43 });
            var cell = list.getCellBounds(40, 40);
            ((JViewport) list.getParent()).setViewPosition(new Point(0, cell.y + 30));
            int first = list.locationToIndex(list.getVisibleRect().getLocation());
            expected.add(list.getModel().getElementAt(first));
            expected.addAll(list.getSelectedValuesList());
            offset[0] = list.getVisibleRect().y - cell.y;
        });
        assertEquals(30, offset[0]);
        // one by one, more than in a row
        for (int i = 1; i <= 7; i++) {
            addDays(1, latest + TimeUnit.DAYS.toMillis(i));
            ui.waitForText("photosState", (90 + i) + " photos");
        }
        device.photos.delete(alice, List.of(device.photos.timeline(alice).get(0).original()));
        ui.waitForText("photosState", "96 photos");
        onUi(() -> {
            assertEquals(expected.subList(1, 3), list.getSelectedValuesList());
            assertEquals(expected.get(2), list.getModel().getElementAt(list.getLeadSelectionIndex()));
            int index = device.photos.timeline(alice).indexOf(expected.get(0));
            assertEquals(30, list.getVisibleRect().y - list.getCellBounds(index, index).y);
            list.ensureIndexIsVisible(0);
        });
        addDays(1, latest + TimeUnit.DAYS.toMillis(20));
        ui.waitForText("photosState", "97 photos");
        onUi(() -> assertEquals(0, list.getVisibleRect().y));
    }

    /**
     * Adds a photo while the window is hidden, as if it was closed to the tray. Verifies that it is shown
     * after the window has been opened again, without selecting another page.
     */
    @Test
    void pageIsUpToDateAfterHidingTheWindow() throws Exception {
        addDays(1, 1_709_290_800_000L);
        ui.waitForText("photosState", "1 photo");
        onUi(() -> app.frame().setVisible(false));
        addDays(1, 1_709_390_800_000L);
        onUi(() -> assertEquals(1, find(app.frame().getContentPane()).getModel().getSize()));
        onUi(() -> app.frame().setVisible(true));
        ui.waitForText("photosState", "2 photos");
        ui.waitForText("photosBackup", "2 photos are not backed up yet");
    }

    /** The names of the visible controls of the page which are not completely inside of the window. */
    private static List<String> cutOff(Container container) {
        var result = new ArrayList<String>();
        for (var component : container.getComponents()) {
            if (!component.isShowing() || component instanceof JScrollBar)
                continue;
            if (component instanceof AbstractButton || component instanceof JComboBox) {
                var control = (JComponent) component;
                if (control.getVisibleRect().width < control.getPreferredSize().width
                        || control.getVisibleRect().height < control.getPreferredSize().height)
                    result.add(control.getName());
            } else if (component instanceof Container child)
                result.addAll(cutOff(child));
        }
        return result;
    }

    /**
     * Shows the library and an album with the default and the minimum size of the window, and makes the
     * window smaller and larger. Verifies that all controls of the page are completely visible.
     */
    @Test
    void controlsAreNotCutOff() throws Exception {
        addDays(60, 1_709_290_800_000L);
        var album = device.albums.create(alice, "Trip to the mountains");
        addPhoto(device, PhotoCollection.album(alice, album), Color.RED);
        ui.waitForText("photosState", "60 photos");
        var small = app.frame().getMinimumSize();
        var usual = app.frame().getSize();
        assertEquals(new Dimension(960, 640), usual);
        for (String place : List.of("All photos", "Trip to the mountains")) {
            openAlbum(place);
            ui.waitForText("photosState", place.equals("All photos") ? "60 photos" : "1 photo");
            for (var size : List.of(small, usual, small)) {
                onUi(() -> app.frame().setSize(size));
                var page = find(app.frame().getContentPane()).getParent().getParent().getParent();
                waitFor(() -> {
                    var problems = new ArrayList<String>();
                    try {
                        onUi(() -> problems.addAll(cutOff(app.frame().getSize().equals(size) ? page : new Container())));
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                    return app.frame().getSize().equals(size) && problems.isEmpty();
                });
            }
        }
        onUi(() -> app.frame().setSize(usual));
    }

    private static Container recycleBin() {
        return java.util.Arrays.stream(java.awt.Window.getWindows())
                .filter(window -> window instanceof RecycleBinDialog && window.isShowing()).findFirst().orElseThrow();
    }

    private PhotoHash addPhoto(Device target, PhotoCollection photos, Color color) throws java.io.IOException {
        byte[] file = TestImages.encode(TestImages.image(600, 400, color, Color.BLUE), "jpeg");
        assertEquals(List.of(AddResult.ADDED), target.photos.add(photos, List.of(TestImages.file("1.jpg", file,
                1_700_000_000_000L + color.getRGB()))));
        return PhotoHash.of(new java.io.ByteArrayInputStream(file), () -> false);
    }

    private static void addContact(Device device, ProfileId owner, String name, ProfileId profile) {
        device.modify(() -> device.profileSyncUnit(owner).contacts
                .create(ContactProto.newBuilder().setFirstName(name).setProfileId(profile.toProto()).build()));
    }

    /** Another device with a profile, connected to the one of the window. */
    private ProfileId connectBob(Device other) {
        other.photoContents.setSource(source);
        other.start(tempDir.resolve("bob.db").toString());
        var bob = other.createProfile("Bob");
        addContact(device, alice, "Bob", bob);
        addContact(other, bob, "Alice", alice);
        for (Device started : List.of(device, other))
            started.startNetwork(NetworkConfig.loopback());
        device.network().peerFound(other.network().self());
        waitUntil(() -> other.photos.isAvailable(bob));
        return bob;
    }

    private static void waitUntil(BooleanSupplier condition) {
        try {
            waitFor(condition);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JComboBox<?> comboBox(Container container, String name) {
        for (var component : container.getComponents()) {
            if (component instanceof JComboBox<?> box && name.equals(box.getName()))
                return box;
            var result = component instanceof Container child ? comboBox(child, name) : null;
            if (result != null)
                return result;
        }
        return null;
    }

    /** The page is refreshed in the background. */
    private void openAlbum(String label) throws InterruptedException {
        waitFor(() -> {
            var box = comboBox(app.frame().getContentPane(), "photoPlaces");
            for (int i = 0; i < box.getItemCount(); i++) {
                if (label.equals(box.getItemAt(i).toString()))
                    return true;
            }
            return false;
        });
        ui.select("photoPlaces", label);
    }

    private static SharedUnitInvitation invite(Device device, ProfileId profile) {
        return device.read(() -> device.profileSyncUnit(profile).messages.inbox(null, 10)).stream()
                .flatMap(message -> message.message().attachments().stream())
                .filter(InviteAttachment.class::isInstance).map(attachment -> ((InviteAttachment) attachment).invite())
                .findFirst().orElse(null);
    }

    /**
     * Creates an album from one of two photos, invites a contact, who joins and adds another photo.
     * Then deletes the photo from the library and the album, removes the member, saving the photo
     * only this contact has, and finally the album. Verifies what the page shows, that
     * deleting offers to delete from the album too, that the photo of the contact is saved
     * before the removal, and which photos finally are in the library.
     */
    @Test
    void albumIsShared() throws Exception {
        // does not retrieve the photos of others
        device.photos.setKeep(alice, PhotoKeep.IMPORTED);
        addPhoto(device, PhotoCollection.library(alice), Color.RED);
        addPhoto(device, PhotoCollection.library(alice), Color.GREEN);
        ui.waitForText("photosState", "2 photos");
        selectPhotos(1);
        var shared = device.photos.timeline(alice).get(0).original();
        ui.click("addToAlbum");
        ui.waitForDialog("Name of the album");
        ui.clickText("Cancel");
        assertEquals(0, device.albums.list(alice).size());
        device.albums.create(alice, "Trip");
        ui.click("addToAlbum");
        ui.waitForDialog("Add 1 photo to the album");
        ui.clickText("Add");
        waitFor(() -> device.albums.albums(alice).get(0).photos() == 1);
        ui.waitForText("photosState", "2 photos");
        openAlbum("Trip");
        ui.waitForText("photosState", "1 photo");
        var album = device.albums.list(alice).get(0).id();
        try (var other = new Device()) {
            var bob = connectBob(other);
            ui.click("albumMembers");
            ui.waitForText("member-0", "You");
            ui.select("invitees", "Bob");
            ui.select("inviteRole", SharedUnitRole.EDITOR.label(SharedUnitType.ALBUM));
            ui.click("inviteMember");
            ui.waitForText("memberDevices-1", "Has not accepted");
            waitFor(() -> invite(other, bob) != null);
            other.albums.accept(bob, invite(other, bob));
            ui.waitForText("memberDevices-1", "Devices: ");
            ui.click("closeAlbumMembers");
            ui.waitForText("albumMembers", "Members (2)");
            waitFor(() -> other.photos.canAdd(PhotoCollection.album(bob, album)));
            var added = addPhoto(other, PhotoCollection.album(bob, album), Color.YELLOW);
            ui.waitForText("photosState", "2 photos");

            ui.select("photoPlaces", "All photos");
            waitFor(() -> find(app.frame().getContentPane()).getModel().getElementAt(0)
                    .equals(device.photos.timeline(alice).get(0)));
            selectPhotos(1);
            ui.click("deletePhotos");
            ui.waitForDialog("Contained in the album \"Trip\"");
            ui.click("alsoDeleteFromAlbums");
            ui.clickText("Delete everywhere");
            ui.waitForText("photosState", "1 photo");
            openAlbum("Trip");
            ui.waitForText("albumMembers", "Members (2)");
            waitFor(() -> device.photos.timeline(PhotoCollection.album(alice, album)).size() == 1);
            assertEquals(shared, device.photos.bin(PhotoCollection.album(alice, album)).get(0).original());

            ui.click("albumMembers");
            ui.click("removeMember-1");
            ui.waitForDialog("1 photo is only on the devices of this member");
            ui.clickText("Cancel");
            assertEquals(1, device.photos.timeline(alice).size());
            ui.click("removeMember-1");
            ui.waitForDialog("Remove Bob from the album");
            ui.clickText("Save photos and remove");
            waitFor(() -> ui.query("member-1").isEmpty());
            ui.click("closeAlbumMembers");
            waitFor(() -> other.albums.list(bob).getFirst().state() == SharedUnitInfo.State.EXCLUDED);
            assertEquals(2, device.photos.timeline(alice).size());
            ui.click("removeAlbum");
            ui.waitForDialog("All its photos remain in your own photos");
            ui.clickText("Remove album");
            waitFor(() -> device.albums.list(alice).isEmpty());
            assertEquals(2, device.photos.timeline(alice).size());
            assertEquals(added, device.photos.get(alice, added).id());
            ui.waitForText("photosState", "2 photos");
        }
    }

    /**
     * Removes a member whose device is not connected, and has the only copy of a photo.
     * Verifies that this is reported and the member is only removed after confirming it
     * again, that the photo is then reported as not available anymore, and that the album
     * can still be removed.
     */
    @Test
    void memberWithOnlyCopyIsNotConnected() throws Exception {
        device.photos.setKeep(alice, PhotoKeep.IMPORTED);
        var album = device.albums.create(alice, "Trip");
        try (var other = new Device()) {
            var bob = connectBob(other);
            device.albums.invite(alice, album, bob, SharedUnitRole.EDITOR, "");
            waitFor(() -> invite(other, bob) != null);
            other.albums.accept(bob, invite(other, bob));
            waitFor(() -> other.photos.canAdd(PhotoCollection.album(bob, album)));
            addPhoto(other, PhotoCollection.album(bob, album), Color.YELLOW);
            openAlbum("Trip");
            ui.waitForText("photosState", "1 photo");
            other.stopNetwork();

            ui.click("albumMembers");
            ui.click("removeMember-1");
            ui.waitForDialog("1 photo is only on the devices of this member");
            ui.clickText("Save photos and remove");
            ui.waitForDialog("Try again when a device of the member who added it can be reached");
            assertEquals(2, device.albums.members(alice, album).size());
            ui.clickText("Remove member anyway");
            waitFor(() -> ui.query("member-1").isEmpty());
            ui.click("closeAlbumMembers");
            assertEquals(1, device.albums.members(alice, album).size());

            ui.click("removeAlbum");
            ui.waitForDialog("1 photo is not in your own photos");
            ui.clickText("Save photos and remove");
            ui.waitForDialog("1 photo is not available anymore");
            ui.clickText("Remove album anyway");
            waitFor(() -> device.albums.list(alice).isEmpty());
            assertEquals(0, device.photos.timeline(alice).size());
        }
    }

    /**
     * Another person invites the profile of the window to an album. Verifies that the conversation
     * offers to join it, that the photo of the other one cannot be deleted, that it can be saved, and what is shown if the
     * other device is not connected.
     */
    @Test
    void albumIsJoined() throws Exception {
        try (var other = new Device()) {
            var bob = connectBob(other);
            var album = other.albums.create(bob, "Trip");
            var first = addPhoto(other, PhotoCollection.album(bob, album), Color.RED);
            var second = addPhoto(other, PhotoCollection.album(bob, album), Color.GREEN);
            other.albums.invite(bob, album, alice, SharedUnitRole.EDITOR, "Have a look");
            ui.click("nav-messages");
            ui.waitForText("conversations", "Have a look");
            ui.select("conversations", "Have a look");
            ui.waitForText("invitation", "Bob invites you to the album Trip. You can view and save the photos");
            ui.waitForText("joinFolder", "Join album");
            ui.click("joinFolder");
            ui.waitForText("joinFolder", "Joined");
            ui.click("nav-photos");
            waitFor(() -> device.photos.canAdd(PhotoCollection.album(alice, album)));
            openAlbum("Trip");
            ui.waitForText("photosState", "2 photos");
            ui.click("albumPreviews");
            waitFor(() -> device.albums.isPreviewsInAdvance(album));
            ui.click("albumPreviews");
            waitFor(() -> !device.albums.isPreviewsInAdvance(album));
            selectPhotos(1);
            ui.click("deletePhotos");
            ui.waitForDialog("Only the member who added a photo");
            ui.clickText("OK");
            var shown = device.photos.timeline(PhotoCollection.album(alice, album)).get(0).original();
            ui.click("saveToLibrary");
            waitFor(() -> device.photos.timeline(alice).size() == 1);
            assertEquals(shown, device.photos.timeline(alice).get(0).original());

            other.stopNetwork();
            waitFor(() -> ui.dialogs().isEmpty());
            var hidden = shown.equals(first) ? second : first;
            SwingUtilities.invokeAndWait(() -> find(app.frame().getContentPane()).setSelectedIndex(1));
            assertEquals(hidden, device.photos.timeline(PhotoCollection.album(alice, album)).get(1).original());
            ui.send("POST", "/ui/key", Map.of("name", "photoList", "key", "ENTER"));
            ui.waitForText("photoViewerStatus", "added by Bob");
            if (!device.photos.isStoredHere(device.photos.get(PhotoCollection.album(alice, album), hidden))) {
                ui.click("photoViewerSize");
                ui.waitForText("photoViewerStatus", "once a device of Bob can be reached");
            }
        }
    }
}
