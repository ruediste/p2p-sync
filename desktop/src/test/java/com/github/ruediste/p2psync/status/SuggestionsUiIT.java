package com.github.ruediste.p2psync.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.contact.ContactCode;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.ui.DesktopApp;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

/** Tests the suggestions on the messages page. Requires a display. */
@Tag("integration")
public class SuggestionsUiIT {
    @TempDir
    Path tempDir;

    private Device device;
    private Device computer;
    private ProfileId alice;
    private DesktopApp app;
    private SwingDriveServer server;
    private SwingDriveClient ui;

    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        device = new Device();
        device.start(tempDir.resolve("device.db").toString(), "Laptop");
        computer = new Device();
        computer.start(tempDir.resolve("computer.db").toString(), "Computer at home");
        alice = device.createProfile("Alice");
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
        computer.close();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(20);
        }
    }

    private void addContact() {
        var bob = ProfileId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey());
        device.modify(() -> device.profileSyncUnit(alice).contacts.add(new ContactCode(bob, "Bob")));
    }

    private void addDevice() {
        TestDevices.importAndJoin(computer, device.exportAccessKey(alice), device);
    }

    private void assertSuggested(String... expected) throws InterruptedException {
        waitFor(() -> Stream.of("addDevice", "addContact", "writeMessage", "addFolder", "backUpPhotos")
                .filter(name -> !ui.query("nextSteps-" + name).isEmpty()).toList().equals(List.of(expected)));
    }

    /**
     * Uses a new profile. Verifies that everything is suggested, and that the buttons lead to the
     * pages where it can be done.
     */
    @Test
    void newProfile() throws Exception {
        assertSuggested("addDevice", "addContact", "addFolder", "backUpPhotos");
        ui.click("nextSteps-addFolder");
        waitFor(() -> !ui.query("createFolder").isEmpty());
        ui.click("nav-messages");
        ui.click("nextSteps-backUpPhotos");
        waitFor(() -> !ui.query("photosBackup").isEmpty());
        ui.click("nav-messages");
        ui.click("nextSteps-addContact");
        waitFor(() -> !ui.query("addContactCode").isEmpty());
    }

    /**
     * Adds a contact. Verifies that writing a message is suggested instead, and that the button
     * asks who to write to.
     */
    @Test
    void withContact() throws Exception {
        addContact();
        assertSuggested("addDevice", "writeMessage", "addFolder", "backUpPhotos");
        ui.click("nextSteps-writeMessage");
        ui.waitForText("recipients", "Bob");
    }

    /** Adds a second device. Verifies that this is not suggested anymore. */
    @Test
    void withSecondDevice() throws Exception {
        addDevice();
        assertSuggested("addContact", "addFolder", "backUpPhotos");
    }

    /**
     * Adds a contact and a second device, then a folder, and hides the rest. Verifies
     * that only what is missing is suggested, and that the suggestions disappear.
     */
    @Test
    void withContactAndSecondDevice() throws Exception {
        addContact();
        addDevice();
        assertSuggested("writeMessage", "addFolder", "backUpPhotos");
        device.folders.create(alice, "Documents");
        assertSuggested("writeMessage", "backUpPhotos");
        ui.click("nextSteps-hide");
        assertSuggested();
        assertEquals(List.of(), ui.query("nextSteps"));
    }
}
