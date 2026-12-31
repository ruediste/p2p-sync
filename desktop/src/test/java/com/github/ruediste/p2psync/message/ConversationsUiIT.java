package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.contact.ContactCode;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.ProfileId;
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
        ui.select("recipients", "Bob");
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

    /**
     * Receives a message of somebody who is not in the contacts. Verifies that the
     * name sent with the message is marked, that the next steps are not suggested
     * anymore, that opening the conversation marks the message as read, and that the
     * mark disappears after adding the sender to the contacts.
     */
    @Test
    void unknownSenderIsAddedToContacts() throws Exception {
        assertEquals(1, ui.query("nextSteps").size());
        connect();
        other.messages.sendDraft(bob, other.drafts.create(bob, alice, "Hello"));
        ui.waitForText("conversations", "Bob (not in contacts) (1)");
        ui.waitForText("nav-messages", "(1)");
        assertEquals(List.of(), ui.query("nextSteps"));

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
     * Blocks a sender who is not in the contacts. Verifies that the next message does not
     * arrive and that the sender only sees it waiting, and that it arrives after
     * unblocking and another attempt.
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
        ui.waitForText("personBlocked", "Blocked");

        other.messages.sendDraft(bob, other.drafts.create(bob, alice, "Buy this too"));
        waitFor(() -> other.read(() -> other.profileSyncUnit(bob).messages.messages(alice, null, 1)).getFirst()
                .state() == ConversationMessage.State.WAITING
                && other.messageDelivery().status(other.read(() -> other.profileSyncUnit(bob).messages
                        .messages(alice, null, 1)).getFirst().message()) != null);
        assertEquals(List.of("Buy this"), ui.texts("messageText"));

        ui.click("blockPerson");
        waitFor(() -> ui.query("personBlocked").isEmpty());
        // connecting causes another attempt
        other.stopNetwork();
        other.startNetwork(NetworkConfig.loopback());
        other.network().peerFound(device.network().self());
        waitFor(() -> ui.texts("messageText").equals(List.of("Buy this", "Buy this too")));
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
