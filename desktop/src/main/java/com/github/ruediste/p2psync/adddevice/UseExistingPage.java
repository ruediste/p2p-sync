package com.github.ruediste.p2psync.adddevice;

import java.util.function.Consumer;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Uses a profile of another device on this one: the user enters the PIN shown there. The
 * other device can find this one while the page is shown.
 */
public final class UseExistingPage extends Page {
    public static final String NAME = "useExisting";

    private final NewDeviceAppCtrl ctrl;
    private final Consumer<ProfileId> added;
    private final JLabel status = Theme.muted("");
    private final JPanel pinForm = Theme.column();
    private final JTextField pin = Theme.textField(10);
    private final JButton enter = Theme.primaryButton("Continue");
    private final JButton again = Theme.primaryButton("Try again");
    private NewDeviceAppCtrl.State shown;

    /**
     * @param added called once the profile can be used
     * @param back  leaves the page without adding a profile
     */
    public UseExistingPage(ProfileActions actions, Consumer<ProfileId> added, Runnable back) {
        super(NAME, "Use my existing profile", "This computer then shows the same messages, contacts and folders as "
                + "your other device. Both have to be in the same network.");
        this.added = added;
        ctrl = actions.device.newDevice;
        Theme.RoundedPanel card = Theme.card();
        status.setName("newDeviceStatus");
        card.add(left(status));

        pin.setName("pin");
        pin.setMaximumSize(pin.getPreferredSize());
        pin.addActionListener(event -> enterPin());
        enter.setName("enterPin");
        enter.addActionListener(event -> enterPin());
        pinForm.add(Box.createVerticalStrut(10));
        pinForm.add(left(Theme.formField("PIN", ProfileActions.row(pin, enter))));
        card.add(left(pinForm));
        again.setName("newDevice-again");
        again.addActionListener(event -> ctrl.start());
        card.add(Box.createVerticalStrut(10));
        JButton cancel = Theme.secondaryButton("Back");
        cancel.setName("useExisting-back");
        cancel.addActionListener(event -> back.run());
        card.add(left(ProfileActions.row(cancel, again)));
        content.add(left(card));

        content.add(Box.createVerticalStrut(24));
        content.add(section("Other way"));
        content.add(Box.createVerticalStrut(6));
        content.add(left(Theme.muted("<html><div>You can export the access key on your other device."
                + "</div></html>")));
        content.add(Box.createVerticalStrut(10));
        JButton importKey = Theme.secondaryButton("Use the file with the access key\u2026");
        importKey.setName("importAccessKey");
        importKey.addActionListener(event -> actions.importAccessKey().ifPresent(added));
        content.add(left(ProfileActions.row(importKey)));
        ctrl.changed.addListener(ignored -> SwingUtilities.invokeLater(this::showState));
    }

    @Override
    public void shown() {
        ctrl.start();
    }

    @Override
    public void hidden() {
        ctrl.stop();
        pin.setText("");
    }

    @Override
    public void refresh() {
    }

    private void enterPin() {
        if (ctrl.enterPin(pin.getText()))
            pin.setText("");
        else if (ctrl.state() instanceof NewDeviceAppCtrl.EnterPin)
            text("The PIN has 6 digits.");
    }

    private void showState() {
        var state = ctrl.state();
        if (state.equals(shown))
            return;
        shown = state;
        pinForm.setVisible(state instanceof NewDeviceAppCtrl.EnterPin);
        again.setVisible(state instanceof NewDeviceAppCtrl.Failed);
        switch (state) {
            case NewDeviceAppCtrl.Idle ignored -> text("");
            case NewDeviceAppCtrl.Waiting waiting -> text(
                    (waiting.problem() == null ? "" : waiting.problem().text + " ")
                            + "On your other device, open \"My devices\", select \"Add a device\", and then the name of "
                            + "this computer.");
            case NewDeviceAppCtrl.EnterPin entry -> {
                text(entry.wrongEntries() == 0 ? "Enter the PIN shown on your other device."
                        : "The PIN is wrong. " + AddDevicePage.remaining(entry.wrongEntries()));
                pin.requestFocusInWindow();
            }
            case NewDeviceAppCtrl.Checking ignored -> text("The PIN is being checked\u2026");
            case NewDeviceAppCtrl.Added profile -> added.accept(profile.profile());
            case NewDeviceAppCtrl.Failed failed -> text(failed.problem().text);
        }
        revalidate();
        repaint();
    }

    private void text(String text) {
        status.setText("<html><div>" + Theme.escape(text) + "</div></html>");
    }
}
