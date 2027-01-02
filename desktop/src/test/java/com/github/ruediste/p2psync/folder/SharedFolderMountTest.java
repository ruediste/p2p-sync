package com.github.ruediste.p2psync.folder;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.fuse.FuseMount;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/**
 * Tests the file system by accessing a real mount using {@code java.nio}.
 * Skipped if FUSE is not available.
 */
class SharedFolderMountTest {
    @TempDir
    Path tempDir;

    private final List<Device> devices = new ArrayList<>();
    private Device device;
    private SharedFolderMountAppCtrl folderMount;
    private ProfileId alice;
    private FullGuid folder;
    /** The folder within the mounted file system. */
    private Path root;

    @BeforeEach
    void setUp() {
        assumeTrue(FuseMount.unavailableReason().isEmpty(), () -> FuseMount.unavailableReason().get());
        device = start("device");
        folderMount = new SharedFolderMountAppCtrl(device);
        alice = device.createProfile("Alice");
        folder = TestSharedFolders.create(device, alice, "Documents");
        mount();
    }

    private void mount() {
        folderMount.configure(tempDir.resolve("mount"));
        assertEquals(Optional.empty(), folderMount.problem());
        root = tempDir.resolve("mount/Alice/Documents");
    }

    private Device start(String name) {
        var result = new Device();
        devices.add(result);
        result.start(tempDir.resolve(name + ".db").toString());
        return result;
    }

    @AfterEach
    void tearDown() {
        for (Device closing : devices) {
            assertNull(closing.haltedBy());
            closing.close();
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, tempDir.resolve(
                    closing == device ? "device.db" : "other.db").toString());
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
        assertFalse(root != null && Files.exists(root));
    }

    private SharedFolderSyncUnit unit(Device of) {
        return (SharedFolderSyncUnit) of.findAnyUnit(folder);
    }

    private SharedFolderEntry entry(String name) {
        return device.read(() -> unit(device).files.lookup(SharedFolderStore.ROOT, name));
    }

    private int operationCount() {
        return device.read(() -> TestSyncUnits.operations(unit(device)).size());
    }

    private static byte[] random(int seed, int length) {
        byte[] result = new byte[length];
        new Random(seed).nextBytes(result);
        return result;
    }

    private static List<String> names(Path directory) throws IOException {
        try (var children = Files.list(directory)) {
            return children.map(child -> child.getFileName().toString()).sorted().toList();
        }
    }

    /**
     * Performs each kind of file operation once, also the ones which have to fail.
     * Verifies the result by the file system and in the folder.
     */
    @Test
    void filesAndDirectoriesAreChanged() throws Exception {
        assertEquals(List.of("Alice"), names(tempDir.resolve("mount")));
        assertEquals(List.of("Documents", "Photos"), names(tempDir.resolve("mount/Alice")));
        assertThrows(AccessDeniedException.class, () -> Files.createDirectory(tempDir.resolve("mount/Bob")));

        Path file = Files.writeString(root.resolve("ä b.txt"), "Hello");
        assertEquals("Hello", Files.readString(file));
        Files.writeString(file, " World", StandardOpenOption.APPEND);
        assertEquals("Hello World", Files.readString(file));
        assertEquals(11, entry("ä b.txt").size());
        Files.writeString(file, "x");
        assertEquals(1, Files.size(file));
        assertThrows(FileAlreadyExistsException.class, () -> Files.createFile(file));
        assertThrows(NoSuchFileException.class, () -> Files.readString(root.resolve("missing")));
        assertThrows(FileSystemException.class, () -> Files.createFile(root.resolve("x".repeat(256))));
        assertThrows(FileSystemException.class, () -> Files.createSymbolicLink(root.resolve("link"), file));

        assertFalse(Files.isExecutable(file));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertTrue(Files.isExecutable(file));
        assertTrue(entry("ä b.txt").executable());
        var time = FileTime.from(Instant.ofEpochSecond(1_000_000_000L, 123_456_789));
        Files.getFileAttributeView(file, BasicFileAttributeView.class).setTimes(time, null, null);
        assertEquals(1_000_000_000_123_456_789L, entry("ä b.txt").modificationNanos(), 1000);

        Path directory = Files.createDirectory(root.resolve("dir"));
        Path moved = Files.move(file, directory.resolve("moved"));
        assertEquals("x", Files.readString(moved));
        assertFalse(Files.exists(file));
        assertThrows(DirectoryNotEmptyException.class, () -> Files.delete(directory));
        assertThrows(FileSystemException.class, () -> Files.move(directory, directory.resolve("inner")));
        Files.move(directory, root.resolve("dir2"));
        assertEquals(List.of("moved"), names(root.resolve("dir2")));
        Files.delete(root.resolve("dir2/moved"));
        Files.delete(root.resolve("dir2"));
        assertEquals(List.of(), names(root));
        assertTrue(Files.getFileStore(root).getUsableSpace() > 0);
    }

    /**
     * Lists a directory with more entries than fit into a page, and deletes them
     * while listing. Verifies that each entry is returned once, and that the inode
     * numbers are different and remain the same after mounting again.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void largeDirectoryIsListed() throws Exception {
        device.modify(() -> {
            for (int i = 0; i < 300; i++)
                unit(device).files.createDirectory(alice, SharedFolderStore.ROOT, "directory with a long name " + i);
        });
        assertEquals(300, new HashSet<>(names(root)).size());
        var inodes = inodes();
        assertEquals(300, new HashSet<>(inodes.values()).size());
        folderMount.stop();
        folderMount.start();
        assertEquals(inodes, inodes());
        try (var children = Files.newDirectoryStream(root)) {
            for (Path child : children)
                Files.delete(child);
        }
        assertEquals(List.of(), names(root));
    }

    private Map<String, Object> inodes() throws IOException {
        var result = new HashMap<String, Object>();
        for (String name : names(root))
            result.put(name, Files.getAttribute(root.resolve(name), "unix:ino"));
        return result;
    }

    /**
     * Performs random operations on the mount and on a normal directory. Verifies
     * that both succeed or fail, and that the content is the same, also after
     * mounting again.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void randomOperationsMatchNormalDirectory() throws Exception {
        Path expected = Files.createDirectory(tempDir.resolve("expected"));
        var random = new Random(1);
        for (int i = 0; i < 3000; i++) {
            long seed = random.nextLong();
            int step = i;
            assertEquals(succeeds(expected, seed), succeeds(root, seed), () -> "step " + step);
            if (i % 200 == 0)
                assertEquals(describe(expected), describe(root), () -> "step " + step);
        }
        String state = describe(expected);
        assertEquals(state, describe(root));
        folderMount.stop();
        folderMount.start();
        assertEquals(state, describe(root));
    }

    private static Path randomPath(Path base, Random random) {
        String name = "n" + random.nextInt(6);
        return random.nextInt(3) == 0 ? base.resolve(name) : randomPath(base.resolve("n" + random.nextInt(3)), random);
    }

    private static boolean succeeds(Path base, long seed) {
        var random = new Random(seed);
        Path path = randomPath(base, random);
        try {
            switch (random.nextInt(9)) {
                case 0, 1 -> Files.createDirectory(path);
                case 2 -> Files.write(path, random(random.nextInt(), random.nextInt(200_000)));
                case 3 -> Files.delete(path);
                case 4 -> Files.move(path, randomPath(base, random));
                case 5 -> Files.move(path, randomPath(base, random), StandardCopyOption.ATOMIC_MOVE);
                case 6 -> Files.write(path, random(random.nextInt(), random.nextInt(10_000)),
                        StandardOpenOption.APPEND);
                default -> {
                    try (var channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                        for (int i = 0; i < 10; i++) {
                            if (random.nextInt(4) == 0)
                                channel.truncate(random.nextInt(300_000));
                            else
                                channel.write(ByteBuffer.wrap(random(random.nextInt(), random.nextInt(20_000))),
                                        random.nextInt(300_000));
                        }
                    }
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String describe(Path base) throws IOException {
        var result = new StringBuilder();
        try (var paths = Files.walk(base)) {
            for (Path path : paths.sorted().toList())
                result.append(base.relativize(path)).append(Files.isDirectory(path) ? ""
                        : " " + Files.size(path) + " " + Arrays.hashCode(Files.readAllBytes(path))).append('\n');
        }
        return result.toString();
    }

    /**
     * Copies a large file. Verifies that this takes few transactions, and results
     * in
     * a single operation after creating the file.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void copyingLargeFileIsSingleOperation() throws Exception {
        byte[] content = random(1, 100_000_000);
        Path source = Files.write(tempDir.resolve("source"), content);
        int before = operationCount();
        var commits = new AtomicInteger();
        TestDevices.failCommits(device, () -> {
            commits.incrementAndGet();
            return false;
        });
        Files.copy(source, root.resolve("copy"));
        assertEquals(before + 2, operationCount());
        // one for each block of 2 MiB, unless the computer is so slow that there is a
        // pause
        assertTrue(commits.get() < 60, commits + " transactions");
        assertEquals(-1, Files.mismatch(source, root.resolve("copy")));
        assertTrue(device.read(() -> TestSyncUnits.isValid(unit(device),
                TestSyncUnits.operations(unit(device)).getLast())));
    }

    /**
     * Keeps a file open while writing. Verifies that others see the data already,
     * that forcing the data records it, and that the modification time does not
     * change when closing.
     */
    @Test
    void openFileIsVisibleAndRecordedOnForce() throws Exception {
        Path file = root.resolve("file");
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            int before = operationCount();
            channel.write(ByteBuffer.wrap("abc".getBytes()));
            assertEquals("abc", Files.readString(file));
            assertEquals(0, entry("file").size());
            assertEquals(before, operationCount());
            channel.force(true);
            assertEquals(3, entry("file").size());
            channel.write(ByteBuffer.wrap("def".getBytes()));
            var time = Files.getLastModifiedTime(file);
            channel.close();
            assertEquals(before + 2, operationCount());
            assertEquals(time, Files.getLastModifiedTime(file));
        }
        assertEquals("abcdef", Files.readString(file));
    }

    /**
     * Replaces a file by renaming a temporary one, as many applications do when
     * saving. The file and the temporary one are still open. Verifies that the id
     * of
     * the file is preserved, and that data written afterwards is added to it.
     */
    @Test
    void replacingFilePreservesId() throws Exception {
        Path file = Files.writeString(root.resolve("file"), "old");
        var id = entry("file").id();
        try (var reader = FileChannel.open(file);
                var writer = FileChannel.open(root.resolve("temp"), StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE)) {
            writer.write(ByteBuffer.wrap("new".getBytes()));
            Files.move(root.resolve("temp"), file, StandardCopyOption.ATOMIC_MOVE);
            assertEquals("new", Files.readString(file));
            writer.write(ByteBuffer.wrap("er".getBytes()));
            assertThrows(IOException.class, () -> read(reader));
        }
        assertEquals("newer", Files.readString(file));
        assertEquals(id, entry("file").id());
        assertEquals(List.of("file"), names(root));
    }

    /**
     * Makes more scattered writes than an operation can contain. Verifies the
     * content, and that several operations have been recorded.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void scatteredWritesUseSeveralOperations() throws Exception {
        Path file = Files.createFile(root.resolve("file"));
        int count = SharedFolderOperations.MAX_RANGES + 100;
        byte[] expected = new byte[(count - 1) * 10 + 1];
        int before = operationCount();
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            for (int i = 0; i < count; i++) {
                expected[i * 10] = (byte) i;
                channel.write(ByteBuffer.wrap(new byte[] { (byte) i }), i * 10);
            }
        }
        assertEquals(before + 2, operationCount());
        assertArrayEquals(expected, Files.readAllBytes(file));
    }

    /**
     * Takes part in a folder with two profiles of the device, one of them only reads it.
     * Verifies that the mount contains both profiles, that both see the folder with the
     * name they have given it, and that it can be changed in the directory of the editor
     * only.
     */
    @Test
    void readerCannotChange() throws Exception {
        var bob = device.createProfile("Bob");
        device.modify(() -> {
            unit(device).setMember(alice, bob, SharedUnitRole.VIEWER);
            device.profileSyncUnit(bob).folders.set(folder, "From Alice");
        });
        Files.writeString(root.resolve("file"), "content");
        assertEquals(List.of("Alice", "Bob"), names(tempDir.resolve("mount")));
        Path other = tempDir.resolve("mount/Bob/From Alice");
        Path file = other.resolve("file");
        assertEquals("content", Files.readString(file));
        assertThrows(AccessDeniedException.class, () -> Files.writeString(file, "changed"));
        assertThrows(AccessDeniedException.class, () -> Files.createFile(other.resolve("new")));
        assertThrows(AccessDeniedException.class, () -> Files.delete(file));
        assertThrows(AccessDeniedException.class, () -> Files.createDirectory(other.resolve("new")));
    }

    /** Adds a second device of alice which has the folder. */
    private Device startOther() {
        var other = start("other");
        TestDevices.importAndJoin(other, device.exportAccessKey(alice), device);
        other.modify(() -> other.joinFolder(folder));
        device.modify(() -> unit(device).addParticipant(unit(other).participantId, "other", alice, 1));
        assertTrue(other.modify(() -> TestSyncUnits.transferSnapshot(unit(device), unit(other))));
        sync(device, other);
        other.modify(() -> unit(other).completeJoining());
        return other;
    }

    private void sync(Device source, Device target) {
        target.modify(() -> source.read(() -> TestSyncUnits.transfer(unit(source), unit(target), Integer.MAX_VALUE)));
        target.modify(() -> TestSyncUnits.merge(unit(target)));
    }

    private static void waitFor(Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.call()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    /**
     * Changes a file on another device while it is open. Verifies that the reader
     * gets
     * the new content, and an error after the file has been deleted.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void changesOfOtherDevicesAreVisible() throws Exception {
        Path file = Files.writeString(root.resolve("file"), "one");
        var id = entry("file").id();
        var other = startOther();
        try (var channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            assertEquals("one", read(channel));
            other.modify(() -> TestSharedFolders.write(unit(other), alice, id, 0L, List.of(new FileRange(0, 5)),
                    "three".getBytes()));
            sync(other, device);
            waitFor(() -> read(channel).equals("three"));
            other.modify(() -> unit(other).files.delete(alice, id));
            sync(other, device);
            assertThrows(IOException.class, () -> {
                channel.write(ByteBuffer.wrap("lost".getBytes()), 0);
                channel.force(true);
            });
        } catch (IOException e) {
            // closing can report the error again
        }
        waitFor(() -> names(root).isEmpty());
        assertThrows(NoSuchFileException.class, () -> Files.readString(file));
    }

    private static String read(FileChannel channel) throws IOException {
        var buffer = ByteBuffer.allocate(100);
        channel.read(buffer, 0);
        return new String(buffer.array(), 0, buffer.position());
    }

    /**
     * Edits files in the mount while the operations of another device are merged,
     * which change files as well. Verifies that nothing written is lost, and that
     * both devices have the same state afterwards.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void editingWhileMerging() throws Exception {
        var other = startOther();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var editing = executor.submit(() -> {
                for (int i = 0; i < 300; i++) {
                    Path file = root.resolve("local" + i % 20);
                    Files.write(file, random(i, i * 100));
                    assertArrayEquals(random(i, i * 100), Files.readAllBytes(file));
                    if (i % 7 == 0)
                        Files.move(file, root.resolve("moved" + i));
                }
                return null;
            });
            for (int i = 0; !editing.isDone(); i++) {
                String name = "remote" + i;
                other.modify(() -> TestSharedFolders.createFile(unit(other), alice, SharedFolderStore.ROOT, name,
                        random(1, 5000)));
                sync(other, device);
                sync(device, other);
            }
            editing.get();
        }
        for (int round = 0; round < 2; round++) {
            sync(other, device);
            sync(device, other);
        }
        assertEquals(device.read(() -> TestSharedFolders.describe(unit(device))),
                other.read(() -> TestSharedFolders.describe(unit(other))));
        for (int i = 280; i < 300; i++) {
            Path file = root.resolve(i % 7 == 0 ? "moved" + i : "local" + i % 20);
            assertArrayEquals(random(i, i * 100), Files.readAllBytes(file));
        }
    }

    /**
     * Unmounts while a file is open. Verifies that the data written so far is kept.
     */
    @Test
    void unmountingRecordsOpenFiles() throws Exception {
        try (var channel = FileChannel.open(root.resolve("file"), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap("abc".getBytes()));
            folderMount.configure(null);
            assertEquals(Optional.empty(), folderMount.mountedPath());
        } catch (IOException e) {
            // the file is not available anymore
        }
        assertEquals(3, entry("file").size());
        assertFalse(Files.exists(root));
    }

    /**
     * Uses a directory which is not empty. Verifies that the problem is available,
     * and that nothing is mounted.
     */
    @Test
    void directoryInUseIsReported() throws Exception {
        Path used = Files.createDirectory(tempDir.resolve("used"));
        Files.createFile(used.resolve("file"));
        folderMount.configure(used);
        assertTrue(folderMount.problem().orElseThrow().contains("not empty"));
        assertEquals(Optional.empty(), folderMount.mountedPath());
        assertEquals(List.of("file"), names(used));
    }

    /**
     * Kills another process which has mounted its folders. Verifies that the
     * directory can be used again afterwards.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void remainsOfCrashAreUnmounted() throws Exception {
        Path directory = tempDir.resolve("crashed mount");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                SharedFolderMountTest.class.getName(), tempDir.resolve("crashed.db").toString(), directory.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            waitFor(() -> Files.exists(directory.resolve("Bob")));
        } finally {
            process.destroyForcibly().waitFor();
        }
        assertThrows(IOException.class, () -> names(directory));
        folderMount.configure(directory);
        assertEquals(Optional.empty(), folderMount.problem());
        assertEquals(List.of("Alice"), names(directory));
    }

    /** The process killed by {@link #remainsOfCrashAreUnmounted()}. */
    public static void main(String[] args) throws InterruptedException {
        var device = new Device();
        device.start(args[0]);
        device.createProfile("Bob");
        new SharedFolderMountAppCtrl(device).configure(Path.of(args[1]));
        Thread.sleep(60_000);
    }
}
