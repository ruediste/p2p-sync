package com.github.ruediste.p2psync.user;

import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.util.ArrayList;
import java.util.List;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.Timer;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Device.DeviceUserConfigurationProto;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * User management: lists the users of the device, lets the user set their labels
 * and export their key pairs, and create or import further users. Also shows
 * how the synchronization of each user with other devices is going.
 */
public final class UsersPage extends Page {
    public static final String NAME = "users";

    private static final int STATUS_INTERVAL_MILLIS = 500;

    private final UserActions actions;
    private final JButton syncNow = Theme.secondaryButton("Sync now");
    private final List<UnitStatusPanel> statusPanels = new ArrayList<>();
    private final Timer statusTimer = new Timer(STATUS_INTERVAL_MILLIS, event -> {
        if (isShowing())
            refreshStatus();
    });
    private final JPanel usersPanel = Theme.column();

    public UsersPage(UserActions actions) {
        super(NAME, "Users", "The users this device synchronizes. The current user is the one whose data, such "
                + "as the contacts, is shown. Export a key pair to use the same user on another device. The "
                + "exported file contains the unencrypted private key: keep it secret.");
        this.actions = actions;
        syncNow.setName("syncNow");
        syncNow.setToolTipText("Retrieves the changes of all known devices now, instead of within a minute");
        syncNow.addActionListener(event -> syncNow());
        content.add(left(UserActions.row(syncNow)));
        content.add(Box.createVerticalStrut(12));
        content.add(left(usersPanel));
        content.add(Box.createVerticalStrut(28));
        content.add(section("Add a user"));
        content.add(Box.createVerticalStrut(10));
        content.add(left(actions.addUserCard("users-")));
    }

    @Override
    public void addNotify() {
        super.addNotify();
        statusTimer.start();
    }

    /** Called when the window is disposed. */
    @Override
    public void removeNotify() {
        statusTimer.stop();
        super.removeNotify();
    }

    private void syncNow() {
        var network = actions.device.network();
        if (network == null || network.syncCtrl == null) {
            actions.status("This device is not connected to the network");
            return;
        }
        int peers = network.syncCtrl.syncNow();
        actions.status(peers == 0 ? "No other device has been found"
                : "Synchronizing with " + peers + (peers == 1 ? " device" : " devices"));
    }

    private void refreshStatus() {
        statusPanels.forEach(UnitStatusPanel::refresh);
    }

    private boolean isRemoving(UserId user) {
        return actions.device.userConfigurations().stream()
                .anyMatch(config -> config.getRemoving() && DeviceUserConfigs.userId(config).equals(user));
    }

    @Override
    public void refresh() {
        usersPanel.removeAll();
        statusPanels.clear();
        List<DeviceUserConfigurationProto> configs = actions.device.userConfigurations();
        for (int index = 0; index < configs.size(); index++) {
            if (index > 0)
                usersPanel.add(Box.createVerticalStrut(12));
            usersPanel.add(left(buildUserCard(index, configs.get(index))));
        }
        refreshStatus();
        usersPanel.revalidate();
        usersPanel.repaint();
    }

    private JPanel buildUserCard(int index, DeviceUserConfigurationProto config) {
        UserId userId = DeviceUserConfigs.userId(config);
        boolean current = userId.equals(actions.currentUser());
        Theme.RoundedPanel card = current ? Theme.card(Theme.GREEN_SOFT) : Theme.card();
        card.setName("user-" + index);

        JLabel heading = Theme.subheading(UserActions.displayName(config));
        heading.setName("userHeading-" + index);
        card.add(heading);
        if (current) {
            JLabel badge = Theme.muted("Current user");
            badge.setName("userCurrent-" + index);
            badge.setForeground(Theme.GREEN_DARK);
            card.add(badge);
        }
        card.add(Box.createVerticalStrut(4));
        JLabel id = Theme.mono("User ID " + userId.hex());
        id.setName("userId-" + index);
        card.add(id);
        card.add(Box.createVerticalStrut(6));
        card.add(UserActions.row(copyUserIdButton(index, userId)));
        card.add(Box.createVerticalStrut(8));
        var status = new UnitStatusPanel(actions, UserSyncUnit.syncUnitId(userId), "user", String.valueOf(index),
                () -> isRemoving(userId) ? "This user is being removed from this device. Waiting until another device "
                        + "has received the latest changes.<br>" : "");
        statusPanels.add(status);
        card.add(status);
        card.add(Box.createVerticalStrut(12));

        JTextField labelField = Theme.textField(24);
        labelField.setName("userLabel-" + index);
        labelField.setText(config.getUserLabel());
        labelField.setMaximumSize(labelField.getPreferredSize());
        JButton setLabel = Theme.secondaryButton("Set label");
        setLabel.setName("setUserLabel-" + index);
        Runnable doSetLabel = () -> actions.setUserLabel(userId, labelField.getText().strip());
        setLabel.addActionListener(event -> doSetLabel.run());
        labelField.addActionListener(event -> doSetLabel.run());
        JButton export = Theme.secondaryButton("Export key pair\u2026");
        export.setName("exportKeyPair-" + index);
        export.addActionListener(event -> actions.exportKeyPair(userId, config));
        JButton showQrCode = Theme.secondaryButton("QR code\u2026");
        showQrCode.setName("showQrCode-" + index);
        showQrCode.setToolTipText("Use this user in the Android app");
        showQrCode.addActionListener(event -> actions.showQrCode(userId, config));
        JButton remove = Theme.dangerButton("Remove user\u2026");
        remove.setName("removeUser-" + index);
        remove.addActionListener(event -> actions.removeUser(userId, config));
        card.add(Theme.formField("Label", UserActions.row(labelField, setLabel)));
        card.add(Box.createVerticalStrut(12));
        if (current) {
            card.add(UserActions.row(export, showQrCode, remove));
        } else {
            JButton select = Theme.primaryButton("Make current");
            select.setName("selectUser-" + index);
            select.addActionListener(event -> actions.selectUser(userId));
            card.add(UserActions.row(select, export, showQrCode, remove));
        }
        return card;
    }

    private JButton copyUserIdButton(int index, UserId userId) {
        JButton copy = Theme.secondaryButton("Copy user ID");
        copy.setName("copyUserId-" + index);
        copy.addActionListener(event -> {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(userId.hex()), null);
            actions.status("Copied the user ID to the clipboard");
        });
        return copy;
    }
}
