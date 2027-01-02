package com.github.ruediste.p2psync.contact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.ui.DesktopApp;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

/**
 * Tests that the contacts page shows the changes of other devices, using the UI
 * of the running application without a network. The changes are made directly
 * in the device, which has the same effect as merging them. Requires a display.
 */
@Tag("integration")
public class ContactsUiIT {
    @TempDir
    Path tempDir;

    private Device device;
    private ProfileId alice;
    private FullGuid bob;
    private DesktopApp app;
    private SwingDriveServer server;
    private SwingDriveClient ui;
    private final CountDownLatch closed = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        device = new Device();
        device.start(tempDir.resolve("device.db").toString());
        alice = device.createProfile("Alice");
        bob = create("Bob");
        device.terms.accept();
        app = new DesktopApp(device, closed::countDown);
        app.showWindow();
        server = SwingDriveServer.start(0, app::frame, app::saveInput);
        ui = new SwingDriveClient(server.port());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (app.frame() == null || !app.frame().isShowing()) {
            assertTrue(System.nanoTime() < deadline, "The window did not appear");
            Thread.sleep(10);
        }
        ui.click("nav-contacts");
        assertEquals(List.of("Bob"), ui.texts("contactFirstName"));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (app == null)
            return;
        app.close();
        assertTrue(closed.await(10, TimeUnit.SECONDS));
        server.close();
        device.close();
    }

    private FullGuid create(String name) {
        return device.modify(() -> device.profileSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private ContactProto stored(FullGuid id) {
        return device.read(() -> device.profileSyncUnit(alice).contacts.get(id).data());
    }

    /**
     * Searches for a contact while another one is edited. Verifies that the edited contact remains
     * until the found one is selected, and that a new contact is shown even if the search would not
     * find it.
     */
    @Test
    void contactsAreSearched() {
        create("Carol");
        create("Ch\u00E9rie");
        ui.waitForText("contactList", "Carol");
        ui.type("contactFirstName", "Robert");
        ui.type("contactList-search", "che");
        assertEquals(1, ui.items("contactList").size());
        assertEquals(List.of("Robert"), ui.texts("contactFirstName"));
        ui.key("contactList-search", "DOWN");
        assertEquals(List.of("Ch\u00E9rie"), ui.texts("contactFirstName"));

        ui.type("contactList-search", "dave");
        assertEquals(List.of("Nobody found."), ui.texts("contactList-empty"));
        ui.click("contactList-addContact");
        ui.click("newContact");
        ui.type("contactFirstName", "Dora");
        ui.click("saveContact");
        ui.waitForText("contactList", "Dora");
        assertEquals(4, ui.items("contactList").size());
        assertEquals("Dora", ui.query("contactList").getFirst().get("selectedText"));
    }

    /**
     * Adds a contact and changes the shown one while the user is editing it.
     * Verifies that the changes appear, except in the field edited by the profile, and
     * that saving keeps the changes of both.
     */
    @Test
    void changesAppearWhileEditing() {
        create("Carol");
        ui.waitForText("contactList", "Carol");
        ui.type("contactFirstName", "Robert");
        ContactProto theirs = ContactProto.newBuilder().setFirstName("Bobby").setEmail("bob@example.org").build();
        device.modify(() -> device.profileSyncUnit(alice).contacts.update(bob, theirs));
        ui.waitForText("contactEmail", "bob@example.org");
        assertEquals(List.of("Robert"), ui.texts("contactFirstName"));

        ui.click("saveContact");
        assertEquals(theirs.toBuilder().setFirstName("Robert").build(), stored(bob));
        ui.waitForText("contactList", "Robert");
        assertEquals(List.of("Robert"), ui.texts("contactHeading"));
    }

    /**
     * Deletes the shown contact while the user is editing it. Verifies that the
     * entered values are kept, that the user is told, and that the contact can be
     * added again. Then deletes it once more without any changes. Verifies that
     * another contact is shown.
     */
    @Test
    void contactIsDeletedWhileEditing() {
        ui.type("contactNotes", "important");
        device.modify(() -> device.profileSyncUnit(alice).contacts.delete(bob));
        ui.waitForText("contactDeletedNotice", "This contact was deleted");
        create("Carol"); // refreshes the page again
        ui.waitForText("contactList", "Carol");
        assertEquals(List.of("Bob"), ui.texts("contactFirstName"));
        assertEquals(List.of("important"), ui.texts("contactNotes"));

        ui.click("saveContact");
        assertEquals(List.of(), ui.texts("contactDeletedNotice"));
        var added = device.read(() -> device.profileSyncUnit(alice).contacts.list()).get(0);
        assertEquals("important", added.data().getNotes());

        device.modify(() -> device.profileSyncUnit(alice).contacts.delete(added.id()));
        ui.waitForText("contactHeading", "Carol");
        assertEquals(List.of(), ui.texts("contactDeletedNotice"));
    }

    /**
     * Changes the contacts while the user is adding a new one. Verifies that the
     * entered values are kept.
     */
    @Test
    void changesAppearWhileAdding() {
        ui.click("addContact");
        ui.click("newContact");
        ui.type("contactFirstName", "Dave");
        create("Carol");
        ui.waitForText("contactList", "Carol");
        assertEquals(List.of("Dave"), ui.texts("contactFirstName"));
        ui.click("saveContact");
        ui.waitForText("contactList", "Dave");
        assertEquals(List.of("Dave"), ui.texts("contactHeading"));
    }

    /**
     * Blocks a contact and deletes it afterwards. Verifies that the button is only
     * offered for a contact with a profile, that the person remains in the list of the
     * blocked people, and that the choice whether to inform them can be changed there, as
     * well as unblocking them.
     */
    @Test
    void contactIsBlockedAndUnblocked() {
        assertEquals(0, ui.query("blockContact").size());
        var carol = DeviceProfileConfigs.generate("Carol");
        ProfileId carolId = DeviceProfileConfigs.profileId(carol);
        device.modify(() -> device.profileSyncUnit(alice).contacts.add(ContactCode.of(carol)));
        ui.waitForText("contactList", "Carol");
        ui.select("contactList", "Carol");
        ui.click("blockContact");
        ui.waitForDialog("Block Carol?");
        ui.clickText("OK");
        ui.waitForText("blockContact", "Unblock");
        assertTrue(device.read(() -> device.profileSyncUnit(alice).blocked.contains(carolId)));

        device.modify(() -> {
            var contacts = device.profileSyncUnit(alice).contacts;
            contacts.delete(contacts.find(carolId).id());
        });
        ui.waitForNoText("contactList", "Carol");
        ui.click("showBlocked");
        ui.waitForText("blockedPerson", "Carol");
        assertEquals(List.of("Is not informed"), ui.texts("blockedChoice"));
        ui.click("changeListed");
        ui.waitForDialog("Carol is blocked");
        ui.click("blockAndInform");
        ui.clickText("OK");
        ui.waitForText("blockedChoice", "Is informed when sending a message");
        assertTrue(device.read(() -> device.profileSyncUnit(alice).blocked.get(carolId).informSender()));
        ui.click("unblockListed");
        ui.waitForNoText("blockedPerson", "Carol");
        ui.clickText("OK");
        assertEquals(List.of(), device.read(() -> device.profileSyncUnit(alice).blocked.list()));
    }

    /**
     * Pastes texts into the form for adding a contact: an incomplete code, the access key
     * of a profile, the own code and finally a message with the code of Carol. Verifies
     * that the first three are refused with an explanation, and that Carol is added with
     * her name.
     */
    @Test
    void contactIsAddedByCode() {
        var carol = DeviceProfileConfigs.generate("Carol");
        String code = ContactCode.of(carol).text();
        ui.click("addContact");
        assertEquals(List.of("Alice"), ui.texts("ownContactName"));
        assertEquals(1, ui.query("ownContactCode").size());
        String own = ContactCode.of(device.profileConfigurations().getFirst()).text();
        for (var refused : Map.of(code.substring(0, code.length() - 3), "complete contact code",
                "p2psync-access-key:abc", "This is an access key", own, "your own").entrySet()) {
            ui.type("contactCode", refused.getKey());
            ui.click("addContactCode");
            ui.waitForDialog(refused.getValue());
            ui.clickText("OK");
        }
        ui.type("contactCode", "Hi Alice, this is me: " + code + "\nCarol");
        ui.click("addContactCode");
        ui.waitForText("contactHeading", "Carol");
        var contact = device.read(() -> device.profileSyncUnit(alice).contacts
                .find(DeviceProfileConfigs.profileId(carol)));
        assertEquals("Carol", contact.displayName());
    }
}
