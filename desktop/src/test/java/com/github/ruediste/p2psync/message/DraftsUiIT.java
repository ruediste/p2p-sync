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
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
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
        System.clearProperty(DraftForm.SAVE_INTERVAL_PROPERTY);
        if (app != null)
            stop();
    }

    /** Starts the application and shows the messages. */
    private void start() throws Exception {
        start(new Device());
    }

    private void start(Device newDevice) throws Exception {
        device = newDevice;
        device.start(tempDir.resolve("device.db").toString());
        closed = new CountDownLatch(1);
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
        ui.click("nav-messages");
    }

    /** Opens the conversation with a person. */
    private void write(String person) {
        ui.click("newMessage");
        ui.select("recipients", person);
        ui.key("recipients", "ENTER");
    }

    private void addBob() {
        device.modify(() -> device.profileSyncUnit(alice()).contacts.create(ContactProto.newBuilder()
                .setFirstName("Bob").setProfileId(ProfileId.fromPublicKey(PrivKey.generate(KeyType.ED25519)
                        .publicKey()).toProto()).build()));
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
     * Writes drafts, and leaves the form by showing another page, by selecting
     * another conversation and by quitting. Verifies that the drafts are shown again
     * after a restart, and that clearing the text deletes a draft.
     */
    @Test
    void draftsAreSavedWhenLeavingTheForm() throws Exception {
        start();
        addBob();
        write("Myself");
        ui.type("composeText", "first");
        ui.click("nav-contacts");
        ui.click("nav-messages");
        ui.waitForText("conversations", "Draft: first");

        write("Bob"); // nothing is entered: not stored
        write("Myself");
        assertEquals(List.of("first"), ui.texts("composeText"));
        assertEquals(1, ui.items("conversations").size());
        write("Bob");
        ui.type("composeText", "second");
        stop();

        start();
        assertEquals(2, ui.items("conversations").size());
        ui.select("conversations", "second");
        assertEquals(List.of("second"), ui.texts("composeText"));
        assertEquals(List.of("Bob"), ui.texts("conversationHeading"));

        ui.type("composeText", " "); // a draft without content is deleted
        ui.select("conversations", "first");
        ui.waitForNoText("conversations", "second");
        assertEquals(1, ui.items("conversations").size());
        assertEquals(List.of("first"), ui.texts("composeText"));
    }

    /**
     * Saves using SwingDrive while the form is open. Verifies that the draft is
     * stored, and that further changes are saved to the same draft.
     */
    @Test
    void draftIsSavedOnRequest() throws Exception {
        start();
        write("Myself");
        for (String text : List.of("saved", "changed")) {
            ui.type("composeText", text);
            ui.save();
            ui.waitForText("conversations", text);
            assertEquals(List.of(text), ui.texts("composeText"));
            assertEquals(1, ui.items("conversations").size());
        }
    }

    /** Keeps the form open. Verifies that the draft is saved regularly. */
    @Test
    void draftIsSavedRegularly() throws Exception {
        System.setProperty(DraftForm.SAVE_INTERVAL_PROPERTY, "100");
        start();
        write("Myself");
        ui.type("composeText", "saved");
        ui.waitForText("conversations", "saved");
        ui.type("composeText", "changed");
        ui.waitForText("conversations", "changed");
        assertEquals(List.of("changed"), ui.texts("composeText"));
        assertEquals(1, ui.items("conversations").size());
    }

    /**
     * Attaches files and an invite to a new message, removes one of the files and
     * sends the message to oneself. Verifies the attachments in the form and in the
     * sent message, that a missing file is reported, and that the draft is gone.
     */
    @Test
    void draftWithAttachmentsIsSent() throws Exception {
        start();
        write("Myself");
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

        var draft = device.read(() -> TestMessages.drafts(device.profileSyncUnit(alice()).messages)).getFirst().id();
        device.drafts.addInvite(alice(), draft, TestMessages.invite("join us").invite());
        ui.waitForText("attachment", "join us");
        ui.send("POST", "/ui/click", Map.of("name", "removeAttachment", "matchIndex", 0));
        ui.waitForNoText("attachment", "a.txt");

        ui.type("composeText", "with attachments");
        ui.click("sendMessage");
        ui.waitForText("status", "The message has been delivered");
        ui.waitForText("messageText", "with attachments");
        assertEquals(List.of("b.txt (2.9 KiB)"), ui.texts("attachment"));
        assertEquals(List.of("Invitation to the folder join us. Myself can view and change the files."),
                ui.texts("invitation"));
        assertEquals(List.of(""), ui.texts("composeText"));
        assertEquals(List.of(), device.read(() -> TestMessages.drafts(device.profileSyncUnit(alice()).messages)));
    }

    /**
     * Leaves the form while drafts cannot be saved, by selecting another conversation and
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
        write("Myself");
        ui.type("composeText", "important");
        failing.set(true);

        ui.click("newMessage");
        ui.waitForDialog("Could not save the draft");
        ui.clickText("OK");
        assertEquals(List.of("important"), ui.texts("composeText"));

        ui.click("nav-devices");
        ui.waitForDialog("Could not save the draft");
        ui.clickText("OK");
        ui.click("devicesDetails");
        ui.click("selectProfile-1");
        ui.waitForDialog("Could not save the draft");
        ui.clickText("OK");
        ui.click("nav-messages");
        assertEquals(List.of(), ui.texts("composeText"));

        ui.click("nav-devices");
        ui.click("devicesDetails");
        ui.click("selectProfile-0");
        ui.click("nav-messages");
        assertEquals(List.of("important"), ui.texts("composeText"));

        failing.set(false);
        ui.click("newMessage");
        assertEquals(List.of(), ui.texts("composeText"));
        ui.waitForText("conversations", "important");
    }

    /**
     * Lets the device fail while saving a draft. Verifies that the user is told to
     * restart the application, that the text remains visible while all actions are
     * disabled, and that the application can be closed and started again.
     */
    @Test
    void haltedDeviceIsReported() throws Exception {
        start();
        write("Myself");
        ui.type("composeText", "saved");
        ui.save();
        TestDevices.failCommits(device, () -> true);
        ui.type("composeText", "important");
        ui.click("newMessage");
        ui.waitForDialog("Simulated failure");
        ui.clickText("OK");
        ui.waitForText("deviceHalted", "please restart P2P Sync");
        assertEquals(List.of("important"), ui.texts("composeText"));
        for (String button : List.of("newMessage", "sendMessage", "nav-contacts"))
            assertEquals(false, ui.query(button).get(0).get("enabled"), button);
        stop();

        start();
        ui.waitForText("conversations", "saved");
    }

    /**
     * Cancels and confirms the deletion of a draft. Verifies that only the latter
     * deletes it.
     */
    @Test
    void draftIsDeletedAfterConfirmation() throws Exception {
        start();
        write("Myself");
        ui.type("composeText", "unwanted");
        ui.save();
        ui.waitForText("conversations", "unwanted");
        assertEquals("Delete draft", ui.click("deleteDraft").dialog().get("title"));
        ui.clickText("Cancel");
        assertEquals(List.of("unwanted"), ui.texts("composeText"));
        ui.click("deleteDraft");
        ui.clickText("OK");
        assertEquals(List.of(), ui.items("conversations"));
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
        ui.waitForText("conversations", text);
        ui.select("conversations", text);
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
        device.drafts.update(alice(), id, "theirs");
        ui.waitForText("draftNotice", "The text was changed");
        assertEquals(List.of("theirs"), ui.texts("composeText"));

        ui.type("composeText", "mine");
        device.drafts.update(alice(), id, "theirs 2");
        ui.waitForText("draftNotice", "The text was also changed");
        assertEquals(List.of("mine"), ui.texts("composeText"));
        ui.save();
        assertEquals("mine", device.drafts.text(alice(), id));
        ui.click("newMessage");
        ui.select("recipients", "Myself");
        ui.key("recipients", "ENTER");
        assertEquals(List.of("mine"), ui.texts("composeText"));
        assertEquals(List.of(), ui.texts("draftNotice"));
    }

    /**
     * Sends the draft in the form like another device would do, while there is an
     * unsaved change. Verifies that the entered text is kept in a new draft without
     * the attachment, which is not shown anymore. Then deletes this draft while
     * nothing has been entered. Verifies that the form is cleared. The user has to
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
        var drafts = device.read(() -> TestMessages.drafts(device.profileSyncUnit(alice()).messages));
        assertEquals(List.of("mine"), drafts.stream().map(Draft::textPreview).toList());
        assertNotEquals(id, drafts.get(0).id());

        device.modify(() -> device.profileSyncUnit(alice()).messages.drafts.delete(drafts.get(0).id()));
        ui.waitForText("status", "The draft was deleted on another device");
        assertEquals(List.of(""), ui.texts("composeText"));
        ui.waitForNoText("conversations", "Draft:");
    }
}
