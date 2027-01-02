package com.github.ruediste.p2psync.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.sync.SyncProblem;

/** Tests {@link StatusLine} without a window. */
class StatusLineTest {
    private static Component find(StatusLine line, String name) {
        return Arrays.stream(line.getComponents()).filter(component -> name.equals(component.getName())).findFirst()
                .orElseThrow();
    }

    /**
     * Shows that synchronizing with a device keeps failing. Verifies that the device is named, that
     * the action leads to the devices, and that the line disappears without a hint.
     */
    @Test
    void failingDeviceIsNamed() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var shown = new AtomicInteger();
            var line = new StatusLine(() -> {
                throw new AssertionError("Nothing should be added");
            }, shown::incrementAndGet);
            line.show(Optional.of(new StatusHint.SyncFailing("Computer at home",
                    new SyncProblem(SyncProblem.Kind.UNREACHABLE, false, Instant.now(), null, ""))));
            assertTrue(line.isVisible());
            assertEquals("Synchronizing with \"Computer at home\" does not work.",
                    ((JLabel) find(line, "statusHint")).getText());
            ((JButton) find(line, "statusAction")).doClick();
            assertEquals(1, shown.get());
            line.show(Optional.empty());
            assertFalse(line.isVisible());
        });
    }
}
