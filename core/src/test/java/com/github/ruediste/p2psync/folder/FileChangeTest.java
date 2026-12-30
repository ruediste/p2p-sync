package com.github.ruediste.p2psync.folder;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/** Tests collecting changes of a file. */
class FileChangeTest {
    @TempDir
    Path tempDir;

    private final Device device = new Device();
    private ProfileId alice;
    private FullGuid folder;
    private FullGuid file;

    @BeforeEach
    void setUp() {
        device.start(tempDir.resolve("device.db").toString());
        alice = device.createProfile("Alice");
        folder = device.folders.create(alice, "folder");
        file = device.modify(() -> TestSharedFolders.createFile(unit(), alice, SharedFolderStore.ROOT, "file",
                new byte[0]));
    }

    @AfterEach
    void tearDown() {
        assertNull(device.blockedBy());
        device.close();
    }

    private SharedFolderSyncUnit unit() {
        return device.findFolder(folder);
    }

    private byte[] content() {
        return device.read(() -> unit().files.read(file, 0, Integer.MAX_VALUE));
    }

    /**
     * Makes random writes and truncations, with little memory available. After each
     * one, reads a random part, and compares it to an array to which the same change
     * was made. Sometimes stores or records the change.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void randomChanges() {
        var random = new Random(1);
        var limit = new FileChange.MemoryLimit(300_000);
        var change = new FileChange(device, folder, limit);
        byte[] expected = new byte[0];
        for (int i = 0; i < 2000; i++) {
            int offset = random.nextInt(random.nextInt(5) == 0 ? 500_000 : expected.length + 1);
            switch (random.nextInt(20)) {
                case 0 -> {
                    int size = random.nextInt(4) == 0 ? 0 : offset;
                    if (!change.truncate(size)) {
                        change.record(alice, file);
                        assertTrue(change.truncate(size));
                    }
                    expected = Arrays.copyOf(expected, size);
                }
                case 1 -> change.store();
                case 2 -> {
                    change.record(alice, file);
                    assertTrue(change.isEmpty());
                }
                default -> {
                    byte[] data = new byte[random.nextInt(random.nextInt(10) == 0 ? 400_000 : 1000)];
                    random.nextBytes(data);
                    int position = random.nextBoolean() ? expected.length : offset;
                    change.write(position, data);
                    if (data.length > 0)
                        expected = Arrays.copyOf(expected, Math.max(expected.length, position + data.length));
                    System.arraycopy(data, 0, expected, Math.min(position, expected.length - data.length), data.length);
                }
            }
            int from = random.nextInt(expected.length + 10);
            int length = random.nextInt(100_000);
            assertArrayEquals(from >= expected.length ? new byte[0]
                    : Arrays.copyOfRange(expected, from, Math.min(expected.length, from + length)),
                    change.read(file, from, length));
            assertTrue(limit.used() <= 300_000, () -> "used " + limit.used());
        }
        change.record(alice, file);
        assertArrayEquals(expected, content());
        assertEquals(0, limit.used());
    }

    /**
     * Writes a file in pieces of 4 KiB. Verifies that a single operation is
     * recorded, using few transactions, and that its hash is correct.
     */
    @Test
    void consecutiveWritesAreCombined() {
        byte[] content = new byte[9_000_000];
        new Random(2).nextBytes(content);
        var commits = new AtomicInteger();
        TestDevices.failCommits(device, () -> {
            commits.incrementAndGet();
            return false;
        });
        int before = device.read(() -> TestSyncUnits.operations(unit()).size());
        var change = device.folders.newChange(folder);
        for (int offset = 0; offset < content.length; offset += 4096)
            change.write(offset, Arrays.copyOfRange(content, offset, Math.min(content.length, offset + 4096)));
        assertArrayEquals(new byte[0], content());
        change.record(alice, file);
        assertArrayEquals(content, content());
        assertTrue(commits.get() <= 6, commits + " transactions");
        var operations = device.read(() -> TestSyncUnits.operations(unit()));
        assertEquals(before + 1, operations.size());
        assertTrue(device.read(() -> TestSyncUnits.isValid(unit(), operations.getLast())));
    }

    /**
     * Makes more scattered writes than an operation can contain. The change has to be
     * recorded in between.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void numberOfRangesIsLimited() {
        var change = device.folders.newChange(folder);
        for (int i = 0; i < SharedFolderOperations.MAX_RANGES; i++)
            change.write(2L * i, new byte[] { 1 });
        long next = 2L * SharedFolderOperations.MAX_RANGES;
        assertFalse(change.canWrite(next));
        assertTrue(change.canWrite(next - 1)); // continues the last range
        change.record(alice, file);
        assertTrue(change.canWrite(next));
        assertArrayEquals(new byte[] { 1, 0, 1, 0 }, device.read(() -> unit().files.read(file, 0, 4)));
        assertEquals(next - 1, content().length);
    }

    /** Deletes the file while data is collected. The data is kept until discarded. */
    @Test
    void fileIsDeleted() {
        var change = device.folders.newChange(folder);
        change.write(0, new byte[3_000_000]);
        device.modify(() -> unit().files.delete(alice, file));
        assertThrows(NoSuchElementException.class, () -> change.record(alice, file));
        assertFalse(change.isEmpty());
        change.discard();
        assertTrue(change.isEmpty());
    }
}
