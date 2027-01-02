package com.github.ruediste.p2psync.photo;

import java.awt.Dimension;
import java.awt.Frame;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.ui.Theme;

/** Shows the progress of a task, which can be cancelled. */
final class ProgressDialog extends JDialog {
    private static final long serialVersionUID = 1L;

    private static final int STEPS = 1000;

    private final JLabel progress;
    private final JProgressBar bar = new JProgressBar(0, STEPS);
    private final JLabel hint = Theme.muted(" ");
    private final AtomicBoolean cancelled = new AtomicBoolean();

    /** @param name of the component with the progress */
    ProgressDialog(Frame owner, String title, String name, String text) {
        super(owner, title, true);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        progress = Theme.muted(text);
        progress.setName(name);
        JButton cancel = Theme.secondaryButton("Cancel");
        cancel.setName("cancelProgress");
        cancel.addActionListener(event -> {
            cancelled.set(true);
            cancel.setEnabled(false);
        });
        bar.setName(name + "Bar");
        bar.setAlignmentX(LEFT_ALIGNMENT);
        bar.setVisible(false);
        hint.setName(name + "Hint");
        hint.setVisible(false);
        JPanel panel = Theme.column();
        panel.setBorder(new EmptyBorder(16, 24, 16, 24));
        panel.add(progress);
        panel.add(Box.createVerticalStrut(8));
        panel.add(bar);
        panel.add(hint);
        panel.add(Box.createVerticalStrut(12));
        panel.add(cancel);
        setContentPane(panel);
        pack();
        setMinimumSize(new Dimension(480, 160));
        setLocationRelativeTo(owner);
    }

    /** Can be called from any thread. */
    boolean isCancelled() {
        return cancelled.get();
    }

    /** Can be called from any thread. */
    void show(String text) {
        SwingUtilities.invokeLater(() -> progress.setText(text));
    }

    /**
     * Can be called from any thread.
     *
     * @param part how much has been done, from 0 to 1
     */
    void show(String text, double part) {
        SwingUtilities.invokeLater(() -> {
            progress.setText(text);
            bar.setValue((int) (STEPS * part));
            bar.setVisible(true);
        });
    }

    /** Explains why it takes long. Can be called from any thread. */
    void showHint(String text) {
        SwingUtilities.invokeLater(() -> {
            hint.setText(text);
            hint.setVisible(true);
            setSize(Math.max(getWidth(), getPreferredSize().width), Math.max(getHeight(), getPreferredSize().height));
        });
    }
}
