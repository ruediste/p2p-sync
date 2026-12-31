package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystemException;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystemException.Error;
import com.github.ruediste.p2psync.folder.SharedFolderFileSystem;
import com.github.ruediste.p2psync.folder.TestSharedFolders;

/** Tests the directory with the photos, without mounting it. */
class PhotoFileSystemTest extends PhotoReplicas {
    private Device device;
    private PhotoFileSystem files;

    @BeforeEach
    void setUp() {
        device = new Replica(PhotoKeep.ALL).device;
        files = files(device);
    }

    private static PhotoFileSystem files(Device device) {
        return new PhotoFileSystem(device, new SharedFolderFileSystem(device, Set.of(PhotoFileSystem.DIRECTORY)), 0);
    }

    private void add(long seed, String time) {
        TestPhotos.add(device, alice, TestPhotos.photo(seed), Instant.parse(time).toEpochMilli());
        files.invalidate();
    }

    /** The names in a directory, reading a single entry with each call as if there was no more space. */
    private static List<String> names(PhotoFileSystem files, String path) {
        var result = new ArrayList<String>();
        long[] offset = { 0 };
        while (true) {
            int before = result.size();
            files.list(path, offset[0], (name, inode, directory, next) -> {
                if (result.size() > before)
                    return false;
                result.add(name);
                offset[0] = next;
                if (!name.startsWith("."))
                    assertEquals(inode, files.attributes(path + "/" + name).inode());
                return true;
            });
            if (result.size() == before)
                return result.stream().filter(name -> !name.startsWith(".")).toList();
        }
    }

    private List<String> names(String path) {
        return names(files, path);
    }

    private static void assertError(Error expected, Executable executable) {
        assertEquals(expected, assertThrows(VirtualFileSystemException.class, executable).error);
    }

    /**
     * Adds photos of several months, two of them close to the end of a month: at the place
     * where they were taken (UTC+1), it is already the next one. Verifies the directories,
     * and that names used several times get a number.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void photosAreListedByMonth() {
        assertEquals(List.of("Photos"), names("/Alice"));
        assertEquals(List.of(), names("/Alice/Photos"));

        add(1, "2025-03-10T12:00:00Z");
        add(2, "2025-12-31T23:30:00Z");
        var many = new ArrayList<PhotoService.PhotoFile>();
        for (int i = 0; i < 150; i++)
            many.add(TestPhotos.file(TestPhotos.photo(100 + i),
                    Instant.parse("2026-01-10T12:00:00Z").plusSeconds(i).toEpochMilli()));
        device.photos.add(alice, many);
        add(3, "2026-02-28T22:30:00Z");
        add(4, "2026-02-28T23:30:00Z");

        assertEquals(List.of("2025", "2026"), names("/Alice/Photos"));
        assertEquals(List.of("03"), names("/Alice/Photos/2025"));
        assertEquals(List.of("01", "02", "03"), names("/Alice/Photos/2026"));
        assertEquals(List.of("photo.jpg"), names("/Alice/Photos/2026/02"));
        assertEquals(List.of("photo.jpg"), names("/Alice/Photos/2026/03"));
        var january = names("/Alice/Photos/2026/01");
        assertEquals(151, january.size());
        assertEquals(List.of("photo.jpg", "photo (2).jpg"), january.subList(0, 2));
        assertEquals("photo (151).jpg", january.get(150));

        for (String missing : List.of("/Alice/Photos/2024", "/Alice/Photos/2026/04", "/Alice/Photos/2026/13",
                "/Alice/Photos/2026/1", "/Alice/Photos/x", "/Alice/Photos/2026/02/other.jpg", "/Bob/Photos"))
            assertError(Error.NOT_FOUND, () -> files.attributes(missing));
        assertError(Error.NOT_A_DIRECTORY, () -> files.attributes("/Alice/Photos/2026/02/photo.jpg/x"));
    }

    /**
     * Reads a photo in parts, and tries to change it. Verifies the content, that nothing can
     * be changed, and that the photo disappears when it is deleted.
     */
    @Test
    void photosAreReadOnly() {
        add(1, "2026-12-10T12:00:00Z");
        byte[] photo = TestPhotos.photo(1);
        String path = "/Alice/Photos/2026/12/photo.jpg";
        var attributes = files.attributes(path);
        assertEquals(photo.length, attributes.size());
        assertEquals(0444, attributes.mode());

        long handle = files.open(path, false, false);
        assertEquals(attributes, files.attributes(handle));
        assertArrayEquals(photo, files.read(handle, 0, 100_000));
        assertArrayEquals(Arrays.copyOfRange(photo, 4500, 5000), files.read(handle, 4500, 1000));
        assertEquals(0, files.read(handle, photo.length, 10).length);

        for (Executable change : List.<Executable>of(() -> files.open(path, true, false),
                () -> files.write(handle, 0, ByteBuffer.allocate(1)), () -> files.truncate(path, 0),
                () -> files.truncate(handle, 0), () -> files.deleteFile(path),
                () -> files.rename(path, "/Alice/Photos/2026/12/other.jpg", true),
                () -> files.create("/Alice/Photos/new.jpg", 0644), () -> files.createDirectory("/Alice/Photos/new"),
                () -> files.deleteDirectory("/Alice/Photos/2026"), () -> files.setMode(path, 0777),
                () -> files.setModificationTime(path, 0)))
            assertError(Error.ACCESS_DENIED, change);

        var hash = TestPhotos.hash(photo);
        device.photos.delete(alice, List.of(hash));
        files.invalidate();
        assertError(Error.NOT_FOUND, () -> files.attributes(path));
        // still in the recycle bin, thus the application can continue
        assertArrayEquals(photo, files.read(handle, 0, photo.length));
        files.release(handle);
        assertError(Error.BAD_HANDLE, () -> files.read(handle, 0, 1));
    }

    /**
     * Creates a folder named like the directory with the photos. Verifies that it gets another
     * name, and that it is still accessible.
     */
    @Test
    void folderIsNamedPhotos() {
        TestSharedFolders.create(device, alice, "Photos");
        assertEquals(List.of("Photos (2)", "Photos"), names("/Alice"));
        files.createDirectory("/Alice/Photos (2)/Summer");
        assertEquals(List.of("Summer"), names("/Alice/Photos (2)"));
        assertNotEquals(files.attributes("/Alice/Photos").inode(), files.attributes("/Alice/Photos (2)").inode());
    }

    /**
     * Another device adds photos of two months, and this one has only retrieved the first.
     * Verifies that only the photo stored here is shown, as an application creating
     * thumbnails would download all of them otherwise.
     */
    @Test
    void onlyStoredPhotosAreShown() {
        var other = new Replica(PhotoKeep.ALL);
        var stored = files(other.device);
        add(1, "2026-11-10T12:00:00Z");
        other.sync(replicas.get(0));
        assertEquals(List.of(), names(stored, "/Alice/Photos"));
        other.retrieve();
        add(2, "2026-12-10T12:00:00Z");
        other.sync(replicas.get(0));
        stored.invalidate();
        assertEquals(List.of("11"), names(stored, "/Alice/Photos/2026"));
        assertEquals(List.of("photo.jpg"), names(stored, "/Alice/Photos/2026/11"));
        assertEquals(List.of("11", "12"), names("/Alice/Photos/2026"));
    }
}
