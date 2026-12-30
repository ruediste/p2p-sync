package com.github.ruediste.p2psync.folder;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystemException;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;

/**
 * Tests accessing files without mounting the folders, as done by Android: using
 * ids instead of paths, and streams instead of files.
 */
class SharedFolderAccessTest {
    @TempDir
    Path tempDir;
    private Device device = new Device();
    private ProfileId alice;
    private FullGuid folder;
    private FullGuid file;

    @BeforeEach
    void setUp() throws Exception {
        device.start(tempDir.resolve("device.db").toString());
        alice = device.createProfile("Alice");
        folder = TestSharedFolders.create(device, alice, "Documents");
        file = device.folders.addFile(alice, folder, SharedFolderStore.ROOT, "a.txt", false, 1000,
                new ByteArrayInputStream(bytes("hello")));
    }

    @AfterEach
    void tearDown() {
        device.close();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private String content() throws Exception {
        var out = new ByteArrayOutputStream();
        device.folders.writeFile(folder, file, out);
        return out.toString(StandardCharsets.UTF_8);
    }

    /**
     * Reads and changes a file by its id. Verifies the content before and after
     * recording the changes, and that no open file remains.
     */
    @Test
    void fileIsChangedById() throws Exception {
        assertEquals("hello", content());
        var access = new SharedFolderAccessAppCtrl(device);
        long handle = access.files.open(alice, folder, file, true, false);
        access.opened();
        assertArrayEquals(bytes("ello"), access.files.read(handle, 1, 100));
        access.files.write(handle, 5, ByteBuffer.wrap(bytes(" world")));
        assertEquals(11, access.files.attributes(handle).size());
        access.files.flush(handle);
        assertEquals("hello world", content());
        access.files.release(handle);
        assertFalse(access.files.hasOpenFiles());

        long truncated = access.files.open(alice, folder, file, true, true);
        access.files.release(truncated);
        assertEquals("", content());
    }

    /**
     * Lists the size of a file repeatedly while another thread writes and closes
     * it. Verifies that the size never returns to a previous one, as the changes
     * have to be visible also while they are being recorded.
     */
    @Test
    void changesRemainVisibleWhileClosing() throws Exception {
        var files = new SharedFolderAccessAppCtrl(device).files;
        var writer = CompletableFuture.runAsync(() -> {
            for (int size = 6; size <= 300; size++) {
                long handle = files.open(alice, folder, file, true, false);
                files.write(handle, size - 1, ByteBuffer.wrap(new byte[1]));
                files.release(handle);
            }
        });
        long last = 0;
        while (!writer.isDone()) {
            long size = device.read(() -> {
                var unit = device.findFolder(folder);
                return files.attributes(alice, unit, unit.files.get(file)).size();
            });
            assertTrue(size >= last, last + " became " + size);
            last = size;
        }
        writer.get();
        assertEquals(300, content().length());
    }

    /**
     * Closes the device while a changed file is open. Verifies that the change is
     * available when the device is started again.
     */
    @Test
    void openFilesAreRecordedWhenClosing() throws Exception {
        var access = new SharedFolderAccessAppCtrl(device);
        long handle = access.files.open(alice, folder, file, true, false);
        access.files.write(handle, 0, ByteBuffer.wrap(bytes("J")));
        device.close();
        device = new Device();
        device.start(tempDir.resolve("device.db").toString());
        assertEquals("Jello", content());
    }

    /** Verifies that other profiles, directories and missing files are refused. */
    @Test
    void accessIsChecked() {
        var files = new SharedFolderAccessAppCtrl(device).files;
        var bob = device.createProfile("Bob");
        assertThrows(VirtualFileSystemException.class, () -> files.open(bob, folder, file, false, false));
        assertThrows(VirtualFileSystemException.class,
                () -> files.open(alice, folder, SharedFolderStore.ROOT, false, false));
        device.modify(() -> device.findFolder(folder).files.delete(alice, file));
        assertThrows(VirtualFileSystemException.class, () -> files.open(alice, folder, file, false, false));
        assertTrue(!files.hasOpenFiles());
    }
}
