package com.github.ruediste.p2psync.terms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.ui.DesktopApp;
import com.github.ruediste.p2psync.ui.driver.SwingDriveClient;
import com.github.ruediste.p2psync.ui.driver.SwingDriveServer;

/** Tests accepting the terms of use on the first start. Requires a display. */
@Tag("integration")
public class TermsUiIT {
    @TempDir
    Path tempDir;

    /**
     * Starts the application for the first time. Verifies that only the terms are shown,
     * that a profile can be created after accepting them, that the texts remain available
     * in the details, and that the terms are not shown again the next time.
     */
    @Test
    void termsAreAcceptedBeforeCreatingProfile() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        try (Device device = new Device()) {
            device.start(tempDir.resolve("device.db").toString());
            try (var app = start(device); var server = SwingDriveServer.start(0, app::frame, app::saveInput)) {
                var ui = new SwingDriveClient(server.port());
                ui.waitForText("legalText", "Protection of children");
                assertEquals(0, ui.query("setup-createProfile").size());
                assertFalse(device.terms.isAccepted());
                ui.click("acceptTerms");
                assertTrue(device.terms.isAccepted());
                assertEquals(0, ui.query("acceptTerms").size());
                ui.type("setup-newProfileName", "Alice");
                ui.click("setup-createProfile");
                assertEquals(1, device.profileConfigurations().size());

                ui.click("currentProfile");
                ui.click("showPrivacyPolicy");
                ui.waitForText("legalText", "Privacy policy of P2P Sync");
                ui.clickText("OK");
                ui.click("showTerms");
                ui.waitForText("legalText", "Terms of use of P2P Sync");
                ui.clickText("OK");
            }
            try (var app = start(device); var server = SwingDriveServer.start(0, app::frame, app::saveInput)) {
                var ui = new SwingDriveClient(server.port());
                assertEquals(0, ui.query("acceptTerms").size());
                assertEquals(1, ui.query("nextSteps").size());
            }
        }
    }

    private static DesktopApp start(Device device) throws InterruptedException {
        var app = new DesktopApp(device, () -> {
        });
        app.showWindow();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (app.frame() == null || !app.frame().isShowing()) {
            assertTrue(System.nanoTime() < deadline, "The window did not appear");
            Thread.sleep(10);
        }
        return app;
    }
}
