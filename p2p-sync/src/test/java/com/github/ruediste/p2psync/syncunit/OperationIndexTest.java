package com.github.ruediste.p2psync.syncunit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.storage.StorageCheck.BlockKind;

class OperationIndexTest {
    private static final int HANDLE_ID = 1;

    @TempDir
    Path tempDir;

    private Path file;
    private DataStorage storage;
    private DataStorage.RootRefHandle<BTree.NodeBlock> handle;
    private OperationIndex index;

    @BeforeEach
    void setUp() {
        file = tempDir.resolve("index.db");
        open(true);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    private void open(boolean format) {
        storage = new DataStorage();
        handle = storage.getRootRefHandle(HANDLE_ID, Area.META, OperationIndex.BLOCK_TYPE);
        if (format)
            storage.format(file.toString());
        else
            storage.open(file.toString());
        index = new OperationIndex(storage, handle.blockOffset);
    }

    private void commit() {
        handle.blockOffset = index.rootOffset();
        storage.commit();
    }

    private StorageCheck.Report closeAndCheck() {
        storage.close();
        var checkStorage = new DataStorage();
        checkStorage.getRootRefHandle(HANDLE_ID, Area.META, OperationIndex.BLOCK_TYPE);
        return StorageCheck.check(checkStorage, file.toString());
    }

    private static OperationId op(long clock, int nodeSeed) {
        byte[] bytes = new byte[NodeId.LENGTH];
        Arrays.fill(bytes, (byte) nodeSeed);
        return new OperationId(clock, NodeId.fromBytes(bytes));
    }

    private Set<OperationId> ids() {
        var result = new HashSet<OperationId>();
        index.ids().forEach(result::add);
        return result;
    }

    /**
     * Maps names to operations, replaces the operation of a name and removes a
     * name. After each step the lookups return the current operation or null, and
     * the listed operations are exactly the ones still referenced by a name.
     */
    @Test
    void namesMapToTheirCurrentOperation() {
        assertTrue(index.isEmpty());
        assertNull(index.get("a"));

        index.put("a", op(1, 1));
        index.put("b", op(2, 2));
        assertEquals(op(1, 1), index.get("a"));
        assertTrue(index.contains("b"));
        assertEquals(Set.of(op(1, 1), op(2, 2)), ids());

        index.put("a", op(3, 1));
        assertEquals(op(3, 1), index.get("a"));
        assertEquals(Set.of(op(3, 1), op(2, 2)), ids());

        assertTrue(index.remove("b"));
        assertFalse(index.remove("b"));
        assertFalse(index.contains("b"));
        assertEquals(Set.of(op(3, 1)), ids());
        assertFalse(index.isEmpty());
    }

    /**
     * Uses very long and non-ASCII names, which cannot be B-tree keys directly, and
     * enough names to split B-tree nodes. Every name must be found again, a
     * different name that only shares a long prefix must not be, and after
     * removing all names the tree is empty and the storage check is clean.
     */
    @Test
    void namesOfAnyLengthAndManyNamesAreSupported() {
        String longName = "x".repeat(5000);
        index.put(longName, op(1, 1));
        index.put("grüße \u2603", op(2, 1));
        int count = 600;
        for (int i = 0; i < count; i++)
            index.put("item-" + i, op(10 + i, 2));
        commit();

        assertEquals(op(1, 1), index.get(longName));
        assertNull(index.get(longName + "y"));
        assertEquals(op(2, 1), index.get("grüße \u2603"));
        for (int i = 0; i < count; i++)
            assertEquals(op(10 + i, 2), index.get("item-" + i));
        assertEquals(count + 2, ids().size());

        index.remove(longName);
        index.remove("grüße \u2603");
        for (int i = 0; i < count; i++)
            assertTrue(index.remove("item-" + i));
        commit();
        assertTrue(index.isEmpty());

        var report = closeAndCheck();
        assertTrue(report.isOk(), () -> String.join("\n", report.errors));
        assertEquals(0, report.stats.get(Area.META).blocks(BlockKind.UNREFERENCED));
    }

    /** Commits an index, reopens the file and verifies the entries come back from the stored root. */
    @Test
    void indexSurvivesReopen() {
        index.put("a", op(1, 1));
        index.put("b", op(2, 2));
        commit();
        storage.close();

        open(false);
        assertEquals(op(1, 1), index.get("a"));
        assertEquals(op(2, 2), index.get("b"));
        assertEquals(Set.of(op(1, 1), op(2, 2)), ids());

        var report = closeAndCheck();
        assertTrue(report.isOk(), () -> String.join("\n", report.errors));
        assertEquals(0, report.stats.get(Area.META).blocks(BlockKind.UNREFERENCED));
    }
}
