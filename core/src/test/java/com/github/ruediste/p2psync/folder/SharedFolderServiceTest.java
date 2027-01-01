package com.github.ruediste.p2psync.folder;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.folder.ProfileRemoval.Copies;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.MessageBox;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;

/**
 * Tests creating, selecting and removing folders on two devices of a profile, which
 * are connected and synchronize automatically.
 */
class SharedFolderServiceTest {
    @TempDir
    Path tempDir;

    private final List<Device> devices = new ArrayList<>();
    private Device a;
    private Device b;
    private ProfileId alice;

    @BeforeEach
    void setUp() {
        a = start("a");
        alice = a.createProfile("Alice");
    }

    @AfterEach
    void tearDown() {
        for (Device device : devices) {
            assertNull(device.haltedBy());
            device.close();
        }
    }

    private Device start(String name) {
        var device = new Device();
        devices.add(device);
        device.start(tempDir.resolve(name + ".db").toString());
        device.startNetwork(NetworkConfig.loopback());
        return device;
    }

    /** Starts the second device of alice. */
    private void startSecond() throws Exception {
        b = start("b");
        b.importAccessKey(a.exportAccessKey(alice));
        connect();
        waitFor(() -> b.hasProfileSyncUnit(alice));
    }

    private void connect() {
        a.network().peerFound(b.network().self());
        b.network().peerFound(a.network().self());
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    private Path file(String name, String content) throws IOException {
        return Files.writeString(tempDir.resolve(name), content);
    }

    /** The names in the root directory, empty if the folder is not available. */
    private static List<String> names(Device device, FullGuid folder) {
        return device.read(() -> {
            var unit = device.findFolder(folder);
            return unit == null ? List.of()
                    : unit.files.list(SharedFolderStore.ROOT, -1, 100).stream().map(SharedFolderEntry::name).toList();
        });
    }

    private static boolean hasUnit(Device device, FullGuid folder) {
        return device.read(() -> device.allFolders().anyMatch(unit -> unit.id.equals(folder)));
    }

    private static SharedUnitInfo.State state(Device device, ProfileId profile, FullGuid folder) {
        return device.folders.list(profile).stream().filter(info -> info.id().equals(folder)).findFirst()
                .map(SharedUnitInfo::state).orElse(null);
    }

    /**
     * Creates folders before and after the second device has been added. Both appear
     * there with their files, and changes made there arrive at the first device. The
     * same applies to a new label, and to removing the folder.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void foldersAppearOnOtherDevices() throws Exception {
        var first = a.folders.create(alice, "first");
        a.folders.addFile(alice, first, SharedFolderStore.ROOT, file("1", "content"));
        startSecond();
        waitFor(() -> names(b, first).equals(List.of("1")));
        var second = a.folders.create(alice, "second");
        a.folders.addFile(alice, second, SharedFolderStore.ROOT, file("2", "content"));
        waitFor(() -> names(b, second).equals(List.of("2")));

        b.folders.addFile(alice, second, SharedFolderStore.ROOT, file("3", "content"));
        b.folders.setLabel(alice, second, "renamed");
        waitFor(() -> names(a, second).equals(List.of("2", "3")));
        waitFor(() -> a.folders.list(alice).stream().anyMatch(info -> info.label().equals("renamed")));
        assertThrows(IllegalArgumentException.class, () -> a.folders.create(alice, "a/b"));

        a.folders.remove(alice, first);
        for (Device device : devices)
            waitFor(() -> !hasUnit(device, first));
        assertEquals(1, b.folders.list(alice).size());
    }

    /**
     * The second device only downloads the selected folders. A folder which is not
     * selected is listed, but not downloaded. It is deselected again, changed on the
     * other device, and selected once more: all files are available again.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void onlySelectedFoldersAreDownloaded() throws Exception {
        var first = a.folders.create(alice, "first");
        startSecond();
        waitFor(() -> state(b, alice, first) == SharedUnitInfo.State.AVAILABLE);
        assertThrows(IllegalStateException.class, () -> b.folders.select(first, false));
        b.folders.setOnlySelected(true);
        assertEquals(SharedUnitInfo.State.AVAILABLE, state(b, alice, first));

        var second = a.folders.create(alice, "second");
        a.folders.addFile(alice, second, SharedFolderStore.ROOT, file("1", "content"));
        waitFor(() -> state(b, alice, second) == SharedUnitInfo.State.NOT_DOWNLOADED);
        b.folders.select(second, true);
        waitFor(() -> names(b, second).equals(List.of("1")));

        b.folders.addFile(alice, second, SharedFolderStore.ROOT, file("2", "content"));
        b.folders.select(second, false);
        waitFor(() -> state(b, alice, second) == SharedUnitInfo.State.NOT_DOWNLOADED);
        // the first device has received the file, but might not have merged it yet
        waitFor(() -> names(a, second).equals(List.of("1", "2")));
        waitFor(() -> !a.folders.list(alice).getLast().otherDevices() || !a.folders.list(alice).getFirst()
                .otherDevices());
        a.folders.addFile(alice, second, SharedFolderStore.ROOT, file("3", "content"));
        b.folders.select(second, true);
        waitFor(() -> names(b, second).equals(List.of("1", "2", "3")));

        var third = b.folders.create(alice, "third");
        assertEquals(SharedUnitInfo.State.AVAILABLE, state(b, alice, third));
        b.folders.setOnlySelected(false);
        waitFor(() -> state(a, alice, third) == SharedUnitInfo.State.AVAILABLE);
    }

    /**
     * Removes the profile from the second device while the first one cannot be reached,
     * after adding a file. The profile is only removed after the file has been passed
     * on, although the unit of the profile has no changes.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void removingProfilePassesOnFolders() throws Exception {
        var folder = a.folders.create(alice, "folder");
        startSecond();
        waitFor(() -> state(b, alice, folder) == SharedUnitInfo.State.AVAILABLE);
        b.stopNetwork();
        a.stopNetwork();
        b.folders.addFile(alice, folder, SharedFolderStore.ROOT, file("last", "content"));
        assertEquals(new ProfileRemoval(Copies.OTHER_DEVICES, true, false), b.folders.removal(alice));
        b.folders.startRemovingProfile(alice);
        assertEquals(1, b.profileConfigurations().size());
        a.startNetwork(NetworkConfig.loopback());
        b.startNetwork(NetworkConfig.loopback());
        connect();
        waitFor(() -> b.profileConfigurations().isEmpty());
        assertEquals(0, b.read(() -> b.allUnits().count()));
        assertEquals(List.of("last"), names(a, folder));
        waitFor(() -> a.folders.removal(alice).equals(new ProfileRemoval(Copies.NONE, false, true)));
        a.removeProfile(alice);
        assertEquals(0, a.read(() -> a.allUnits().count()));
    }

    /**
     * Both devices deselect a folder while they cannot reach each other, then both
     * remove the profile. In both cases, one of the devices keeps the data.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void lastDeviceKeepsTheData() throws Exception {
        var folder = a.folders.create(alice, "folder");
        a.folders.addFile(alice, folder, SharedFolderStore.ROOT, file("1", "content"));
        startSecond();
        waitFor(() -> names(b, folder).equals(List.of("1")));
        for (Device device : devices) {
            device.stopNetwork();
            device.folders.setOnlySelected(true);
            device.folders.select(folder, false);
            assertEquals(SharedUnitInfo.State.LEAVING, state(device, alice, folder));
        }
        startNetworks();
        waitFor(() -> devices.stream().filter(device -> hasUnit(device, folder)).count() == 1);
        Device remaining = hasUnit(a, folder) ? a : b;
        waitFor(() -> names(remaining, folder).equals(List.of("1")));
        assertTrue(remaining.folders.list(alice).getFirst().selected());

        for (Device device : devices) {
            device.stopNetwork();
            device.folders.startRemovingProfile(alice);
        }
        startNetworks();
        waitFor(() -> devices.stream().filter(device -> device.profileConfigurations().isEmpty()).count() == 1);
        Device last = a.profileConfigurations().isEmpty() ? b : a;
        waitFor(() -> !last.profileConfigurations().getFirst().getRemoving());
        assertTrue(last.hasProfileSyncUnit(alice));
    }

    private void startNetworks() {
        for (Device device : devices)
            device.startNetwork(NetworkConfig.loopback());
        connect();
    }

    /**
     * Two profiles of a device take part in a folder. Removing one of them does not
     * remove the folder.
     */
    @Test
    void folderRemainsForOtherProfile() {
        var bob = a.createProfile("Bob");
        var folder = a.folders.create(alice, "folder");
        a.modify(() -> a.profileSyncUnit(bob).folders.set(folder, "of alice"));
        a.folders.startRemovingProfile(bob);
        assertEquals(1, a.profileConfigurations().size());
        assertEquals(SharedUnitInfo.State.AVAILABLE, state(a, alice, folder));
        a.folders.remove(alice, folder);
        assertFalse(hasUnit(a, folder));
    }

    /**
     * Adds a directory with a large, an empty and an executable file, and saves
     * it. All files have to be the same, including their modification times.
     */
    @Test
    void addAndSaveCopy() throws Exception {
        Path source = Files.createDirectories(tempDir.resolve("source/inner")).getParent();
        byte[] large = new byte[5_000_000];
        new Random(1).nextBytes(large);
        Files.write(source.resolve("large"), large);
        Files.createFile(source.resolve("inner/empty"));
        Path script = Files.writeString(source.resolve("script"), "x");
        script.toFile().setExecutable(true);
        Files.setLastModifiedTime(script, FileTime.from(1_234_567_890_123_456_789L, TimeUnit.NANOSECONDS));
        Files.createSymbolicLink(source.resolve("link"), script);
        var folder = a.folders.create(alice, "folder");
        var id = a.folders.addFile(alice, folder, SharedFolderStore.ROOT, source);
        var entry = a.read(() -> a.findFolder(folder).files.lookup(id, "script"));
        assertTrue(entry.executable());
        assertEquals(1_234_567_890_123_456_789L, entry.modificationNanos());

        Path target = tempDir.resolve("target");
        a.folders.saveCopy(folder, id, target);
        assertArrayEquals(large, Files.readAllBytes(target.resolve("large")));
        assertEquals(0, Files.size(target.resolve("inner/empty")));
        assertEquals("x", Files.readString(target.resolve("script")));
        assertEquals(Files.getLastModifiedTime(script), Files.getLastModifiedTime(target.resolve("script")));
        assertFalse(Files.exists(target.resolve("link")));
    }

    /** Saves the attachment of a message in a folder, and deletes the message. */
    @Test
    void attachmentIsSaved() throws Exception {
        String content = "content".repeat(10_000);
        var message = TestMessages.send(a, alice, alice, "text", List.of(file("attachment", content)));
        var folder = a.folders.create(alice, "folder");
        var attachment = (FileAttachment) message.attachments().getFirst();
        var id = a.folders.saveAttachment(alice, MessageBox.OUTGOING, message.key(), attachment, folder,
                SharedFolderStore.ROOT);
        a.modify(() -> a.profileSyncUnit(alice).messages.deleteOutgoingMessage(message.key().messageId()));
        Path target = tempDir.resolve("target");
        a.folders.saveCopy(folder, id, target);
        assertEquals(content, Files.readString(target));
        assertEquals(List.of("attachment"), names(a, folder));
    }
}
