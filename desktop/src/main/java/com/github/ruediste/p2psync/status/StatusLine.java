package com.github.ruediste.p2psync.status;

import java.awt.BorderLayout;
import java.util.Optional;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shown above the main pages if there is something to know or to do. Must be used on
 * the EDT.
 */
public final class StatusLine extends JPanel {
    private final Runnable addDevice;
    private final Runnable showDevices;
    private final JLabel text = new JLabel();
    private final JButton action = Theme.secondaryButton("");
    private StatusHint shown;

    public StatusLine(Runnable addDevice, Runnable showDevices) {
        super(new BorderLayout(16, 0));
        this.addDevice = addDevice;
        this.showDevices = showDevices;
        setName("statusLine");
        setBackground(Theme.GREEN_SOFT);
        setBorder(BorderFactory.createCompoundBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.LINE),
                new EmptyBorder(8, 40, 8, 40)));
        text.setName("statusHint");
        text.setFont(Theme.BODY);
        text.setForeground(Theme.INK);
        // contains the name of a device
        text.putClientProperty("html.disable", true);
        add(text, BorderLayout.CENTER);
        action.setName("statusAction");
        action.addActionListener(event -> act());
        add(action, BorderLayout.EAST);
        setVisible(false);
    }

    private void act() {
        if (shown instanceof StatusHint.SingleDevice)
            addDevice.run();
        else if (shown instanceof StatusHint.MissingChanges || shown instanceof StatusHint.SyncFailing)
            showDevices.run();
    }

    public void show(Optional<StatusHint> hint) {
        shown = hint.orElse(null);
        setVisible(shown != null);
        if (shown == null)
            return;
        action.setVisible(true);
        switch (shown) {
            case StatusHint.UpdateRequired required -> {
                text.setText(StatusTexts.update(required.update()));
                action.setVisible(false);
            }
            case StatusHint.NoNetwork ignored -> {
                text.setText("No network. New messages arrive as soon as you are connected.");
                action.setVisible(false);
            }
            case StatusHint.MissingPermission ignored -> {
                text.setText("Messages only arrive while the app is open.");
                action.setVisible(false);
            }
            case StatusHint.SyncFailing failing -> {
                text.setText(StatusTexts.failing(failing));
                action.setText("Show devices");
            }
            case StatusHint.SingleDevice ignored -> {
                text.setText("Your data is only on this computer.");
                action.setText("Add a device");
            }
            case StatusHint.MissingChanges missing -> {
                text.setText(StatusTexts.warning(missing.warning()));
                action.setText("Show devices");
            }
        }
    }
}
