package com.github.ruediste.p2psync.folder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.awt.Container;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import javax.swing.JList;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.folder.ProfileRemoval.Copies;
import com.github.ruediste.p2psync.fuse.FuseMount;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
import com.github.ruediste.p2psync.ui.DesktopApp;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

/** Tests the folders page by operating the real window. */
@Tag("integration")
public class SharedFoldersUiIT {
    @TempDir
    Path tempDir;

    private final Device device = new Device();
    private ProfileId alice;
    private final CountDownLatch closed = new CountDownLatch(1);
    private DesktopApp app;
    private SwingDriveServer server;
    private SwingDriveClient ui;

    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        device.start(tempDir.resolve("device.db").toString());
        alice = device.createProfile("Alice");
        device.terms.accept();
        app = new DesktopApp(device, closed::countDown);
        app.showWindow();
        server = SwingDriveServer.start(0, app::frame, app::saveInput);
        ui = new SwingDriveClient(server.port());
        waitFor(() -> app.frame() != null && app.frame().isShowing());
        ui.click("nav-folders");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null)
            server.close();
        if (app != null) {
            app.close();
            assertTrue(closed.await(10, TimeUnit.SECONDS));
        }
        device.close();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    private List<SharedFolderEntry> entries(FullGuid folder, FullGuid directory) {
        return device.read(() -> device.findFolder(folder).files.list(directory, -1, 100));
    }

    /**
     * Creates a folder and a directory in it, opens the directory, and renames and
     * deletes a file. Verifies that the page shows the files, and that the folder
     * contains the changes.
     */
    @Test
    void folderIsCreatedAndBrowsed() throws Exception {
        ui.type("newFolderName", "a/b");
        ui.click("createFolder");
        ui.waitForDialog("must not be empty");
        ui.clickText("OK");
        ui.type("newFolderName", "Documents");
        ui.click("createFolder");
        ui.waitForText("folderHeading-0", "Documents");
        ui.waitForText("folderPath-0", "Documents");
        var folder = device.folders.list(alice).getFirst().id();

        ui.click("newDirectory");
        ui.waitForDialog("Name");
        ui.type("OptionPane.textField", "inner");
        ui.clickText("OK");
        waitFor(() -> entries(folder, SharedFolderStore.ROOT).size() == 1);
        var directory = entries(folder, SharedFolderStore.ROOT).getFirst();
        Path file = Files.writeString(tempDir.resolve("file.txt"), "content");
        device.folders.addFile(alice, folder, directory.id(), file);
        select(0);
        ui.click("openDirectory");
        ui.waitForText("folderPath-1", "inner");
        waitFor(() -> fileList().getModel().getSize() == 1);
        select(0);
        ui.click("renameFile");
        ui.waitForDialog("Name");
        ui.type("OptionPane.textField", "renamed.txt");
        ui.clickText("OK");
        waitFor(() -> entries(folder, directory.id()).getFirst().name().equals("renamed.txt"));
        ui.click("deleteFile");
        ui.waitForDialog("Delete \"renamed.txt\"");
        ui.clickText("OK");
        waitFor(() -> entries(folder, directory.id()).isEmpty());
        ui.click("folderUp");
        ui.waitForNoText("folderPath-1", "inner");
        assertEquals(List.of("Documents"), ui.texts("folderPath-0"));
    }

    private FullGuid createDirectory(FullGuid folder, FullGuid parent, String name) {
        return device.modify(() -> device.findFolder(folder).files.createDirectory(alice, parent, name));
    }

    /** Opens the only directory in the shown one. */
    private void openDirectory(int level, String name) throws Exception {
        waitFor(() -> ui.items("folderFiles").equals(List.of(name + "/")));
        select(0);
        ui.click("openDirectory");
        ui.waitForText("folderPath-" + level, name);
    }

    /**
     * Opens a nested directory, and then shows the same folder again, another folder and
     * another profile. Verifies that the directory is shown again afterwards, and that
     * the other folder and profile have their own position.
     */
    @Test
    void positionIsKept() throws Exception {
        var folder = device.folders.create(alice, "Documents");
        createDirectory(folder, createDirectory(folder, SharedFolderStore.ROOT, "a"), "b");
        device.folders.create(alice, "Music");
        var bob = device.createProfile("Bob");
        device.folders.create(bob, "Of Bob");
        // in the order of their ids
        int first = device.folders.list(alice).getFirst().id().equals(folder) ? 0 : 1;
        String documents = "openFolder-" + first;
        ui.waitForText("folderHeading-" + first, "Documents");
        ui.waitForText("folderHeading-" + (1 - first), "Music");
        ui.click(documents);
        openDirectory(1, "a");
        openDirectory(2, "b");

        ui.click(documents);
        assertEquals(List.of("b"), ui.texts("folderPath-2"));
        ui.click("openFolder-" + (1 - first));
        assertEquals(List.of("Music"), ui.texts("folderPath-0"));
        assertEquals(List.of(), ui.texts("folderPath-1"));
        ui.click(documents);
        assertEquals(List.of("b"), ui.texts("folderPath-2"));

        selectProfile(bob);
        ui.waitForText("folderHeading-0", "Of Bob");
        assertEquals(List.of(), ui.query("folderFiles"));
        ui.click("openFolder-0");
        assertEquals(List.of("Of Bob"), ui.texts("folderPath-0"));
        selectProfile(alice);
        ui.waitForText("folderHeading-" + first, "Documents");
        assertEquals(List.of("Documents"), ui.texts("folderPath-0"));
        assertEquals(List.of("b"), ui.texts("folderPath-2"));
    }

    private void selectProfile(ProfileId profile) {
        ui.click("currentProfile");
        ui.click("selectProfile-" + device.localProfiles().stream().map(local -> local.id()).toList().indexOf(profile));
        ui.click("nav-folders");
    }

    /**
     * Another device deletes the shown directory. Verifies that the parent is shown
     * together with the reason, which disappears when going up, and that the top is shown
     * after also deleting this one.
     */
    @Test
    void parentIsShownAfterDeletion() throws Exception {
        var folder = device.folders.create(alice, "Documents");
        var a = createDirectory(folder, SharedFolderStore.ROOT, "a");
        var b = createDirectory(folder, a, "b");
        try (var other = new Device()) {
            other.start(tempDir.resolve("other.db").toString());
            other.importAccessKey(device.exportAccessKey(alice));
            for (Device started : List.of(device, other))
                started.startNetwork(NetworkConfig.loopback());
            device.network().peerFound(other.network().self());
            waitFor(() -> other.read(() -> other.findFolder(folder) != null
                    && other.findFolder(folder).files.get(b) != null));
            ui.waitForText("folderHeading-0", "Documents");
            ui.click("openFolder-0");
            openDirectory(1, "a");
            openDirectory(2, "b");

            other.modify(() -> other.findFolder(folder).files.delete(alice, b));
            ui.waitForText("directoryDeleted", "The folder \"b\" was deleted. \"a\" is shown instead.");
            assertEquals(List.of("a"), ui.texts("folderPath-1"));
            assertEquals(List.of(), ui.query("folderPath-2"));
            ui.click("folderUp");
            assertEquals(List.of(), ui.query("directoryDeleted"));
            openDirectory(1, "a");
            other.modify(() -> other.findFolder(folder).files.delete(alice, a));
            ui.waitForText("directoryDeleted", "The folder \"a\" was deleted. \"Documents\" is shown instead.");
            assertEquals(List.of(), ui.query("folderPath-1"));
        }
    }

    /**
     * Opens a directory with a path which is too long for the window. Verifies that the
     * last parts are shown, and that others can be selected, both directly and in the
     * menu.
     */
    @Test
    void pathIsSelected() throws Exception {
        var folder = device.folders.create(alice, "Documents");
        var names = List.of("first", "second", "x".repeat(50), "y".repeat(50), "z".repeat(50), "last");
        var parent = SharedFolderStore.ROOT;
        for (String name : names)
            parent = createDirectory(folder, parent, name);
        ui.waitForText("folderHeading-0", "Documents");
        ui.click("openFolder-0");
        for (int i = 0; i < names.size(); i++)
            openDirectory(i + 1, names.get(i));
        assertEquals(List.of("last"), ui.texts("folderPath-6"));
        assertEquals(List.of(), ui.query("folderPath-0"));

        ui.click("folderPath-5");
        ui.waitForText("folderFiles", "last/");
        assertEquals(List.of(), ui.query("folderPath-6"));
        ui.click("folderPathMore");
        ui.click("folderPathMenu-1");
        ui.waitForText("folderFiles", "second/");
        assertEquals(List.of("first"), ui.texts("folderPath-1"));
        ui.click("folderPath-0");
        ui.waitForText("folderFiles", "first/");
        assertEquals(List.of(), ui.query("folderPathMore"));
    }

    private JList<?> fileList() {
        return find(app.frame().getContentPane(), "folderFiles");
    }

    private static JList<?> find(Container container, String name) {
        for (var component : container.getComponents()) {
            if (component instanceof JList<?> list && name.equals(list.getName()))
                return list;
            if (component instanceof Container child) {
                var result = find(child, name);
                if (result != null)
                    return result;
            }
        }
        return null;
    }

    private void select(int index) throws Exception {
        waitFor(() -> fileList().getModel().getSize() > index);
        SwingUtilities.invokeAndWait(() -> fileList().setSelectedIndex(index));
    }

    /**
     * Only downloads the selected folders, and deselects the only copy of a folder.
     * Verifies the warning: the folder remains when canceling, and is not
     * downloaded
     * anymore after confirming. Finally, removes the folder from the list.
     */
    @Test
    void folderIsDeselectedAndRemoved() throws Exception {
        var folder = device.folders.create(alice, "folder");
        ui.waitForText("folderHeading-0", "folder");
        assertTrue(ui.query("selectFolder-0").isEmpty());
        ui.click("onlySelectedFolders");
        waitFor(device.folders::isOnlySelected);
        waitFor(() -> !ui.query("selectFolder-0").isEmpty());
        ui.click("selectFolder-0");
        ui.waitForDialog("The files are lost");
        ui.clickText("Cancel");
        assertNotNull(device.read(() -> device.findFolder(folder)));
        ui.click("selectFolder-0");
        ui.waitForDialog("The files are lost");
        ui.clickText("OK");
        ui.waitForText("folderSyncStatus-0", "Not downloaded");
        assertNull(device.read(() -> device.findFolder(folder)));

        ui.click("removeFolder-0");
        ui.waitForDialog("all your devices");
        ui.clickText("OK");
        waitFor(() -> device.folders.list(alice).isEmpty());
        waitFor(() -> ui.query("folderHeading-0").isEmpty());
    }

    /**
     * Another device with a profile, connected to the one of the window. Both profiles have
     * each other in the contacts.
     */
    private ProfileId connectProfile(Device other, String name) {
        other.start(tempDir.resolve(name + ".db").toString());
        var profile = other.createProfile(name);
        addContact(device, alice, name, profile);
        addContact(other, profile, "Alice", alice);
        for (Device started : List.of(device, other))
            started.startNetwork(NetworkConfig.loopback());
        device.network().peerFound(other.network().self());
        return profile;
    }

    private static void addContact(Device device, ProfileId owner, String name, ProfileId profile) {
        device.modify(() -> device.profileSyncUnit(owner).contacts
                .create(ContactProto.newBuilder().setFirstName(name).setProfileId(profile.toProto()).build()));
    }

    /**
     * Searches for a contact and invites it while another one is added, changes the role and removes
     * the member. Verifies that the search is kept, that members are not offered again, that the
     * panel shows the member and its device after accepting the invitation, and that
     * the changes arrive at the other device.
     */
    @Test
    void membersAreManaged() throws Exception {
        var folder = TestSharedFolders.create(device, alice, "Documents");
        try (var other = new Device()) {
            var bob = connectProfile(other, "Bob");
            ui.click("folderMembers-0");
            ui.waitForText("member-0", "You");
            assertEquals(List.of("Bob"), ui.items("invitees"));
            assertEquals(false, ui.query("inviteMember").getFirst().get("enabled"));
            ui.type("invitees-search", "BO");
            addContact(device, alice, "Bodo", ProfileId.fromPublicKey(
                    PrivKey.generate(KeyType.ED25519).publicKey()));
            ui.waitForText("invitees", "Bodo");
            assertEquals(List.of("BO"), ui.texts("invitees-search"));
            assertEquals("Bob", ui.query("invitees").getFirst().get("selectedText"));
            ui.select("inviteRole", SharedUnitRole.VIEWER.label(SharedUnitType.FOLDER));
            ui.click("inviteMember");
            ui.waitForText("memberDevices-1", "Has not accepted");
            assertEquals(List.of("Bodo"), ui.items("invitees"));
            waitFor(() -> other.read(() -> other.profileSyncUnit(bob).messages.unreadCount()) == 1);
            var message = other.read(() -> other.profileSyncUnit(bob).messages.inbox(null, 1)).getFirst().message();
            var invite = ((InviteAttachment) message.attachments().getFirst()).invite();
            assertEquals(SharedUnitRole.VIEWER, invite.role());
            other.folders.accept(bob, invite);
            ui.waitForText("memberDevices-1", "Devices: ");

            ui.select("memberRole-1", SharedUnitRole.EDITOR.label(SharedUnitType.FOLDER));
            waitFor(() -> other.read(() -> other.findFolder(folder).canWrite(bob)));
            ui.click("removeMember-1");
            ui.waitForDialog("Remove Bob");
            ui.clickText("OK");
            waitFor(() -> ui.query("member-1").isEmpty());
            waitFor(() -> other.folders.list(bob).getFirst().state() == SharedUnitInfo.State.EXCLUDED);
        }
    }

    /**
     * Another profile invites the one of the window. Verifies that the conversation
     * shows the invitation, that it can be postponed, and that the folder is available
     * after joining it. The files cannot be changed as a viewer.
     */
    @Test
    void invitationIsAccepted() throws Exception {
        try (var other = new Device()) {
            var bob = connectProfile(other, "Bob");
            var folder = TestSharedFolders.create(other, bob, "Holidays");
            other.modify(() -> other.findFolder(folder).files.createDirectory(bob, SharedFolderStore.ROOT, "Photos"));
            other.folders.invite(bob, folder, alice, SharedUnitRole.VIEWER, "Have a look");
            ui.click("nav-messages");
            ui.waitForText("conversations", "Have a look");
            ui.select("conversations", "Have a look");
            ui.waitForText("invitation", "Bob invites you to the folder Holidays. You can view the files.");
            ui.click("notNow");
            assertEquals(List.of(), ui.query("notNow"));
            ui.click("joinFolder");
            ui.waitForText("joinFolder", "Joined");
            ui.click("nav-folders");
            ui.waitForText("folderHeading-0", "Holidays");
            waitFor(() -> device.folders.list(alice).getFirst().state() == SharedUnitInfo.State.AVAILABLE);
            ui.click("openFolder-0");
            waitFor(() -> fileList() != null && fileList().getModel().getSize() == 1);
            assertEquals(false, ui.query("newDirectory").getFirst().get("enabled"));
        }
    }

    /**
     * The profile is removed while changing files offline, and invited again. Verifies
     * that the page asks before replacing the copy, both when accepting the
     * invitation and on the folders page, and that nothing changes when canceling.
     */
    @Test
    void copyIsReplacedAfterConfirmation() throws Exception {
        try (var other = new Device()) {
            var bob = connectProfile(other, "Bob");
            var folder = TestSharedFolders.create(other, bob, "Holidays");
            other.folders.invite(bob, folder, alice, SharedUnitRole.EDITOR, "First");
            ui.click("nav-messages");
            ui.waitForText("conversations", "First");
            device.folders.accept(alice, invite(device, alice));
            waitFor(() -> device.folders.list(alice).getFirst().state() == SharedUnitInfo.State.AVAILABLE);
            other.stopNetwork();
            device.stopNetwork();
            device.modify(() -> device.findFolder(folder).files.createDirectory(alice, SharedFolderStore.ROOT,
                    "offline"));
            other.folders.removeMember(bob, folder, alice);
            for (Device started : List.of(device, other))
                started.startNetwork(NetworkConfig.loopback());
            device.network().peerFound(other.network().self());
            waitFor(() -> device.folders.list(alice).getFirst().state() == SharedUnitInfo.State.EXCLUDED
                    && device.folders.needsReplacementConfirmation(folder));

            ui.click("nav-messages");
            ui.select("conversations", "First");
            ui.click("joinFolder");
            ui.waitForDialog("Replace the files of");
            ui.clickText("Cancel");
            assertTrue(device.folders.needsReplacementConfirmation(folder));

            other.folders.invite(bob, folder, alice, SharedUnitRole.EDITOR, "Second");
            waitFor(() -> {
                device.network().syncCtrl.syncNow();
                return device.folders.list(alice).getFirst().state() == SharedUnitInfo.State.REPLACEABLE;
            });
            ui.click("nav-folders");
            ui.waitForText("folderSyncStatus-0", "can join again");
            ui.click("replaceCopy-0");
            ui.waitForDialog("Replace the files of");
            ui.clickText("Replace the files");
            waitFor(() -> device.folders.list(alice).getFirst().state() == SharedUnitInfo.State.AVAILABLE);
            assertEquals(List.of(), entries(folder, SharedFolderStore.ROOT));
            waitFor(() -> ui.query("replaceCopy-0").isEmpty());
        }
    }

    /**
     * Shares a folder with Bob, and removes the profile from its only device. Verifies
     * the warning that everything is lost, although the folder is on another device, and
     * that nothing changes when canceling. After choosing to wait, the profile is removed
     * and Bob has the latest file.
     */
    @Test
    void removingOnlyDeviceWarns() throws Exception {
        try (var other = new Device()) {
            var bob = connectProfile(other, "Bob");
            var folder = TestSharedFolders.create(device, alice, "Documents");
            device.folders.invite(alice, folder, bob, SharedUnitRole.VIEWER, "");
            other.folders.accept(bob, invite(other, bob));
            waitFor(() -> device.folders.removal(alice).equals(new ProfileRemoval(Copies.NONE, true, false)));
            device.folders.addFile(alice, folder, SharedFolderStore.ROOT,
                    Files.writeString(tempDir.resolve("file.txt"), "content"));

            ui.click("nav-devices");
            ui.click("devicesDetails");
            for (String answer : List.of("Cancel", "Wait")) {
                assertEquals(1, device.profileConfigurations().size());
                ui.click("removeProfile-0");
                ui.waitForDialog("This is your only device. Your messages and your profile will be lost.");
                ui.clickText(answer);
            }
            waitFor(() -> device.profileConfigurations().isEmpty());
            waitFor(() -> other.read(() -> other.findFolder(folder).files.list(SharedFolderStore.ROOT, -1, 100)
                    .size()) == 1);
        }
    }

    private static SharedUnitInvitation invite(Device device, ProfileId profile) throws InterruptedException {
        waitFor(() -> !device.read(() -> device.profileSyncUnit(profile).messages.inbox(null, 1)).isEmpty());
        var message = device.read(() -> device.profileSyncUnit(profile).messages.inbox(null, 1)).getFirst().message();
        return ((InviteAttachment) message.attachments().getFirst()).invite();
    }

    /**
     * Mounts and unmounts the folders. Verifies that they are available at the
     * directory entered, those of the other profile as well, that the page says so, and that
     * the setting is kept.
     */
    @Test
    void foldersAreMounted() throws Exception {
        assumeTrue(FuseMount.unavailableReason().isEmpty());
        TestSharedFolders.create(device, alice, "Documents");
        TestSharedFolders.create(device, device.createProfile("Bob"), "Of Bob");
        ui.waitForText("mountProfiles", "all profiles on this computer");
        Path directory = tempDir.resolve("mount");
        ui.type("mountPath", directory.toString());
        ui.click("mountFolders");
        ui.waitForText("mountStatus", "Available at " + directory);
        assertTrue(Files.isDirectory(directory.resolve("Alice/Documents")));
        assertTrue(Files.isDirectory(directory.resolve("Bob/Of Bob")));
        assertEquals(Optional.of(directory), app.folderMount.configuredPath());
        ui.click("mountFolders");
        ui.waitForText("mountStatus", "Not mounted");
        assertFalse(Files.exists(directory.resolve("Alice")));
        assertEquals(Optional.empty(), app.folderMount.configuredPath());
    }
}
