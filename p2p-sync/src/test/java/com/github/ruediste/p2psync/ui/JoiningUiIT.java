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

import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.node.NetworkConfig;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.sync.TestSyncUnits;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;
import com.google.protobuf.ByteString;

/**
 * Tests what the application shows for a user which was imported. Requires a
 * display.
 */
@Tag("integration")
public class JoiningUiIT {
    @TempDir
    Path tempDir;

    /**
     * Shows the contacts of an imported user, before another node hosting the user
     * is known. Verifies that the page tells that they are not available, and that
     * they appear once such a node is found, while the page remains open. Also
     * verifies the synchronization status on the users page before and afterwards.
     */
    @Test
    void contactsAppearAfterJoining() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        try (Node other = new Node(); Node node = new Node()) {
            other.start(tempDir.resolve("other.db").toString());
            var alice = other.createUser("Alice");
            other.modify(() -> other.userSyncUnit(alice).contacts
                    .create(ContactProto.newBuilder().setFirstName("Bob").build()));
            other.startNetwork(NetworkConfig.loopback());
            node.start(tempDir.resolve("node.db").toString());
            node.importUserKeyPair(other.exportUserKeyPair(alice));
            node.startNetwork(NetworkConfig.loopback());

            var closed = new CountDownLatch(1);
            var app = new DesktopApp(node, closed::countDown);
            app.showWindow();
            try (var server = SwingDriveServer.start(0, app::frame, app::saveInput)) {
                var ui = new SwingDriveClient(server.port());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (app.frame() == null || !app.frame().isShowing()) {
                    assertTrue(System.nanoTime() < deadline, "The window did not appear");
                    Thread.sleep(10);
                }
                ui.click("nav-users");
                ui.waitForText("userSyncStatus-0", "not available on this node yet");
                ui.waitForText("userSyncStatus-0", "No other node");
                ui.click("syncNow");
                ui.waitForText("status", "No other node has been found");
                ui.click("nav-contacts");
                ui.waitForText("contacts-unavailable", "not available on this node yet");
                assertFalse(node.hasUserSyncUnit(alice));

                node.network().peerFound(other.network().self());
                ui.waitForText("contactList", "Bob");
                assertEquals(1, ui.items("contactList").size());

                ui.click("nav-users");
                ui.waitForText("userSyncStatus-0", "Last synchronized");
                ui.waitForText("userSyncStatus-0", "1 other node");
                ui.waitForNoText("userSyncStatus-0", "not available");
                ui.click("syncNow");
                ui.waitForText("status", "Synchronizing with 1 node");
            } finally {
                app.close();
                assertTrue(closed.await(10, TimeUnit.SECONDS));
            }
        }
    }

    /**
     * A node has received a snapshot from another one which is lost. Verifies that
     * the users page tells which one it is waiting for, that switching is only
     * offered once a further node hosting the user is known, and that the contacts
     * are available after clicking the button.
     */
    @Test
    void userSwitchesToAnotherNode() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        try (Node other = new Node(); Node node = new Node()) {
            other.start(tempDir.resolve("other.db").toString());
            var alice = other.createUser("Alice");
            other.modify(() -> other.userSyncUnit(alice).contacts
                    .create(ContactProto.newBuilder().setFirstName("Bob").build()));
            other.startNetwork(NetworkConfig.loopback());
            node.start(tempDir.resolve("node.db").toString());
            node.importUserKeyPair(other.exportUserKeyPair(alice));
            var supplier = JoinSupplierProto.newBuilder().setNodeName("lost laptop")
                    .setPeerId(ByteString.copyFrom(PeerId.random().getBytes())).build();
            node.modify(() -> other.read(() -> TestSyncUnits.transferSnapshot(other.userSyncUnit(alice),
                    node.findAnyUserSyncUnit(alice), supplier)));
            node.startNetwork(NetworkConfig.loopback());

            var closed = new CountDownLatch(1);
            var app = new DesktopApp(node, closed::countDown);
            app.showWindow();
            try (var server = SwingDriveServer.start(0, app::frame, app::saveInput)) {
                var ui = new SwingDriveClient(server.port());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (app.frame() == null || !app.frame().isShowing()) {
                    assertTrue(System.nanoTime() < deadline, "The window did not appear");
                    Thread.sleep(10);
                }
                ui.click("nav-users");
                ui.waitForText("userSyncStatus-0", "Waiting for the node \"lost laptop\"");
                ui.waitForNoText("userSyncStatus-0", "another node instead");

                node.network().peerFound(other.network().self());
                ui.waitForText("userSyncStatus-0", "another node instead");
                assertFalse(node.hasUserSyncUnit(alice));
                ui.click("switchSupplier-0");
                ui.waitForText("userSyncStatus-0", "Last synchronized");
                ui.waitForNoText("userSyncStatus-0", "lost laptop");
                ui.click("nav-contacts");
                ui.waitForText("contactList", "Bob");
            } finally {
                app.close();
                assertTrue(closed.await(10, TimeUnit.SECONDS));
            }
        }
    }
}
