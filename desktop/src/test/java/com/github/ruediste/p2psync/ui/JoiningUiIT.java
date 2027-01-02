package com.github.ruediste.p2psync.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.sync.TestSyncUnits;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;
import com.google.protobuf.ByteString;

/**
 * Tests what the application shows for a profile which was imported. Requires a
 * display.
 */
@Tag("integration")
public class JoiningUiIT {
    @TempDir
    Path tempDir;

    /**
     * Shows the contacts of an imported profile, before another device hosting the profile
     * is known. Verifies that the page tells that they are not available, and that
     * they appear once such a device is found, while the page remains open. Also
     * verifies the synchronization status on the profiles page before and afterwards.
     */
    @Test
    void contactsAppearAfterJoining() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        try (Device other = new Device(); Device device = new Device()) {
            other.start(tempDir.resolve("other.db").toString());
            var alice = other.createProfile("Alice");
            other.modify(() -> other.profileSyncUnit(alice).contacts
                    .create(ContactProto.newBuilder().setFirstName("Bob").build()));
            other.startNetwork(NetworkConfig.loopback());
            device.start(tempDir.resolve("device.db").toString());
            device.importAccessKey(other.exportAccessKey(alice));
            device.startNetwork(NetworkConfig.loopback());

            var closed = new CountDownLatch(1);
            device.terms.accept();
            var app = new DesktopApp(device, closed::countDown);
            app.showWindow();
            try (var server = SwingDriveServer.start(0, app::frame, app::saveInput)) {
                var ui = new SwingDriveClient(server.port());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (app.frame() == null || !app.frame().isShowing()) {
                    assertTrue(System.nanoTime() < deadline, "The window did not appear");
                    Thread.sleep(10);
                }
                ui.click("nav-devices");
                ui.click("devicesDetails");
                ui.waitForText("profileSyncStatus-0", "not available on this computer yet");
                ui.waitForText("profileSyncStatus-0", "No other device with this profile can be found");
                ui.click("syncNow");
                ui.waitForText("status", "No other device with your profile can be found");
                ui.click("nav-contacts");
                ui.waitForText("contacts-unavailable", "not available on this computer yet");
                assertFalse(device.hasProfileSyncUnit(alice));

                device.network().peerFound(other.network().self());
                ui.waitForText("contactList", "Bob");
                assertEquals(1, ui.items("contactList").size());

                ui.click("nav-devices");
                ui.click("devicesDetails");
                ui.waitForText("profileSyncStatus-0", "Last synchronized");
                ui.waitForText("profileSyncStatus-0", "Connected to ");
                ui.waitForNoText("profileSyncStatus-0", "not available");
                ui.click("syncNow");
                ui.waitForText("status", "Synchronizing with \"" + other.name() + "\"");
            } finally {
                app.close();
                assertTrue(closed.await(10, TimeUnit.SECONDS));
            }
        }
    }

    /**
     * A device has received a snapshot from another one which is lost. Verifies that
     * the profiles page tells which one it is waiting for, that switching is only
     * offered once a further device hosting the profile is known, and that the contacts
     * are available after clicking the button.
     */
    @Test
    void profileSwitchesToAnotherDevice() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        try (Device other = new Device(); Device device = new Device()) {
            other.start(tempDir.resolve("other.db").toString());
            var alice = other.createProfile("Alice");
            other.modify(() -> other.profileSyncUnit(alice).contacts
                    .create(ContactProto.newBuilder().setFirstName("Bob").build()));
            other.startNetwork(NetworkConfig.loopback());
            device.start(tempDir.resolve("device.db").toString());
            device.importAccessKey(other.exportAccessKey(alice));
            var supplier = JoinSupplierProto.newBuilder().setDeviceName("lost laptop")
                    .setPeerId(ByteString.copyFrom(PeerId.random().getBytes())).build();
            device.modify(() -> other.read(() -> TestSyncUnits.transferSnapshot(other.profileSyncUnit(alice),
                    device.findAnyProfileSyncUnit(alice), supplier)));
            device.startNetwork(NetworkConfig.loopback());

            var closed = new CountDownLatch(1);
            device.terms.accept();
            var app = new DesktopApp(device, closed::countDown);
            app.showWindow();
            try (var server = SwingDriveServer.start(0, app::frame, app::saveInput)) {
                var ui = new SwingDriveClient(server.port());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (app.frame() == null || !app.frame().isShowing()) {
                    assertTrue(System.nanoTime() < deadline, "The window did not appear");
                    Thread.sleep(10);
                }
                ui.click("nav-devices");
                ui.click("devicesDetails");
                ui.waitForText("profileSyncStatus-0", "Waiting for the device \"lost laptop\"");
                ui.waitForNoText("profileSyncStatus-0", "another device instead");

                device.network().peerFound(other.network().self());
                ui.waitForText("profileSyncStatus-0", "another device instead");
                assertFalse(device.hasProfileSyncUnit(alice));
                ui.click("switchSupplier-0");
                ui.waitForText("profileSyncStatus-0", "Last synchronized");
                ui.waitForNoText("profileSyncStatus-0", "lost laptop");
                ui.click("nav-contacts");
                ui.waitForText("contactList", "Bob");
            } finally {
                app.close();
                assertTrue(closed.await(10, TimeUnit.SECONDS));
            }
        }
    }
}
