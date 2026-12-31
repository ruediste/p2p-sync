package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.folder.SharedFolderMountAppCtrl;
import com.github.ruediste.p2psync.fuse.FuseMount;

/**
 * Tests the directory with the photos by accessing a real mount using {@code java.nio}.
 * Skipped if FUSE is not available.
 */
class PhotoMountTest {
    @TempDir
    Path tempDir;

    private static List<String> names(Path directory) throws IOException {
        try (var children = Files.list(directory)) {
            return children.map(child -> child.getFileName().toString()).sorted().toList();
        }
    }

    /**
     * Adds a large photo and one while the directory is mounted, then deletes the first one.
     * Verifies the names, the time and the content seen by other applications, that they
     * cannot change anything, and that the deleted photo disappears.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void photosAreFiles() throws Exception {
        assumeTrue(FuseMount.unavailableReason().isEmpty(), () -> FuseMount.unavailableReason().get());
        var device = new Device();
        try {
            device.start(tempDir.resolve("device.db").toString());
            device.photoContents.setSource(new TestPhotos.TestSource());
            var mount = new SharedFolderMountAppCtrl(device);
            var alice = device.createProfile("Alice");
            byte[] large = TestPhotos.jpeg(4000, 3000, 5_000_000, 1);
            var time = Instant.parse("2026-12-10T12:00:00Z");
            TestPhotos.add(device, alice, large, time.toEpochMilli());
            mount.configure(tempDir.resolve("mount"));
            assertEquals(Optional.empty(), mount.problem());

            Path month = tempDir.resolve("mount/Alice/Photos/2026/12");
            assertEquals(List.of("photo.jpg"), names(month));
            assertArrayEquals(large, Files.readAllBytes(month.resolve("photo.jpg")));
            assertEquals(FileTime.from(time), Files.getLastModifiedTime(month.resolve("photo.jpg")));
            assertThrows(IOException.class, () -> Files.write(month.resolve("photo.jpg"), new byte[1]));
            assertThrows(IOException.class, () -> Files.write(month.resolve("other.jpg"), new byte[1]));
            assertThrows(IOException.class, () -> Files.delete(month.resolve("photo.jpg")));

            byte[] small = TestPhotos.photo(2);
            TestPhotos.add(device, alice, small, time.plusSeconds(1).toEpochMilli());
            waitForNames(month, List.of("photo (2).jpg", "photo.jpg"));
            assertArrayEquals(small, Files.readAllBytes(month.resolve("photo (2).jpg")));

            device.photos.delete(alice, List.of(TestPhotos.hash(large)));
            waitForNames(month, List.of("photo.jpg"));
            assertEquals(small.length, Files.size(month.resolve("photo.jpg")));
            assertArrayEquals(small, Files.readAllBytes(month.resolve("photo.jpg")));
        } finally {
            device.close();
        }
        assertFalse(Files.exists(tempDir.resolve("mount/Alice")));
    }

    /** Changes are visible after about a second. */
    private static void waitForNames(Path directory, List<String> expected) throws Exception {
        long end = System.nanoTime() + 10_000_000_000L;
        while (!names(directory).equals(expected)) {
            assertTrue(System.nanoTime() < end, () -> "not " + expected);
            Thread.sleep(50);
        }
    }
}
