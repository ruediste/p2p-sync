package com.github.ruediste.p2psync.device;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.github.ruediste.p2psync.folder.SharedFolderStore;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.photo.PhotoCollection;
import com.github.ruediste.p2psync.photo.PhotoStore;
import com.github.ruediste.p2psync.photo.TestPhotos;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/**
 * Opens files which were written by earlier versions of the application. They are in the test
 * resources, and must never be replaced. Each contains the files of two devices of the same
 * profile, which have both made changes the other one has not received.
 *
 * <p>
 * After changing a format, add a file written by the new version: run
 * {@link #createFiles()} with {@code -Dp2psync.createFiles=core/src/test/resources/files-3.zip}.
 */
public class EarlierFilesTest {
    private static final List<String> NAMES = List.of("a", "b");

    @TempDir
    Path tempDir;

    private Path file(String name) {
        return tempDir.resolve(name + ".db");
    }

    private Device open(String name) {
        Device device = new Device();
        device.photoContents.setSource(new TestPhotos.TestSource());
        device.start(file(name).toString(), name);
        return device;
    }

    private static void createContact(Device device, ProfileId profile, String name) {
        device.modify(() -> device.profileSyncUnit(profile).contacts
                .create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private static List<String> contacts(Device device, ProfileId profile) {
        return device.read(() -> device.profileSyncUnit(profile).contacts.list().stream()
                .map(contact -> contact.data().getFirstName()).sorted().toList());
    }

    /** Not a test, see the description of the class. */
    @Test
    @EnabledIfSystemProperty(named = "p2psync.createFiles", matches = ".+")
    void createFiles() throws IOException {
        try (Device a = open("a"); Device b = open("b")) {
            var alice = a.createProfile("Alice");
            createContact(a, alice, "both");
            Path attachment = Files.writeString(tempDir.resolve("attachment.txt"), "content of the attachment");
            TestMessages.send(a, alice, alice, "message", List.of(attachment));
            TestDevices.importAndJoin(b, a.exportAccessKey(alice), a);
            for (int i = 0; i < 5; i++)
                createContact(a, alice, "a" + i);
            createContact(b, alice, "b");
            a.drafts.create(alice, TestMessages.invite("x").invite().members().iterator().next(), "draft");
            var folder = a.folders.create(alice, "folder");
            a.folders.addFile(alice, folder, SharedFolderStore.ROOT,
                    Files.writeString(tempDir.resolve("file.txt"), "content of the file"));
            TestPhotos.add(a, alice, TestPhotos.photo(1), 1);
            TestPhotos.add(a, alice, TestPhotos.photo(2), 2);
            a.photos.delete(new PhotoCollection(alice, null), List.of(TestPhotos.hash(TestPhotos.photo(2))));
            a.albums.create(alice, "album");
        }
        // the working directory is the one of the module
        try (var out = new ZipOutputStream(Files.newOutputStream(Path.of("..")
                .resolve(System.getProperty("p2psync.createFiles"))))) {
            for (String name : NAMES) {
                out.putNextEntry(new ZipEntry(name + ".db"));
                Files.copy(file(name), out);
                out.closeEntry();
            }
        }
    }

    /**
     * Verifies that all kinds of data are available, that the devices can exchange and merge
     * their changes, which applies earlier operations of the files again, and that the files
     * are consistent afterwards.
     */
    @ParameterizedTest
    @ValueSource(strings = "files-2.zip")
    void filesCanBeUsed(String resource) throws IOException {
        try (var in = new ZipInputStream(getClass().getResourceAsStream("/" + resource))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry())
                Files.copy(in, tempDir.resolve(Path.of(entry.getName()).getFileName()));
        }
        try (Device a = open("a"); Device b = open("b")) {
            var alice = a.localProfiles().get(0).id();
            assertEquals("Alice", a.localProfiles().get(0).config().getProfileName());
            assertEquals(List.of("a0", "a1", "a2", "a3", "a4", "both"), contacts(a, alice));
            assertEquals(List.of("b", "both"), contacts(b, alice));
            checkContent(a, alice);

            for (int i = 0; i < 2; i++) {
                transfer(a, b, alice);
                transfer(b, a, alice);
            }
            assertEquals(List.of("a0", "a1", "a2", "a3", "a4", "b", "both"), contacts(a, alice));
            assertEquals(contacts(a, alice), contacts(b, alice));
            assertEquals(a.read(() -> TestSyncUnits.describeDevices(unit(a, alice))),
                    b.read(() -> TestSyncUnits.describeDevices(unit(b, alice))));
            checkContent(a, alice);
            createContact(a, alice, "new");
            assertNull(a.haltedBy());
            assertNull(b.haltedBy());
        }
        for (String name : NAMES) {
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, file(name).toString());
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private static ProfileSyncUnit unit(Device device, ProfileId profile) {
        return device.profileSyncUnit(profile);
    }

    private static void transfer(Device source, Device target, ProfileId profile) {
        target.modify(() -> source.read(() -> {
            TestSyncUnits.transfer(unit(source, profile), unit(target, profile), Integer.MAX_VALUE);
            return null;
        }));
        target.modify(() -> TestSyncUnits.merge(unit(target, profile)));
    }

    private void checkContent(Device device, ProfileId alice) throws IOException {
        device.read(() -> {
            var messages = device.profileSyncUnit(alice).messages;
            var message = messages.messages(alice, null, 1).get(0);
            assertEquals("message", message.message().textPreview());
            assertArrayEquals("content of the attachment".getBytes(),
                    messages.readContent(message.box(), message.key(), 2, 0, 100));
            assertEquals(1, TestMessages.drafts(messages).size());
            return null;
        });
        var folder = device.folders.list(alice).get(0);
        assertEquals("folder", folder.label());
        var out = new ByteArrayOutputStream();
        var file = device.read(() -> device.findFolder(folder.id()).files.lookup(SharedFolderStore.ROOT, "file.txt"));
        device.folders.writeFile(folder.id(), file.id(), out);
        assertEquals("content of the file", out.toString());

        var library = new PhotoCollection(alice, null);
        var photo = TestPhotos.hash(TestPhotos.photo(1));
        assertEquals(List.of(photo), device.photos.timeline(library).stream().map(PhotoStore.Position::original).toList());
        assertNotNull(device.photoContents.fullFile(photo));
        assertEquals(1, device.photos.bin(library).size());
        assertEquals("album", device.albums.list(alice).get(0).label());
    }
}
