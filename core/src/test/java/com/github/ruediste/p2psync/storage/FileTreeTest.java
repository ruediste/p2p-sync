package com.github.ruediste.p2psync.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.ShortGuid;

class FileTreeTest {
    @TempDir
    Path tempDir;

    private DataStorage storage;
    private FileTree tree;
    private ShortGuid root;
    private ShortGuid folder;
    private ShortGuid file;

    @BeforeEach
    void setUp() {
        storage = new DataStorage();
        storage.open(tempDir.resolve("files.db").toString());
        tree = new FileTree(storage);
        root = FileTree.ROOT;
        folder = guid(2);
        file = guid(3);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    /**
     * Creates, renames, moves and deletes entries, and compares the listings, the
     * lookups and the modification times of the directories.
     */
    @Test
    void directoryOperations() {
        assertTrue(tree.create(root, folder, "folder", true, false, 1));
        assertTrue(tree.create(folder, file, "note.txt", false, true, 2));
        assertEquals(List.of("folder"), names(root));
        assertEquals(List.of("note.txt"), names(folder));
        assertEquals(new FileTree.Entry(file, folder, 0, false, true, 0, 2, 2), tree.lookup(folder, "note.txt"));
        assertEquals(2, tree.get(folder).modificationTime());

        ShortGuid otherFolder = guid(4);
        tree.create(root, otherFolder, "other", true, false, 3);
        assertTrue(tree.move(file, otherFolder, "renamed.txt", 4));
        assertEquals(List.of(), names(folder));
        assertEquals(List.of("renamed.txt"), names(otherFolder));
        assertEquals(file, tree.lookup(otherFolder, "renamed.txt").guid());
        assertEquals(4, tree.get(folder).modificationTime());
        assertEquals(4, tree.get(otherFolder).modificationTime());
        assertEquals(2, tree.get(file).modificationTime());
        checkConsistent();

        assertTrue(tree.delete(otherFolder, 5));
        assertEquals(List.of("folder"), names(root));
        assertNull(tree.get(file));
        assertFalse(tree.delete(file, 6));
        checkConsistent();
    }

    /**
     * Verifies sparse writes preserve existing bytes, zero-fill gaps, persist
     * through the tree root offset, and store/read data beyond the inline
     * threshold.
     */
    @Test
    void readsAndWritesInlineAndExtentData() {
        tree.create(root, file, "data.bin", false, false, 1);
        tree.write(file, 2, new byte[] { 7, 8 });
        assertArrayEquals(new byte[] { 0, 0, 7, 8 }, tree.read(file));
        assertArrayEquals(new byte[] { 7, 8 }, tree.read(file, 2, 8));
        assertArrayEquals(new byte[] { 0, 7 }, tree.read(file, 1, 2));

        byte[] large = new byte[40_000];
        for (int index = 0; index < large.length; index++)
            large[index] = (byte) (index * 31);
        tree.write(file, 0, large);
        assertArrayEquals(large, tree.read(file));

        byte[] patch = new byte[] { 11, 12, 13 };
        tree.write(file, 8190, patch);
        System.arraycopy(patch, 0, large, 8190, patch.length);
        assertArrayEquals(large, tree.read(file));
        assertArrayEquals(Arrays.copyOfRange(large, 8188, 8198), tree.read(file, 8188, 10));

        tree.truncate(file, 25_000);
        large = Arrays.copyOf(large, 25_000);
        assertArrayEquals(large, tree.read(file));
        tree.truncate(file, 42_000);
        large = Arrays.copyOf(large, 42_000);
        assertArrayEquals(large, tree.read(file));

        tree.truncate(file, 9000);
        large = Arrays.copyOf(large, 9000);
        assertArrayEquals(large, tree.read(file));
        tree.truncate(file, 9005);
        large = Arrays.copyOf(large, 9005);
        assertArrayEquals(large, tree.read(file));

        FileTree reopened = new FileTree(storage, tree.getRootOffset());
        assertArrayEquals(large, reopened.read(file));
    }

    /**
     * Makes changes which are not possible, such as moving a directory below
     * itself.
     * They return false and leave the tree as it is, while invalid names are
     * refused.
     */
    @Test
    void impossibleChanges() {
        ShortGuid inner = guid(4);
        tree.create(root, folder, "folder", true, false, 1);
        tree.create(folder, inner, "inner", true, false, 1);
        tree.create(root, file, "file", false, false, 1);
        long before = tree.getRootOffset();
        assertFalse(tree.move(folder, folder, "folder", 2));
        assertFalse(tree.move(folder, inner, "folder", 2));
        assertFalse(tree.move(folder, file, "folder", 2));
        assertFalse(tree.move(guid(99), root, "missing", 2));
        assertFalse(tree.move(root, folder, "root", 2));
        assertFalse(tree.delete(root, 2));
        assertFalse(tree.create(guid(99), guid(5), "new", false, false, 2));
        assertFalse(tree.create(file, guid(5), "new", false, false, 2));
        for (String name : List.of("", ".", "..", "bad/name", "a\0b", "\uD800", "x".repeat(256)))
            assertThrows(IllegalArgumentException.class, () -> tree.move(file, root, name, 2));
        assertEquals(before, tree.getRootOffset());
    }

    /**
     * Adds entries with equal names. All but the first one are shown with a number,
     * which skips names used by other entries. Every shown name finds its entry.
     */
    @Test
    void equalNamesAreNumbered() {
        var names = List.of("a.txt", "a.txt", "a (2).txt", "a.txt", ".git", ".git", "b", "b", "b (2)", "b (2)");
        for (int i = 0; i < names.size(); i++)
            tree.create(root, guid(10 + i), names.get(i), false, false, 1);
        assertEquals(List.of("a.txt", "a (3).txt", "a (2).txt", "a (4).txt", ".git", ".git (2)", "b", "b (3)", "b (2)",
                "b (2) (2)"), names(root));
        for (var entry : tree.list(root, -1, 100)) {
            assertEquals(entry.entry(), tree.lookup(root, entry.name()));
            assertEquals(entry.name(), tree.name(entry.entry()));
        }
        assertNull(tree.lookup(root, "a (5).txt"));
        assertNull(tree.lookup(root, "a (1).txt"));

        tree.delete(guid(10), 2);
        assertEquals("a.txt", tree.name(tree.get(guid(11))));
        checkConsistent();
    }

    /**
     * Removes each entry of the tree in turn, as if another device had not transferred
     * it. The check of the other entries has to notice it.
     */
    @Test
    void checkFindsMissingEntries() {
        tree.create(root, folder, "folder", true, false, 1);
        tree.create(folder, file, "file", false, false, 1);
        tree.write(file, 0, new byte[] { 1, 2, 3 });
        checkConsistent();
        // referenced, so it is not changed in place
        storage.incrementRefCount(new BlockType.BlockRef(tree.getRootOffset(), FileTree.CONFIG.blockType));
        storage.commit();
        var keys = keys();
        for (byte[] missing : keys) {
            // without the content, there is a hole
            if (FileTree.isDataKey(missing) || FileTree.guidOf(missing).equals(root) && FileTree.offsetOf(missing) == 0
                    && missing[ShortGuid.LENGTH] == 0)
                continue;
            var raw = new BTree<>(storage, FileTree.CONFIG, tree.getRootOffset());
            raw.remove(missing);
            var damaged = new FileTree(storage, raw.rootOffset);
            assertFalse(keys.stream().filter(key -> key != missing).allMatch(damaged::isValid),
                    () -> "missing " + Arrays.toString(missing));
        }
    }

    /**
     * Persists two roots and reopens them to verify extent references preserve both
     * file versions.
     */
    @Test
    void extentSnapshotsSurviveCommitAndReopen() {
        tree.create(root, file, "snapshot.bin", false, false, 1);
        byte[] original = new byte[40_000];
        Arrays.fill(original, (byte) 17);
        tree.write(file, 0, original);
        long snapshotRoot = tree.getRootOffset();
        storage.incrementRefCount(new BlockType.BlockRef(snapshotRoot, FileTree.CONFIG.blockType));
        storage.commit();

        byte[] changed = original.clone();
        changed[8190] = 42;
        tree.write(file, 8190, new byte[] { 42 });
        long liveRoot = tree.getRootOffset();
        storage.incrementRefCount(new BlockType.BlockRef(liveRoot, FileTree.CONFIG.blockType));
        storage.commit();
        storage.close();
        storage.open(tempDir.resolve("files.db").toString());

        assertArrayEquals(original, new FileTree(storage, snapshotRoot).read(file));
        assertArrayEquals(changed, new FileTree(storage, liveRoot).read(file));
    }

    /**
     * Adds many names to a directory, lists them in pages and finds them by name.
     */
    @Test
    void manyNames() {
        tree.create(root, folder, "folder", true, false, 1);
        for (int index = 0; index < 1000; index++)
            tree.create(folder, guid(1000 + index), "entry-" + index, false, false, 1);

        long last = -1;
        for (int index = 0; index < 1000; index += 100) {
            var page = tree.list(folder, last, 100);
            assertEquals(100, page.size());
            assertEquals("entry-" + index, page.getFirst().name());
            last = page.getLast().entry().index();
        }
        assertEquals(List.of(), tree.list(folder, last, 100));
        assertEquals(guid(1789), tree.lookup(folder, "entry-789").guid());
        tree.delete(guid(1789), 2);
        assertNull(tree.lookup(folder, "entry-789"));
        assertEquals(999, names(folder).size());
        checkConsistent();
        tree.delete(folder, 3);
        assertEquals(1, keys().size()); // the root directory
    }

    private List<String> names(ShortGuid directory) {
        return tree.list(directory, -1, Integer.MAX_VALUE).stream().map(FileTree.DirectoryEntry::name).toList();
    }

    private List<byte[]> keys() {
        var result = new ArrayList<byte[]>();
        for (byte[] key = tree.higherKey(null); key != null; key = tree.higherKey(key))
            result.add(key);
        return result;
    }

    private void checkConsistent() {
        for (byte[] key : keys())
            assertTrue(tree.isValid(key), () -> Arrays.toString(key));
    }

    private static ShortGuid guid(long counter) {
        return new ShortGuid(7, counter);
    }
}
