package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.ui.DesktopApp;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

/**
 * Tests writing and sending drafts using the UI of the running application,
 * without a network. Requires a display.
 */
@Tag("integration")
public class DraftsUiIT {
    @TempDir
    Path tempDir;

    private Device device;
    private DesktopApp app;
    private SwingDriveServer server;
    private SwingDriveClient ui;
    private CountDownLatch closed;

    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        try (Device prepared = new Device()) {
            prepared.start(tempDir.resolve("device.db").toString());
            prepared.createProfile("Alice");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        System.clearProperty(MessagesPage.SAVE_INTERVAL_PROPERTY);
        if (app != null)
            stop();
    }

    /** Starts the application and shows the drafts. */
    private void start() throws Exception {
        start(new Device());
    }

    private void start(Device newDevice) throws Exception {
        device = newDevice;
        device.start(tempDir.resolve("device.db").toString());
        closed = new CountDownLatch(1);
        app = new DesktopApp(device, closed::countDown);
        app.showWindow();
        server = SwingDriveServer.start(0, app::frame, app::saveInput);
        ui = new SwingDriveClient(server.port());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (app.frame() == null || !app.frame().isShowing()) {
            assertTrue(System.nanoTime() < deadline, "The window did not appear");
            Thread.sleep(10);
        }
        ui.click("nav-messages");
        ui.click("messages-drafts");
    }

    /** Quits the application like the user does. */
    private void stop() throws Exception {
        app.close();
        assertTrue(closed.await(10, TimeUnit.SECONDS));
        app = null;
        server.close();
        device.close();
    }

    /**
     * Writes drafts, and leaves the form by showing another page, by writing
     * another message and by quitting. Verifies that the drafts are available after
     * a restart, except for those without content.
     */
    @Test
    void draftsAreSavedWhenLeavingTheForm() throws Exception {
        start();
        ui.click("newMessage");
        ui.type("composeText", "first");
        ui.click("nav-overview");
        ui.click("nav-messages");
        ui.waitForText("messageList", "first");

        ui.click("newMessage"); // only a recipient: not stored
        ui.select("messageRecipient", "Myself");
        ui.click("newMessage");
        ProfileId bob = ProfileId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey());
        ui.type("messageRecipient", bob.hex());
        ui.type("composeText", "second");
        stop();

        start();
        assertEquals(2, ui.items("messageList").size());
        ui.select("messageList", "second");
        assertEquals(List.of("second"), ui.texts("composeText"));
        assertEquals(List.of(bob.hex()), ui.texts("messageRecipient"));

        ui.type("composeText", " "); // a draft without content is deleted
        ui.select("messageList", "first");
        ui.waitForNoText("messageList", "second");
        assertEquals(1, ui.items("messageList").size());
        assertEquals(List.of("first"), ui.texts("composeText"));
    }

    /**
     * Saves using SwingDrive while the form is open. Verifies that the draft is
     * stored, and that further changes are saved to the same draft.
     */
    @Test
    void draftIsSavedOnRequest() throws Exception {
        start();
        ui.click("newMessage");
        for (String text : List.of("saved", "changed")) {
            ui.type("composeText", text);
            ui.save();
            ui.waitForText("messageList", text);
            assertEquals(List.of(text), ui.texts("composeText"));
            assertEquals(1, ui.items("messageList").size());
        }
    }

    /** Keeps the form open. Verifies that the draft is saved regularly. */
    @Test
    void draftIsSavedRegularly() throws Exception {
        System.setProperty(MessagesPage.SAVE_INTERVAL_PROPERTY, "100");
        start();
        ui.click("newMessage");
        ui.type("composeText", "saved");
        ui.waitForText("messageList", "saved");
        ui.type("composeText", "changed");
        ui.waitForText("messageList", "changed");
        assertEquals(List.of("changed"), ui.texts("composeText"));
        assertEquals(1, ui.items("messageList").size());
    }

    /**
     * Attaches files and an invite to a new message, removes one of the files and
     * sends the message to oneself. Verifies the attachments in the form and in the
     * sent message, that a missing file is reported, and that the draft is gone.
     */
    @Test
    void draftWithAttachmentsIsSent() throws Exception {
        start();
        ui.click("newMessage");
        ui.click("attachFiles");
        ui.chooseFile(Files.write(tempDir.resolve("a.txt"), new byte[10]),
                Files.write(tempDir.resolve("b.txt"), new byte[3000]));
        ui.waitForText("attachment", "b.txt");
        ui.waitForEnabled("attachFiles");
        assertEquals(List.of("a.txt (10 bytes)", "b.txt (2.9 KiB)"), ui.texts("attachment"));

        ui.click("attachFiles");
        ui.chooseFile(tempDir.resolve("missing"));
        ui.waitForDialog("is not a file");
        ui.clickText("OK");
        ui.waitForEnabled("attachFiles");

        var draft = device.read(() -> device.profileSyncUnit(alice()).messages.drafts.list(null, 10)).getFirst().id();
        device.drafts.addInvite(alice(), draft, TestMessages.invite("join us").invite());
        ui.waitForText("attachment", "join us");
        ui.send("POST", "/ui/click", Map.of("name", "removeAttachment", "matchIndex", 0));
        ui.waitForNoText("attachment", "a.txt");

        ui.select("messageRecipient", "Myself");
        ui.type("composeText", "with attachments");
        ui.click("sendMessage");
        ui.waitForText("status", "The message has been delivered");
        ui.waitForText("messageList", "with attachments");
        ui.select("messageList", "with attachments");
        assertEquals(List.of("b.txt (2.9 KiB)", "Invitation to the folder \"join us\" as editor"),
                ui.texts("attachment"));
        ui.click("messages-drafts");
        assertEquals(List.of(), ui.items("messageList"));
    }

    /**
     * Leaves the form while drafts cannot be saved, by showing another folder and
     * by selecting another profile. Verifies that the form stays open in the first
     * case, that the content is shown again once the profile is selected again in the
     * second case, and that it can be saved as soon as the problem is solved.
     */
    @Test
    void contentIsKeptIfSavingFails() throws Exception {
        try (Device prepared = new Device()) {
            prepared.start(tempDir.resolve("device.db").toString());
            prepared.createProfile("Bob");
        }
        var failing = new AtomicBoolean();
        start(new Device() {
            @Override
            public synchronized <T> T modifySilently(Supplier<T> modification) {
                if (failing.get())
                    throw new IllegalStateException("Simulated failure");
                return super.modifySilently(modification);
            }
        });
        ui.click("newMessage");
        ui.type("composeText", "important");
        failing.set(true);

        ui.click("messages-inbox");
        ui.waitForDialog("Could not save the draft");
        ui.clickText("OK");
        assertEquals(List.of("important"), ui.texts("composeText"));

        ui.click("nav-profiles");
        ui.waitForDialog("Could not save the draft");
        ui.clickText("OK");
        ui.click("selectProfile-1");
        ui.waitForDialog("Could not save the draft");
        ui.clickText("OK");
        ui.click("nav-messages");
        assertEquals(List.of(), ui.texts("composeText"));

        ui.click("nav-profiles");
        ui.click("selectProfile-0");
        ui.click("nav-messages");
        assertEquals(List.of("important"), ui.texts("composeText"));

        failing.set(false);
        ui.click("messages-inbox");
        assertEquals(List.of(), ui.texts("composeText"));
        ui.click("messages-drafts");
        ui.waitForText("messageList", "important");
    }

    /**
     * Lets the device fail while saving a draft. Verifies that the user is told to
     * restart the application, that the text remains visible while all actions are
     * disabled, and that the application can be closed and started again.
     */
    @Test
    void blockedDeviceIsReported() throws Exception {
        start();
        ui.click("newMessage");
        ui.type("composeText", "saved");
        ui.save();
        TestDevices.failCommits(device, () -> true);
        ui.type("composeText", "important");
        ui.click("messages-inbox");
        ui.waitForDialog("Simulated failure");
        ui.clickText("OK");
        ui.waitForText("deviceBlocked", "please restart p2p-sync");
        assertEquals(List.of("important"), ui.texts("composeText"));
        for (String button : List.of("messages-inbox", "sendMessage", "nav-overview"))
            assertEquals(false, ui.query(button).get(0).get("enabled"), button);
        stop();

        start();
        ui.waitForText("messageList", "saved");
    }

    /**
     * Cancels and confirms the deletion of a draft. Verifies that only the latter
     * deletes it.
     */
    @Test
    void draftIsDeletedAfterConfirmation() throws Exception {
        start();
        ui.click("newMessage");
        ui.type("composeText", "unwanted");
        ui.click("messages-drafts");
        ui.waitForText("messageList", "unwanted");
        ui.select("messageList", "unwanted");
        assertEquals("Delete draft", ui.click("deleteDraft").dialog().get("title"));
        ui.clickText("Cancel");
        assertEquals(List.of("unwanted"), ui.texts("composeText"));
        ui.click("deleteDraft");
        ui.clickText("OK");
        assertEquals(List.of(), ui.items("messageList"));
        ui.waitForText("status", "Deleted the draft");
    }

    // ------------------------------------------------------------------
    // Changes of other devices
    // ------------------------------------------------------------------

    private ProfileId alice() {
        return DeviceProfileConfigs.profileId(device.profileConfigurations().get(0));
    }

    /** Shows a draft to oneself in the form, and returns its id. */
    private FullGuid openDraft(String text) throws Exception {
        start();
        FullGuid id = device.drafts.create(alice(), alice(), text);
        ui.waitForText("messageList", text);
        ui.select("messageList", text);
        assertEquals(List.of(text), ui.texts("composeText"));
        return id;
    }

    /**
     * Changes the draft in the form like another device would do, first while nothing
     * has been entered and then while there is an unsaved change. Verifies that the
     * new text is shown in the first case, that the entered text is kept and saved
     * in the second case, and that the user is told in both cases.
     */
    @Test
    void draftIsChangedByAnotherDevice() throws Exception {
        FullGuid id = openDraft("first");
        device.drafts.update(alice(), id, alice(), "theirs");
        ui.waitForText("draftNotice", "The text was changed");
        assertEquals(List.of("theirs"), ui.texts("composeText"));

        ui.type("composeText", "mine");
        device.drafts.update(alice(), id, alice(), "theirs 2");
        ui.waitForText("draftNotice", "The text was also changed");
        assertEquals(List.of("mine"), ui.texts("composeText"));
        ui.save();
        assertEquals("mine", device.drafts.text(alice(), id));
        ui.click("messages-drafts");
        ui.click("newMessage");
        assertEquals(List.of(), ui.texts("draftNotice"));
    }

    /**
     * Sends the draft in the form like another device would do, while there is an
     * unsaved change. Verifies that the entered text is kept in a new draft without
     * the attachment, which is not shown anymore. Then deletes this draft while
     * nothing has been entered. Verifies that the form is closed. The user has to
     * be told both times.
     */
    @Test
    void draftIsRemovedByAnotherDevice() throws Exception {
        FullGuid id = openDraft("first");
        device.modify(() -> device.profileSyncUnit(alice()).messages.drafts.addAttachment(id,
                TestMessages.invite("join us")));
        ui.waitForText("attachment", "join us");
        ui.type("composeText", "mine");
        device.messages.sendDraft(alice(), id);
        ui.waitForText("draftNotice", "sent on another device");
        assertEquals(List.of("mine"), ui.texts("composeText"));
        assertEquals(List.of(), ui.texts("attachment"));
        ui.save();
        var drafts = device.read(() -> device.profileSyncUnit(alice()).messages.drafts.list(null, 10));
        assertEquals(List.of("mine"), drafts.stream().map(Draft::textPreview).toList());
        assertNotEquals(id, drafts.get(0).id());

        device.modify(() -> device.profileSyncUnit(alice()).messages.drafts.delete(drafts.get(0).id()));
        ui.waitForText("status", "The draft was deleted on another device");
        assertEquals(List.of(), ui.texts("composeText"));
        assertEquals(List.of(), ui.items("messageList"));
    }
}
