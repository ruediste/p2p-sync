package com.github.ruediste.p2psync.adddevice;

import java.awt.Font;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Adds another device to the current profile: finds the devices waiting for it, and
 * shows the PIN to be entered there. Active while the page is shown.
 */
public final class AddDevicePage extends Page {
    public static final String NAME = "addDevice";

    private final ProfileActions actions;
    private final AddDeviceAppCtrl ctrl;
    private final Runnable done;
    private final Theme.RoundedPanel card = Theme.card();
    private AddDeviceAppCtrl.State shown;

    /** @param done leaves the page */
    public AddDevicePage(ProfileActions actions, Runnable done) {
        super(NAME, "Add a device", "Use your profile on another device in the same network. Your messages, contacts "
                + "and folders are then available on both.");
        this.actions = actions;
        this.done = done;
        ctrl = actions.device.addDevice;
        card.setName("addDeviceState");
        content.add(left(card));
        content.add(Box.createVerticalStrut(24));
        content.add(section("Other ways"));
        content.add(Box.createVerticalStrut(6));
        content.add(left(Theme.muted("<html><div>Scan a QR code with the phone, or transfer the access key as a file. "
                + "Whoever has the code or the file has full access to your profile.</div></html>")));
        content.add(Box.createVerticalStrut(10));
        JButton qrCode = Theme.secondaryButton("QR code\u2026");
        qrCode.setName("addDevice-showQrCode");
        qrCode.addActionListener(event -> actions.showQrCode(actions.currentProfile(),
                actions.currentProfileConfiguration()));
        JButton export = Theme.secondaryButton("Export access key\u2026");
        export.setName("addDevice-exportAccessKey");
        export.addActionListener(event -> actions.exportAccessKey(actions.currentProfile(),
                actions.currentProfileConfiguration()));
        content.add(left(ProfileActions.row(qrCode, export)));
        ctrl.changed.addListener(ignored -> SwingUtilities.invokeLater(this::showState));
    }

    @Override
    public void shown() {
        ctrl.startSearching();
    }

    @Override
    public void hidden() {
        ctrl.stop();
    }

    @Override
    public void refresh() {
    }

    private void showState() {
        var state = ctrl.state();
        if (state.equals(shown))
            return; // keep the buttons while the user might be using them
        shown = state;
        card.removeAll();
        switch (state) {
            case AddDeviceAppCtrl.Idle ignored -> {
            }
            case AddDeviceAppCtrl.Searching searching -> showDevices(searching);
            case AddDeviceAppCtrl.Connecting connecting -> text("Connecting to \"" + connecting.device().name()
                    + "\"\u2026");
            case AddDeviceAppCtrl.ShowPin pin -> showPin(pin);
            case AddDeviceAppCtrl.Added added -> {
                text("\u2713 \"" + added.device().name() + "\" now uses your profile. It is receiving your data. Keep "
                        + "both devices on until this has been completed, see \"My devices\".");
                button("Done", "addDevice-done", done);
            }
            case AddDeviceAppCtrl.Failed failed -> {
                text("\"" + failed.device().name() + "\" was not added. " + failed.problem().text);
                button("Try again", "addDevice-again", ctrl::startSearching);
            }
        }
        card.revalidate();
        card.repaint();
    }

    private void text(String text) {
        JLabel label = Theme.muted("<html><div>" + Theme.escape(text) + "</div></html>");
        label.setName("addDeviceStatus");
        card.add(left(label));
    }

    private void button(String text, String name, Runnable action) {
        JButton button = Theme.primaryButton(text);
        button.setName(name);
        button.addActionListener(event -> action.run());
        card.add(Box.createVerticalStrut(10));
        card.add(left(ProfileActions.row(button)));
    }

    private void showDevices(AddDeviceAppCtrl.Searching searching) {
        text("Start p2p-sync on the other device, and select \"Use my existing profile\" there. "
                + (searching.devices().isEmpty() ? "It then appears here." : "Then select it here:"));
        int index = 0;
        for (WaitingDevice device : searching.devices()) {
            // the name is chosen by the other device
            JButton button = Theme.secondaryButton("");
            button.putClientProperty("html.disable", true);
            button.setText(device.name());
            button.setName("waitingDevice-" + index++);
            button.addActionListener(event -> {
                ProfileId profile = actions.currentProfile();
                if (profile != null)
                    ctrl.add(profile, device);
            });
            card.add(Box.createVerticalStrut(8));
            card.add(left(ProfileActions.row(button)));
        }
    }

    private void showPin(AddDeviceAppCtrl.ShowPin state) {
        text("Enter this PIN on \"" + state.device().name() + "\":");
        JLabel pin = new JLabel(state.pin().substring(0, 3) + " " + state.pin().substring(3));
        pin.setName("shownPin");
        pin.setFont(Theme.BODY.deriveFont(Font.BOLD, 34f));
        pin.setForeground(Theme.INK);
        card.add(Box.createVerticalStrut(8));
        card.add(left(pin));
        card.add(Box.createVerticalStrut(8));
        JPanel notes = Theme.column();
        if (state.wrongEntries() > 0) {
            JLabel wrong = Theme.muted("A wrong PIN was entered. " + remaining(state.wrongEntries()));
            wrong.setName("wrongPinEntered");
            notes.add(left(wrong));
        }
        notes.add(left(Theme.muted("<html><div>Only do this with your own devices. The PIN is valid for a few "
                + "minutes.</div></html>")));
        card.add(left(notes));
        button("Cancel", "addDevice-cancel", ctrl::startSearching);
    }

    static String remaining(int wrongEntries) {
        int remaining = AddDeviceAppCtrl.MAX_ENTRIES - wrongEntries;
        return remaining == 1 ? "1 entry remaining." : remaining + " entries remaining.";
    }
}
