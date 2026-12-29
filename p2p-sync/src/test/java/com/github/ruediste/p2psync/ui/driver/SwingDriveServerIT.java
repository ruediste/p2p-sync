package com.github.ruediste.p2psync.ui.driver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.FlowLayout;
import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests SwingDrive using a small window. Requires a display. */
@Tag("integration")
public class SwingDriveServerIT {
    @TempDir
    Path tempDir;

    private JFrame frame;
    private final JLabel result = new JLabel("none");
    private SwingDriveServer server;
    private SwingDriveClient ui;

    @BeforeEach
    void setUp() throws Exception {
        SwingDriveClient.assumeDisplayAvailable();
        SwingUtilities.invokeAndWait(() -> {
            frame = new JFrame("Test");
            frame.setLayout(new FlowLayout());
            result.setName("result");
            frame.add(result);
            addButton("rename", () -> {
                String name = JOptionPane.showInputDialog(frame, "New name");
                if (name != null && JOptionPane.showConfirmDialog(frame, "<html>Use <b>" + name + "</b>?</html>",
                        "Confirm", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION)
                    result.setText(name);
            });
            addButton("open", () -> {
                var chooser = new JFileChooser();
                chooser.setMultiSelectionEnabled(true);
                if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION)
                    result.setText(Arrays.stream(chooser.getSelectedFiles()).map(File::getName).toList().toString());
            });
            addButton("later", () -> {
                var timer = new Timer(200, event -> result.setText("done"));
                timer.setRepeats(false);
                timer.start();
            });
            addButton("fail", () -> {
                throw new IllegalStateException("failed on purpose");
            });
            var hidden = new JButton("Hidden");
            hidden.setName("hidden");
            hidden.setVisible(false);
            frame.add(hidden);
            var combo = new JComboBox<>(new String[] { "a", "b" });
            combo.setName("combo");
            combo.setEditable(true);
            frame.add(combo);
            frame.pack();
            frame.setVisible(true);
        });
        server = SwingDriveServer.start(0, () -> frame);
        ui = new SwingDriveClient(server.port());
    }

    private void addButton(String name, Runnable action) {
        var button = new JButton(name);
        button.setName(name);
        button.addActionListener(event -> action.run());
        frame.add(button);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (server != null)
            server.close();
        if (frame != null)
            SwingUtilities.invokeAndWait(frame::dispose);
    }

    /**
     * Clicks a button whose handler opens two dialogs in a row and blocks until
     * they are closed. Verifies that each action returns the dialog it opened, that
     * the blocked window cannot be used in the meantime, and that the answers
     * arrive.
     */
    @Test
    void dialogsAreAnswered() {
        var input = ui.click("rename").dialog();
        assertEquals("input", input.get("type"));
        assertEquals("New name", input.get("message"));
        assertEquals(List.of(input), ui.dialogs());

        var blocked = ui.send("POST", "/ui/click", Map.of("name", "rename"));
        assertEquals(404, blocked.status());
        assertTrue(String.valueOf(blocked.body().get("error")).contains("in the open dialog"),
                () -> blocked.body().toString());

        // the only text field which is not blocked
        assertEquals(200, ui.send("POST", "/ui/type", Map.of("role", "textbox", "value", "Ada")).status());
        var confirm = ui.clickText("OK").dialog();
        assertEquals("Confirm", confirm.get("title"));
        assertEquals("Use Ada ?", confirm.get("message"));
        assertEquals(List.of("OK", "Cancel"), confirm.get("buttons"));
        assertNull(ui.clickText("OK").dialog());
        assertEquals(List.of("Ada"), ui.texts("result"));
        assertEquals(List.of(), ui.dialogs());
    }

    /**
     * Chooses two files. Verifies that the application receives them, and the error
     * without a dialog.
     */
    @Test
    void filesAreChosen() {
        assertEquals(409, ui.send("POST", "/ui/choose-file", Map.of("path", "a")).status());
        assertEquals("openFile", ui.click("open").dialog().get("type"));
        ui.chooseFile(tempDir.resolve("a"), tempDir.resolve("b"));
        assertEquals(List.of("[a, b]"), ui.texts("result"));
    }

    /**
     * Waits for a text which appears with a delay, and for one which never appears.
     * Verifies that the former succeeds and the latter reports the actual text.
     */
    @Test
    void waitsForCondition() {
        ui.click("later");
        ui.waitForText("result", "done");
        var response = ui.send("POST", "/ui/wait",
                Map.of("name", "result", "containsText", "other", "timeoutMillis", 50));
        assertEquals(408, response.status());
        assertTrue(String.valueOf(response.body().get("error")).contains("'done'"), () -> response.body().toString());
    }

    /**
     * Types into an editable combo box, triggers an exception, and queries a hidden
     * component. Verifies the entered text, that the exception is reported, and
     * that the filter excludes the component.
     */
    @Test
    void otherActions() {
        ui.type("combo", "not in the list");
        assertEquals(List.of("not in the list"), ui.texts("combo"));
        var failed = ui.send("POST", "/ui/click", Map.of("name", "fail"));
        assertEquals(500, failed.status());
        assertEquals(1, ((Number) ui.send("GET", "/ui/query?name=hidden", null).body().get("count")).intValue());
        assertEquals(List.of(), ui.query("hidden"));
    }
}
