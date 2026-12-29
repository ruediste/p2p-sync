package com.github.ruediste.p2psync.contact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.ui.DesktopApp;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

/**
 * Tests that the contacts page shows the changes of other nodes, using the UI
 * of the running application without a network. The changes are made directly
 * in the node, which has the same effect as merging them. Requires a display.
 */
@Tag("integration")
public class ContactsUiIT {
    @TempDir
    Path tempDir;

    private Node node;
    private UserId alice;
    private FullGuid bob;
    private DesktopApp app;
    private SwingDriveServer server;
    private SwingDriveClient ui;
    private final CountDownLatch closed = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        node = new Node();
        node.start(tempDir.resolve("node.db").toString());
        alice = node.createUser("Alice");
        bob = create("Bob");
        app = new DesktopApp(node, closed::countDown);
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
        node.close();
    }

    private FullGuid create(String name) {
        return node.modify(() -> node.userSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private ContactProto stored(FullGuid id) {
        return node.read(() -> node.userSyncUnit(alice).contacts.get(id).data());
    }

    /**
     * Adds a contact and changes the shown one while the user is editing it.
     * Verifies that the changes appear, except in the field edited by the user, and
     * that saving keeps the changes of both.
     */
    @Test
    void changesAppearWhileEditing() {
        create("Carol");
        ui.waitForText("contactList", "Carol");
        ui.type("contactFirstName", "Robert");
        ContactProto theirs = ContactProto.newBuilder().setFirstName("Bobby").setEmail("bob@example.org").build();
        node.modify(() -> node.userSyncUnit(alice).contacts.update(bob, theirs));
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
        node.modify(() -> node.userSyncUnit(alice).contacts.delete(bob));
        ui.waitForText("contactDeletedNotice", "This contact was deleted");
        create("Carol"); // refreshes the page again
        ui.waitForText("contactList", "Carol");
        assertEquals(List.of("Bob"), ui.texts("contactFirstName"));
        assertEquals(List.of("important"), ui.texts("contactNotes"));

        ui.click("saveContact");
        assertEquals(List.of(), ui.texts("contactDeletedNotice"));
        var added = node.read(() -> node.userSyncUnit(alice).contacts.list()).get(0);
        assertEquals("important", added.data().getNotes());

        node.modify(() -> node.userSyncUnit(alice).contacts.delete(added.id()));
        ui.waitForText("contactHeading", "Carol");
        assertEquals(List.of(), ui.texts("contactDeletedNotice"));
    }

    /**
     * Changes the contacts while the user is adding a new one. Verifies that the
     * entered values are kept.
     */
    @Test
    void changesAppearWhileAdding() {
        ui.click("newContact");
        ui.type("contactFirstName", "Dave");
        create("Carol");
        ui.waitForText("contactList", "Carol");
        assertEquals(List.of("Dave"), ui.texts("contactFirstName"));
        ui.click("saveContact");
        ui.waitForText("contactList", "Dave");
        assertEquals(List.of("Dave"), ui.texts("contactHeading"));
    }
}
