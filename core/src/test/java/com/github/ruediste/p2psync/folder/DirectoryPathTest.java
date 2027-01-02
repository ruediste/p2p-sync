package com.github.ruediste.p2psync.folder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;

/** Tests keeping the position in a folder while its directories change. */
class DirectoryPathTest {
    @TempDir
    Path tempDir;

    private final Device device = new Device();
    private ProfileId alice;
    private FullGuid folder;
    private FullGuid a;
    private FullGuid b;
    /** The path {@code a/b/c}. */
    private DirectoryPath path;

    @BeforeEach
    void setUp() {
        device.start(tempDir.resolve("device.db").toString());
        alice = device.createProfile("Alice");
        folder = TestSharedFolders.create(device, alice, "Documents");
        a = create(SharedFolderStore.ROOT, "a");
        b = create(a, "b");
        create(b, "c");
        path = DirectoryPath.ROOT;
        for (int i = 0; i < 3; i++)
            path = path.child(device.read(() -> files().list(path.directory(), -1, 1)).getFirst());
    }

    @AfterEach
    void tearDown() {
        device.close();
    }

    private SharedFolderStore files() {
        return device.findFolder(folder).files;
    }

    private FullGuid create(FullGuid parent, String name) {
        return device.modify(() -> files().createDirectory(alice, parent, name));
    }

    private DirectoryPath existing() {
        return device.read(() -> path.existing(files()));
    }

    private static String describe(DirectoryPath path) {
        return String.join("/", path.parts().stream().map(DirectoryPath.Part::name).toList());
    }

    /** Goes up from a nested directory. Verifies each path, and that this ends at the root directory. */
    @Test
    void parentsAreReached() {
        assertEquals("a/b/c", describe(path));
        assertEquals("c", path.name());
        assertEquals(path, existing());
        assertEquals("a/b", describe(path.parent()));
        assertEquals(b, path.parent().directory());
        assertEquals(path.first(1), path.parent().parent());
        assertEquals(DirectoryPath.ROOT, path.first(0));
        assertEquals(DirectoryPath.ROOT, DirectoryPath.ROOT.parent());
        assertEquals(SharedFolderStore.ROOT, DirectoryPath.ROOT.directory());
        assertTrue(DirectoryPath.ROOT.isRoot());
    }

    /**
     * Deletes the parent of the directory, and then everything. Verifies that the nearest
     * directory which still exists is found, and finally the root directory.
     */
    @Test
    void nearestParentIsFoundAfterDeletion() {
        device.modify(() -> files().delete(alice, b));
        assertEquals(List.of(new DirectoryPath.Part(a, "a")), existing().parts());
        device.modify(() -> files().delete(alice, a));
        assertEquals(DirectoryPath.ROOT, existing());
    }

    /**
     * Moves and renames a parent. Verifies that the directory remains, with its new path,
     * and that the new name of a parent is used after deleting the directory.
     */
    @Test
    void movedDirectoryIsFollowed() {
        device.modify(() -> files().move(alice, b, SharedFolderStore.ROOT, "moved"));
        assertEquals(path.directory(), existing().directory());
        assertEquals("moved/c", describe(existing()));
        device.modify(() -> files().delete(alice, path.directory()));
        assertEquals("moved", describe(existing()));
    }
}
