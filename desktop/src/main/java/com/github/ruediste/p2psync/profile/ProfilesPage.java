package com.github.ruediste.p2psync.profile;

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

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto;
import com.github.ruediste.p2psync.status.ReceptionPanel;
import com.github.ruediste.p2psync.status.StatusTexts;
import com.github.ruediste.p2psync.terms.TermsPage;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Profile management: lists the profiles of the device, lets the user set their names
 * and export their access keys, and create or import further profiles. Also shows
 * how the synchronization of each profile with other devices is going.
 */
public final class ProfilesPage extends Page {
    public static final String NAME = "profiles";

    private static final int STATUS_INTERVAL_MILLIS = 500;

    private final ProfileActions actions;
    private final JButton syncNow = Theme.secondaryButton("Sync now");
    private final JLabel otherConnections = Theme.muted("");
    private final List<UnitStatusPanel> statusPanels = new ArrayList<>();
    private final List<ReceptionPanel> receptionPanels = new ArrayList<>();
    private final Timer statusTimer = new Timer(STATUS_INTERVAL_MILLIS, event -> {
        if (isShowing())
            refreshStatus();
    });
    private final JPanel profilesPanel = Theme.column();

    /** @param useExisting opens the page for using the profile of another device */
    public ProfilesPage(ProfileActions actions, Runnable useExisting) {
        super(NAME, "Details",
                "Technical details, and further profiles if you want to appear as different people. The "
                + "current profile is the one whose messages, contacts and folders are shown.");
        this.actions = actions;
        syncNow.setName("syncNow");
        syncNow.setToolTipText("Retrieves the changes of all known devices now, instead of within a minute");
        syncNow.addActionListener(event -> actions.syncNow());
        content.add(left(ProfileActions.row(syncNow)));
        otherConnections.setName("otherConnections");
        content.add(left(otherConnections));
        content.add(Box.createVerticalStrut(12));
        content.add(left(profilesPanel));
        content.add(Box.createVerticalStrut(28));
        content.add(section("Add a profile"));
        content.add(Box.createVerticalStrut(10));
        content.add(left(actions.addProfileCard("profiles-", useExisting)));
        content.add(Box.createVerticalStrut(28));
        content.add(section("About"));
        content.add(Box.createVerticalStrut(10));
        content.add(left(TermsPage.links(actions)));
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

    private void refreshStatus() {
        ProfileId profile = actions.device.haltedBy() != null ? null : actions.currentProfile();
        String text = profile == null ? "" : StatusTexts.others(actions.device.status.syncOverview(profile));
        otherConnections.setText(text.isEmpty() ? "" : Theme.html(text));
        statusPanels.forEach(UnitStatusPanel::refresh);
        receptionPanels.forEach(ReceptionPanel::refresh);
    }

    private boolean isRemoving(ProfileId profile) {
        return actions.device.profileConfigurations().stream()
                .anyMatch(config -> config.getRemoving() && DeviceProfileConfigs.profileId(config).equals(profile));
    }

    @Override
    public void refresh() {
        profilesPanel.removeAll();
        statusPanels.clear();
        receptionPanels.clear();
        List<DeviceProfileConfigurationProto> configs = actions.device.profileConfigurations();
        for (int index = 0; index < configs.size(); index++) {
            if (index > 0)
                profilesPanel.add(Box.createVerticalStrut(12));
            profilesPanel.add(left(buildProfileCard(index, configs.get(index))));
        }
        refreshStatus();
        profilesPanel.revalidate();
        profilesPanel.repaint();
    }

    private JPanel buildProfileCard(int index, DeviceProfileConfigurationProto config) {
        ProfileId profileId = DeviceProfileConfigs.profileId(config);
        boolean current = profileId.equals(actions.currentProfile());
        Theme.RoundedPanel card = current ? Theme.card(Theme.GREEN_SOFT) : Theme.card();
        card.setName("profile-" + index);

        JLabel heading = Theme.subheading(ProfileActions.displayName(config));
        heading.setName("profileHeading-" + index);
        card.add(heading);
        if (current) {
            JLabel badge = Theme.muted("Current profile");
            badge.setName("profileCurrent-" + index);
            badge.setForeground(Theme.GREEN_DARK);
            card.add(badge);
        }
        card.add(Box.createVerticalStrut(4));
        JLabel id = Theme.mono("Profile ID " + profileId.hex());
        id.setName("profileId-" + index);
        card.add(id);
        card.add(Box.createVerticalStrut(6));
        card.add(ProfileActions.row(copyProfileIdButton(index, profileId)));
        card.add(Box.createVerticalStrut(8));
        var status = new UnitStatusPanel(actions, ProfileSyncUnit.syncUnitId(profileId), "profile",
                String.valueOf(index),
                () -> isRemoving(profileId)
                ? "This profile is being removed from this computer. Waiting until another device "
                        + "has received the latest changes.<br>" : "");
        statusPanels.add(status);
        card.add(status);
        card.add(Box.createVerticalStrut(12));
        var reception = new ReceptionPanel(actions, profileId, String.valueOf(index));
        receptionPanels.add(reception);
        card.add(reception);
        card.add(Box.createVerticalStrut(12));

        JTextField nameField = Theme.textField(24);
        nameField.setName("profileName-" + index);
        nameField.setText(config.getProfileName());
        nameField.setMaximumSize(nameField.getPreferredSize());
        JButton setNameButton = Theme.secondaryButton("Set name");
        setNameButton.setName("setProfileName-" + index);
        Runnable doSetName = () -> actions.setProfileName(profileId, nameField.getText().strip());
        setNameButton.addActionListener(event -> doSetName.run());
        nameField.addActionListener(event -> doSetName.run());
        JButton export = Theme.secondaryButton("Export access key\u2026");
        export.setName("exportAccessKey-" + index);
        export.addActionListener(event -> actions.exportAccessKey(profileId, config));
        JButton showQrCode = Theme.secondaryButton("QR code\u2026");
        showQrCode.setName("showQrCode-" + index);
        showQrCode.setToolTipText("Use this profile in the Android app");
        showQrCode.addActionListener(event -> actions.showQrCode(profileId, config));
        JButton remove = Theme.dangerButton("Remove profile\u2026");
        remove.setName("removeProfile-" + index);
        remove.addActionListener(event -> actions.removeProfile(profileId, config));
        card.add(Theme.formField("Name", ProfileActions.row(nameField, setNameButton)));
        card.add(Box.createVerticalStrut(12));
        if (current) {
            card.add(ProfileActions.row(export, showQrCode, remove));
        } else {
            JButton select = Theme.primaryButton("Make current");
            select.setName("selectProfile-" + index);
            select.addActionListener(event -> actions.selectProfile(profileId));
            card.add(ProfileActions.row(select, export, showQrCode, remove));
        }
        return card;
    }

    private JButton copyProfileIdButton(int index, ProfileId profileId) {
        JButton copy = Theme.secondaryButton("Copy profile ID");
        copy.setName("copyProfileId-" + index);
        copy.addActionListener(event -> {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(profileId.hex()), null);
            actions.status("Copied the profile ID to the clipboard");
        });
        return copy;
    }
}
