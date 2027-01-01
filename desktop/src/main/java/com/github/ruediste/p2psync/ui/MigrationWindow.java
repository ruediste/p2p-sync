package com.github.ruediste.p2psync.ui;

import java.awt.GraphicsEnvironment;

import javax.swing.JProgressBar;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.device.MigrationProgress;

/**
 * Shown while the data is converted after an update, before the application can be used. Only
 * appears if there is something to convert. Can be used on any thread.
 */
final class MigrationWindow {
    // used on the EDT only
    private JWindow window;
    private JProgressBar bar;
    private boolean closed;

    void show(MigrationProgress progress) {
        if (!GraphicsEnvironment.isHeadless())
            SwingUtilities.invokeLater(() -> update(progress));
    }

    private void update(MigrationProgress progress) {
        if (closed)
            return;
        if (window == null) {
            bar = new JProgressBar();
            bar.setBorder(new EmptyBorder(24, 24, 24, 24));
            bar.setStringPainted(true);
            bar.setString("Updating your data. This can take a while.");
            window = new JWindow();
            window.add(bar);
            window.setSize(420, 90);
            window.setLocationRelativeTo(null);
            window.setVisible(true);
        }
        bar.setMaximum(progress.total());
        bar.setValue(progress.completed());
    }

    void close() {
        if (GraphicsEnvironment.isHeadless())
            return;
        SwingUtilities.invokeLater(() -> {
            closed = true;
            if (window != null)
                window.dispose();
        });
    }
}
