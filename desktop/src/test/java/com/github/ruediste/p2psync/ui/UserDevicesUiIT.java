package com.github.ruediste.p2psync.ui;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.Window;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import javax.swing.SwingUtilities;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;
import com.github.ruediste.p2psync.user.UserQrCode;

/**
 * Tests removing a user from a device while another device hosts it too, and
 * managing the devices on the users page. Requires a display.
 */
@Tag("integration")
public class UserDevicesUiIT {
    @TempDir
    Path tempDir;

    private final Device other = new Device();
    private Device device = new Device();
    private UserId alice;
    private final CountDownLatch closed = new CountDownLatch(1);
    private DesktopApp app;
    private SwingDriveServer server;
    private SwingDriveClient ui;

    /**
     * Both devices host alice, but the one with the window does not know the other.
     */
    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        other.start(tempDir.resolve("other.db").toString());
        alice = other.createUser("Alice");
        other.startNetwork(NetworkConfig.loopback());
        String file = tempDir.resolve("device.db").toString();
        device.start(file);
        device.importUserKeyPair(other.exportUserKeyPair(alice));
        device.startNetwork(NetworkConfig.loopback());
        device.network().peerFound(other.network().self());
        waitFor(() -> device.hasUserSyncUnit(alice));
        device.close();
        device = new Device();
        device.start(file);
        device.startNetwork(NetworkConfig.loopback());
        device.modify(() -> device.userSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName("Bob").build()));

        app = new DesktopApp(device, closed::countDown);
        app.showWindow();
        server = SwingDriveServer.start(0, app::frame, app::saveInput);
        ui = new SwingDriveClient(server.port());
        waitFor(() -> app.frame() != null && app.frame().isShowing());
        ui.click("nav-users");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null)
            server.close();
        if (app != null) {
            app.close();
            assertTrue(closed.await(10, TimeUnit.SECONDS));
        }
        device.close();
        other.close();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(10);
        }
    }

    /**
     * Removes the user while the other device cannot be reached, and chooses to wait.
     * Verifies that the page tells what it is waiting for, and that the user
     * disappears after the other device has received the contact created before.
     */
    @Test
    void userIsRemovedAfterPassingOnChanges() throws Exception {
        ui.click("removeUser-0");
        ui.waitForDialog("No other device hosting the user can be reached");
        ui.clickText("Wait");
        ui.waitForText("userSyncStatus-0", "being removed from this device");
        assertFalse(device.hasUserSyncUnit(alice));
        assertNotNull(device.findAnyUserSyncUnit(alice));

        device.network().peerFound(other.network().self());
        waitFor(() -> device.userConfigurations().isEmpty());
        assertNull(device.findAnyUserSyncUnit(alice));
        waitFor(() -> other.read(() -> other.userSyncUnit(alice).contacts.list().size()) == 1);
        waitFor(() -> ui.query("removeUser-0").isEmpty());
    }

    /**
     * Removes the user without waiting for the other device. Verifies that the user
     * is removed immediately, and that the other device does not have the contact.
     */
    @Test
    void userIsRemovedWithoutWaiting() throws Exception {
        ui.click("removeUser-0");
        ui.waitForDialog("No other device hosting the user can be reached");
        ui.clickText("Remove now");
        waitFor(() -> device.userConfigurations().isEmpty());
        assertEquals(0, other.read(() -> other.userSyncUnit(alice).contacts.list().size()));
    }

    /**
     * Shows the QR code of the user. Verifies that a warning appears first, and
     * that
     * scanning what is painted results in the exported user.
     */
    @Test
    void qrCodeContainsUser() throws Exception {
        ui.click("showQrCode-0");
        ui.waitForDialog("Everybody who sees");
        assertTrue(ui.query("userQrCode").isEmpty());
        ui.clickText("OK");
        ui.waitForDialog("Scan QR code");
        var luminance = new AtomicReference<byte[]>();
        var size = new Dimension();
        SwingUtilities.invokeAndWait(() -> {
            var code = Arrays.stream(Window.getWindows()).filter(Window::isShowing)
                    .map(window -> find(window, "userQrCode")).filter(Objects::nonNull).findFirst().orElseThrow();
            size.setSize(code.getSize());
            var image = new BufferedImage(size.width, size.height, BufferedImage.TYPE_BYTE_GRAY);
            var graphics = image.createGraphics();
            code.paint(graphics);
            graphics.dispose();
            luminance.set(((DataBufferByte) image.getRaster().getDataBuffer()).getData());
        });
        String content = UserQrCode.scan(luminance.get(), size.width, size.width, size.height).orElseThrow();
        assertArrayEquals(device.exportUserKeyPair(alice), UserQrCode.parse(content).orElseThrow());
        ui.clickText("OK");
    }

    private static Component find(Component component, String name) {
        if (name.equals(component.getName()))
            return component;
        if (component instanceof Container container)
            for (Component child : container.getComponents()) {
                var found = find(child, name);
                if (found != null)
                    return found;
            }
        return null;
    }

    /**
     * Renames the other device, enters a name which is too long, and removes the
     * device. Verifies that the list of devices shows the new name, that the long one
     * is
     * rejected, and that the other device disappears from the list once this device has
     * confirmed the removal.
     */
    @Test
    void otherDeviceIsRenamedAndRemoved() throws Exception {
        ui.waitForText("device-0-0", "(this device)");
        assertTrue(ui.query("removeDevice-0-0").isEmpty());
        ui.click("renameDevice-0-1");
        ui.waitForDialog("Name of the device");
        ui.type("OptionPane.textField", "lost laptop");
        ui.clickText("OK");
        ui.waitForText("device-0-1", "lost laptop");

        ui.click("renameDevice-0-1");
        ui.waitForDialog("Name of the device");
        ui.type("OptionPane.textField", "x".repeat(300));
        ui.clickText("OK");
        ui.waitForDialog("The device name is too long");
        ui.clickText("OK");

        ui.click("removeDevice-0-1");
        ui.waitForDialog("Remove the device");
        ui.clickText("OK");
        ui.waitForText("device-0-1", "Is being removed");
        assertTrue(device.read(() -> device.userSyncUnit(alice).needsAcknowledgment()));
        device.modify(() -> device.userSyncUnit(alice).acknowledge(1));
        waitFor(() -> ui.query("device-0-1").isEmpty());
        assertEquals(1, ui.query("device-0-0").size());
    }
}
