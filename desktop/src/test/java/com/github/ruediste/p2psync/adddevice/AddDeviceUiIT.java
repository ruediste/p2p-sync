package com.github.ruediste.p2psync.adddevice;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.ui.DesktopApp;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

/**
 * Adds a device using the windows of both devices, and tests what is told about the
 * devices. Requires a display.
 */
@Tag("integration")
public class AddDeviceUiIT {
    /** A device with its window. */
    private static final class App implements AutoCloseable {
        final Device device = new Device();
        final AtomicBoolean connected = new AtomicBoolean(true);
        DesktopApp app;
        SwingDriveServer server;
        SwingDriveClient ui;

        App(Path database, String name) {
            device.start(database.toString(), name);
            device.startNetwork(NetworkConfig.loopback());
        }

        void show() throws Exception {
            device.terms.accept();
            app = new DesktopApp(device, () -> {
            }, connected::get);
            app.showWindow();
            server = SwingDriveServer.start(0, app::frame, app::saveInput);
            ui = new SwingDriveClient(server.port());
            waitFor(() -> app.frame() != null && app.frame().isShowing());
        }

        /** The driver finds the components of all windows shown. */
        void setVisible(boolean visible) throws Exception {
            SwingUtilities.invokeAndWait(() -> app.frame().setVisible(visible));
        }

        @Override
        public void close() {
            if (server != null)
                server.close();
            if (app != null)
                app.close();
            device.close();
        }
    }

    @TempDir
    Path tempDir;

    private App existing;
    private App added;
    private ProfileId alice;

    /** Only the existing device has a profile. */
    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        existing = new App(tempDir.resolve("existing.db"), "Laptop");
        alice = existing.device.createProfile("Alice");
        existing.device.modify(() -> existing.device.profileSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName("Bob").build()));
        added = new App(tempDir.resolve("added.db"), "Computer at home");
        existing.show();
        added.show();
        existing.device.network().peerFound(added.device.network().self());
        added.device.network().peerFound(existing.device.network().self());
    }

    @AfterEach
    void tearDown() {
        if (added != null)
            added.close();
        if (existing != null)
            existing.close();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    /**
     * Selects the new device by its name, enters a wrong PIN, one which is not complete, and
     * the right one. Verifies that both windows tell what has happened, that the new one
     * then shows the messages page and the contact, and that both devices are listed. The details
     * show what they have received, and changing when to warn applies to the other device.
     */
    @Test
    void deviceIsAddedByPin() throws Exception {
        existing.ui.click("nextSteps-addDevice");
        existing.ui.waitForText("addDeviceStatus", "It then appears here");
        added.ui.click("setup-useExisting");
        added.ui.waitForText("newDeviceStatus", "On your other device");
        existing.ui.waitForText("waitingDevice-0", "Computer at home");
        existing.ui.click("waitingDevice-0");
        existing.ui.waitForText("addDeviceStatus", "Computer at home");
        waitFor(() -> !existing.ui.texts("shownPin").isEmpty());
        String pin = existing.ui.texts("shownPin").get(0);
        added.ui.waitForText("newDeviceStatus", "Enter the PIN");

        added.ui.type("pin", "12");
        added.ui.click("enterPin");
        added.ui.waitForText("newDeviceStatus", "The PIN has 6 digits");
        added.ui.type("pin", pin.startsWith("1") ? "2" + pin.substring(1) : "1" + pin.substring(1));
        added.ui.click("enterPin");
        added.ui.waitForText("newDeviceStatus", "The PIN is wrong. 2 entries remaining");
        existing.ui.waitForText("wrongPinEntered", "2 entries remaining");
        assertEquals(0, added.device.profileConfigurations().size());

        added.ui.type("pin", pin);
        added.ui.click("enterPin");
        existing.ui.waitForText("addDeviceStatus", "now uses your profile");
        added.ui.waitForText("status", "now uses your profile");
        assertArrayEquals(existing.device.exportAccessKey(alice), added.device.exportAccessKey(alice));
        existing.setVisible(false);
        added.ui.click("nav-contacts");
        added.ui.waitForText("contactList", "Bob");

        added.setVisible(false);
        existing.setVisible(true);
        existing.ui.click("addDevice-done");
        existing.ui.waitForText("myDevice-0", "Laptop");
        existing.ui.waitForText("myDevice-1", "Computer at home");
        // the new device first has to know that it has been added
        waitFor(() -> added.device.read(() -> added.device.hasProfileSyncUnit(alice)
                && added.device.profileSyncUnit(alice).needsAcknowledgment()));
        // normally happens after a while
        added.device.modify(() -> added.device.profileSyncUnit(alice).acknowledge(System.currentTimeMillis()));
        existing.ui.waitForText("devicesSummary", "Your data is on 2 devices");
        // without opening the page again
        existing.ui.waitForText("syncOverview", "Connected to 1 device");
        existing.ui.waitForText("myDevice-1", "Connected");
        // otherwise, the devices tell each other within a minute what they have received
        added.device.network().syncNow();
        waitFor(() -> added.device.reception.overview(alice, System.currentTimeMillis()).devices().get(0)
                .lastUpdated() != null);
        existing.ui.click("devicesSyncNow");
        existing.ui.waitForText("myDevice-1", "Last updated just now");
        existing.ui.click("devicesDetails");
        existing.ui.waitForText("reception-0", "Has the changes of Computer at home up to");
        existing.ui.waitForText("reception-0", "List of photos");
        existing.ui.waitForText("device-0-1", "Last updated: ");
        existing.ui.select("missingChangesWarning-0", "2 weeks");
        waitFor(() -> added.device.reception.overview(alice, System.currentTimeMillis()).warningDays() == 14);
        existing.ui.click("nav-devices");
        var peer = added.device.network().self();
        added.device.stopNetwork();
        existing.ui.waitForText("syncOverview", "Not connected to any of your devices");
        existing.ui.waitForText("myDevice-1", "Not connected");
        existing.device.network().peerLost(peer);
        existing.ui.click("devicesSyncNow");
        existing.ui.waitForText("status", "\"Computer at home\" cannot be reached at the moment");
    }

    /**
     * Leaves the page while the other device shows the PIN. Verifies that the other window
     * tells it, and offers to try again.
     */
    @Test
    void leavingThePageEndsTheAttempt() throws Exception {
        added.ui.click("setup-useExisting");
        existing.ui.click("nextSteps-addDevice");
        existing.ui.waitForText("waitingDevice-0", "Computer at home");
        existing.ui.click("waitingDevice-0");
        added.ui.waitForText("newDeviceStatus", "Enter the PIN");
        added.ui.click("useExisting-back");
        existing.ui.waitForText("addDeviceStatus", "was not added");
        assertTrue(existing.ui.query("shownPin").isEmpty());
        assertEquals(1, added.ui.query("setup-useExisting").size());
        existing.ui.click("addDevice-again");
        existing.ui.waitForText("addDeviceStatus", "It then appears here");
    }

    /**
     * Uses a profile on a single device. Verifies that the main pages tell so, except
     * for the messages page suggesting it as a next step, that the button leads to
     * adding a device, and that a missing network is more important.
     */
    @Test
    void statusLineTellsWhatToDo() throws Exception {
        assertTrue(existing.ui.query("statusHint").isEmpty());
        existing.ui.click("nav-contacts");
        existing.ui.waitForText("statusHint", "Your data is only on this computer.");
        existing.ui.click("statusAction");
        existing.ui.waitForText("addDeviceStatus", "Start P2P Sync on the other device");
        assertTrue(existing.ui.query("statusHint").isEmpty());

        existing.connected.set(false);
        existing.ui.click("nav-messages");
        existing.ui.waitForText("statusHint", "No network");
        assertTrue(existing.ui.query("statusAction").isEmpty());
        existing.ui.click("nav-devices");
        existing.ui.waitForText("devicesSummary", "Your data is only on this computer.");
        assertEquals("", existing.ui.texts("syncOverview").getFirst());
        existing.ui.click("devicesSyncNow");
        existing.ui.waitForText("status", "You have no other device yet.");
        existing.ui.click("devicesDetails");
        existing.ui.waitForText("profileSyncStatus-0", "There is no other device with this profile");
        existing.ui.click("profileAddDevice-0");
        existing.ui.waitForText("addDeviceStatus", "Start P2P Sync on the other device");
    }

    /**
     * Hides the suggestions of a profile on a single device. Verifies that they disappear, and
     * that the status line then warns on the messages page too.
     */
    @Test
    void hidingSuggestionsKeepsWarning() throws Exception {
        existing.ui.click("nextSteps-hide");
        existing.ui.waitForText("statusHint", "Your data is only on this computer.");
        assertTrue(existing.ui.query("nextSteps").isEmpty());
    }
}
