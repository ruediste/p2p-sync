package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.KeyboardFocusManager;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.contact.ContactCode;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.ui.DesktopApp;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

/**
 * Tests the conversations with another device, on the messages page. Requires a
 * display.
 */
@Tag("integration")
public class ConversationsUiIT {
    @TempDir
    Path tempDir;

    private Device device;
    private Device other;
    private ProfileId alice;
    private ProfileId bob;
    private DesktopApp app;
    private SwingDriveServer server;
    private SwingDriveClient ui;

    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        device = new Device();
        device.start(tempDir.resolve("device.db").toString());
        alice = device.createProfile("Alice");
        other = new Device();
        other.start(tempDir.resolve("other.db").toString());
        bob = other.createProfile("Bob");
        device.terms.accept();
        app = new DesktopApp(device, () -> {
        });
        app.showWindow();
        server = SwingDriveServer.start(0, app::frame, app::saveInput);
        ui = new SwingDriveClient(server.port());
        waitFor(() -> app.frame() != null && app.frame().isShowing());
    }

    @AfterEach
    void tearDown() throws Exception {
        if (app == null)
            return;
        app.close();
        server.close();
        device.close();
        other.close();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(20);
        }
    }

    private void connect() {
        for (Device started : List.of(device, other))
            started.startNetwork(NetworkConfig.loopback());
        device.network().peerFound(other.network().self());
    }

    private void addContact(Device owner, ProfileId profile, ProfileId contact, String name) {
        owner.modify(() -> owner.profileSyncUnit(profile).contacts.add(new ContactCode(contact, name)));
    }

    /**
     * Writes a message while the device of the recipient is not available, and
     * connects it afterwards. Verifies that the message is shown as waiting first, and
     * as delivered once it has arrived.
     */
    @Test
    void messageIsWaitingUntilItIsDelivered() throws Exception {
        addContact(device, alice, bob, "Bob");
        ui.click("newMessage");
        ui.type("recipients-search", "bob");
        ui.key("recipients-search", "ENTER");
        ui.type("composeText", "Hi Bob");
        ui.click("sendMessage");
        ui.waitForText("messageStatus", "waiting for Bob's device");
        ui.waitForText("conversations", "You (waiting): Hi Bob");
        assertEquals(List.of("Hi Bob"), ui.texts("messageText"));

        connect();
        ui.waitForText("messageStatus", "delivered");
        ui.waitForText("conversations", "You: Hi Bob");
        assertEquals(1, ui.items("conversations").size());
        assertEquals("Hi Bob", other.read(() -> other.profileSyncUnit(bob).messages.inbox(null, 1)).getFirst()
                .message().textPreview());
    }

    private Object selectedRecipient() {
        return ui.query("recipients").getFirst().get("selectedText");
    }

    private static ProfileId newProfile() {
        return ProfileId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey());
    }

    /**
     * Searches for the recipient of a new message using the keyboard, while a contact is added.
     * Verifies that the search field has the focus, that the search text and the selection remain
     * when the new contact appears, and that Enter opens the conversation of the selected person.
     */
    @Test
    void recipientIsSearched() throws Exception {
        addContact(device, alice, newProfile(), "Anna Mei\u00DFner");
        addContact(device, alice, newProfile(), "Ren\u00E9 Meister");
        addContact(device, alice, bob, "Bob");
        ui.click("newMessage");
        waitFor(() -> KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner() != null
                && "recipients-search".equals(
                        KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner().getName()));
        assertEquals(List.of("Myself (notes)", "Anna Mei\u00DFner", "Bob", "Ren\u00E9 Meister"), ui.items("recipients"));
        assertNull(selectedRecipient());

        ui.type("recipients-search", "meis");
        assertEquals(List.of("Anna Mei\u00DFner", "Ren\u00E9 Meister"), ui.items("recipients"));
        assertEquals("Anna Mei\u00DFner", selectedRecipient());
        ui.key("recipients-search", "DOWN");
        assertEquals("Ren\u00E9 Meister", selectedRecipient());
        addContact(device, alice, newProfile(), "Lea Meis");
        ui.waitForText("recipients", "Lea Meis");
        assertEquals(List.of("meis"), ui.texts("recipients-search"));
        assertEquals(3, ui.items("recipients").size());
        assertEquals("Ren\u00E9 Meister", selectedRecipient());

        ui.key("recipients-search", "ENTER");
        ui.waitForText("conversationHeading", "Ren\u00E9 Meister");
        assertEquals(List.of(), ui.query("recipients"));
    }

    /**
     * Searches for somebody who is not in the contacts. Verifies that adding a contact is offered,
     * and that the person is found as soon as the contact exists.
     */
    @Test
    void contactIsAddedIfNobodyIsFound() throws Exception {
        ui.click("newMessage");
        ui.type("recipients-search", "bob");
        assertEquals(List.of("Nobody found."), ui.texts("recipients-empty"));
        ui.click("recipients-addContact");
        ui.type("contactCode", new ContactCode(bob, "Bob").text());
        ui.click("addContactCode");
        ui.click("nav-messages");
        ui.waitForText("recipients", "Bob");
        assertEquals("Bob", selectedRecipient());
    }

    /**
     * Receives a message of somebody who is not in the contacts. Verifies that the
     * name sent with the message is marked, that only the most important next step is
     * still suggested, that opening the conversation marks the message as read, and that the
     * mark disappears after adding the sender to the contacts.
     */
    @Test
    void unknownSenderIsAddedToContacts() throws Exception {
        assertEquals(1, ui.query("nextSteps-addContact").size());
        connect();
        other.messages.sendDraft(bob, other.drafts.create(bob, alice, "Hello"));
        ui.waitForText("conversations", "Bob (not in contacts) (1)");
        ui.waitForText("nav-messages", "(1)");
        assertEquals(1, ui.query("nextSteps-addDevice").size());
        assertEquals(List.of(), ui.query("nextSteps-addContact"));

        ui.select("conversations", "Hello");
        assertEquals(List.of("Hello"), ui.texts("messageText"));
        ui.waitForNoText("nav-messages", "(1)");
        assertEquals(0, device.read(() -> device.profileSyncUnit(alice).messages.unreadCount()));

        ui.click("addToContacts");
        waitFor(() -> ui.query("notInContacts").isEmpty());
        ui.waitForNoText("conversations", "not in contacts");
        assertEquals("Bob", device.read(() -> device.profileSyncUnit(alice).contacts.find(bob)).displayName());
    }

    /**
     * Receives a message in the open conversation while the window is hidden, as if it was closed to the
     * tray. Verifies that the message is unread until the window is shown again.
     */
    @Test
    void messageIsReadOnceTheWindowIsShown() throws Exception {
        connect();
        other.messages.sendDraft(bob, other.drafts.create(bob, alice, "Hello"));
        ui.waitForText("conversations", "Hello");
        ui.select("conversations", "Hello");
        ui.waitForNoText("nav-messages", "(1)");

        SwingUtilities.invokeAndWait(() -> app.frame().setVisible(false));
        other.messages.sendDraft(bob, other.drafts.create(bob, alice, "Are you there?"));
        waitFor(() -> device.read(() -> device.profileSyncUnit(alice).messages.unreadCount()) == 1);
        // the page is refreshed after the change
        for (int i = 0; i < 3; i++) {
            Thread.sleep(100);
            SwingUtilities.invokeAndWait(() -> {
            });
        }
        assertEquals(1, device.read(() -> device.profileSyncUnit(alice).messages.unreadCount()));

        SwingUtilities.invokeAndWait(() -> app.frame().setVisible(true));
        waitFor(() -> device.read(() -> device.profileSyncUnit(alice).messages.unreadCount()) == 0);
        ui.waitForNoText("nav-messages", "(1)");
        assertEquals(List.of("Hello", "Are you there?"), ui.texts("messageText"));
    }

    private static ConversationMessage latest(Device device, ProfileId owner, ProfileId person) {
        return device.read(() -> device.profileSyncUnit(owner).messages.messages(person, null, 1)).getFirst();
    }

    /**
     * Blocks a sender who is not in the contacts, without changing the preselected choice.
     * Verifies that the next message does not arrive but looks delivered to the sender, and
     * that only a message sent after unblocking arrives.
     */
    @Test
    void unknownSenderIsBlocked() throws Exception {
        connect();
        other.messages.sendDraft(bob, other.drafts.create(bob, alice, "Buy this"));
        ui.waitForText("conversations", "Bob (not in contacts) (1)");
        ui.select("conversations", "Buy this");
        ui.click("blockPerson");
        ui.waitForDialog("Block Bob?");
        ui.clickText("OK");
        ui.waitForText("personBlocked", "Is not informed");

        other.messages.sendDraft(bob, other.drafts.create(bob, alice, "Buy this too"));
        waitFor(() -> latest(other, bob, alice).state() == ConversationMessage.State.DELIVERED);
        assertEquals(List.of("Buy this"), ui.texts("messageText"));

        ui.click("blockPerson");
        waitFor(() -> ui.query("personBlocked").isEmpty());
        other.messages.sendDraft(bob, other.drafts.create(bob, alice, "Hello again"));
        waitFor(() -> ui.texts("messageText").equals(List.of("Buy this", "Hello again")));
    }

    /**
     * Writes to a person who has blocked the user and wants them to know. Verifies that the
     * reason is shown at the message and in the list, and that the message can be sent again
     * once the user has been unblocked.
     */
    @Test
    void notDeliveredMessageIsSentAgain() throws Exception {
        connect();
        other.modify(() -> other.profileSyncUnit(bob).blocked.block(alice, "Alice", true));
        device.modify(() -> device.profileSyncUnit(alice).contacts.add(new ContactCode(bob, "Bob")));
        device.messages.sendDraft(alice, device.drafts.create(alice, bob, "Hello"));
        ui.waitForText("conversations", "You (not delivered): Hello");
        ui.select("conversations", "Hello");
        ui.waitForText("messageStatus", "Not delivered. Bob has blocked you.");

        other.modify(() -> other.profileSyncUnit(bob).blocked.unblock(alice));
        ui.click("sendAgain");
        waitFor(() -> ui.texts("messageStatus").size() == 2
                && ui.texts("messageStatus").getLast().endsWith("delivered"));
        assertEquals(List.of("Hello", "Hello"), ui.texts("messageText"));
        assertEquals("Hello", latest(other, bob, alice).message().textPreview());
    }

    /**
     * Opens a conversation with more messages than fit on a page. Verifies that only the
     * latest ones are shown, that the older ones are shown on request, and that a
     * deleted message disappears.
     */
    @Test
    void messagesAreLoadedInPages() throws Exception {
        for (int i = 0; i < 40; i++)
            device.messages.sendDraft(alice, device.drafts.create(alice, alice, "note " + i));
        ui.waitForText("conversations", "note 39");
        ui.select("conversations", "note 39");
        assertEquals(IntStream.range(10, 40).mapToObj(i -> "note " + i).toList(), ui.texts("messageText"));
        ui.click("olderMessages");
        assertEquals(IntStream.range(0, 10).mapToObj(i -> "note " + i).toList(), ui.texts("messageText"));
        ui.click("newerMessages");
        assertEquals("note 39", ui.texts("messageText").getLast());

        ui.send("POST", "/ui/click", Map.of("name", "deleteMessage", "matchIndex", 0));
        ui.waitForDialog("Delete this message?");
        ui.clickText("OK");
        ui.waitForNoText("messageText", "note 10");
        assertEquals("note 9", ui.texts("messageText").getFirst());
    }
}
