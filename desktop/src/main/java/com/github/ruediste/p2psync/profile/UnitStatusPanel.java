package com.github.ruediste.p2psync.profile;

import java.awt.Component;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.status.OtherDevices;
import com.github.ruediste.p2psync.status.RequiredUpdate;
import com.github.ruediste.p2psync.status.StatusTexts;
import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.sync.SyncStatus;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows how the synchronization of a sync unit with other devices is going, and
 * the devices taking part in it. Allows renaming and removing the devices. Must be
 * used on the EDT.
 */
public final class UnitStatusPanel extends JPanel {
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM);

    private final ProfileActions actions;
    private final FullGuid unitId;
    private final String type;
    private final String suffix;
    private final Supplier<String> additionalText;
    private final JLabel status = Theme.muted("");
    /** Only visible if this is possible. */
    private final JButton switchSupplier = Theme.secondaryButton("Use another device");
    /** Only visible if there is no other device. */
    private final JButton addDevice = Theme.secondaryButton("Add a device");
    private final JPanel devicesPanel = Theme.column();
    /** What the {@link #devicesPanel} shows. */
    private List<Participant> shownDevices = List.of();
    /** Of the {@link #shownDevices}. */
    private final List<JLabel> descriptions = new ArrayList<>();

    /**
     * @param type           of the data, such as "profile"
     * @param suffix         of the component names, unique on the page
     * @param additionalText HTML shown before the status, can be empty
     */
    public UnitStatusPanel(ProfileActions actions, FullGuid unitId, String type, String suffix,
            Supplier<String> additionalText) {
        this.actions = actions;
        this.unitId = unitId;
        this.type = type;
        this.suffix = suffix;
        this.additionalText = additionalText;
        setOpaque(false);
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setAlignmentX(Component.LEFT_ALIGNMENT);
        status.setName(type + "SyncStatus-" + suffix);
        add(status);
        switchSupplier.setName("switchSupplier-" + suffix);
        switchSupplier.setVisible(false);
        switchSupplier.addActionListener(event -> switchSupplier());
        add(left(ProfileActions.row(switchSupplier)));
        addDevice.setName(type + "AddDevice-" + suffix);
        addDevice.setVisible(false);
        addDevice.addActionListener(event -> actions.addDevice());
        add(left(ProfileActions.row(addDevice)));
        add(Box.createVerticalStrut(12));
        devicesPanel.setName(type + "Devices-" + suffix);
        add(left(devicesPanel));
    }

    private static <T extends JComponent> T left(T component) {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        return component;
    }

    private void switchSupplier() {
        var network = actions.device.network();
        if (network == null || network.syncCtrl == null)
            return;
        network.syncCtrl.switchSupplier(unitId);
        actions.status("Downloading the data from another device");
        refresh();
    }

    /** Has to be called regularly. */
    public void refresh() {
        if (actions.device.haltedBy() != null)
            return;
        var network = actions.device.network();
        SyncStatus syncStatus = network == null || network.syncCtrl == null ? null
                : network.syncCtrl.status(unitId);
        // of the unit if it belongs to one
        ProfileId profile = actions.device.read(
                () -> actions.device.findAnyUnit(unitId) instanceof ProfileSyncUnit unit ? unit.owner
                        : actions.currentProfile());
        if (profile == null)
            return;
        var others = actions.device.status.otherDevices(unitId, profile);
        status.setText(statusText(syncStatus, others));
        // a device can only be added to the current profile
        addDevice.setVisible(others.state() == OtherDevices.State.SINGLE_DEVICE
                && profile.equals(actions.currentProfile()));
        switchSupplier.setVisible(syncStatus != null && syncStatus.lostSupplier() != null
                && syncStatus.lostSupplier().otherAvailable());
        refreshDevices();
    }

    private boolean canChange(Participant unitDevice) {
        return actions.device.read(() -> {
            var unit = actions.device.findAnyUnit(unitId);
            return unit != null && actions.currentProfile() != null
                    && unit.canChangeParticipant(unitDevice.id(), actions.currentProfile());
        });
    }

    private void refreshDevices() {
        List<Participant> devices = actions.device.read(() -> {
            var unit = actions.device.findAnyUnit(unitId);
            return unit == null || unit.isJoining() || unit.hasLeft() || unit.isExcluded() ? List.of()
                    : unit.participants();
        });
        // keep the components while the user might be using them
        if (!devices.equals(shownDevices))
            showDevices(devices);
        var lastUpdated = actions.device.reception.lastUpdated(unitId, System.currentTimeMillis());
        for (int i = 0; i < devices.size(); i++)
            descriptions.get(i).setText(deviceText(devices.get(i), lastUpdated.get(devices.get(i).id())));
    }

    private void showDevices(List<Participant> devices) {
        shownDevices = devices;
        descriptions.clear();
        devicesPanel.removeAll();
        if (!devices.isEmpty())
            devicesPanel.add(left(Theme.subheading("Devices of this " + type)));
        for (int i = 0; i < devices.size(); i++) {
            Participant unitDevice = devices.get(i);
            String deviceSuffix = "-" + suffix + "-" + i;
            JLabel description = Theme.muted("");
            descriptions.add(description);
            description.setName("device" + deviceSuffix);
            devicesPanel.add(Box.createVerticalStrut(8));
            devicesPanel.add(left(description));
            if (unitDevice.removing() || !canChange(unitDevice))
                continue;
            JButton rename = Theme.secondaryButton("Rename\u2026");
            rename.setName("renameDevice" + deviceSuffix);
            rename.addActionListener(event -> {
                actions.renameDevice(unitId, unitDevice);
                refresh();
            });
            JButton remove = Theme.dangerButton("Remove device\u2026");
            remove.setName("removeDevice" + deviceSuffix);
            remove.addActionListener(event -> {
                actions.removeDevice(unitId, type, unitDevice);
                refresh();
            });
            devicesPanel.add(Box.createVerticalStrut(4));
            devicesPanel.add(left(unitDevice.local() ? ProfileActions.row(rename)
                    : ProfileActions.row(rename, remove)));
        }
        devicesPanel.revalidate();
        devicesPanel.repaint();
    }

    /**
     * @param lastUpdated {@code null} for the device of somebody else. Then, only the changes it
     *                    has confirmed are known
     */
    private static String deviceText(Participant unitDevice, Optional<Instant> lastUpdated) {
        var text = new StringBuilder("<html><div><b>").append(Theme.escape(unitDevice.name())).append("</b>");
        if (unitDevice.local())
            text.append(" (this computer)");
        if (unitDevice.outdated())
            text.append("<br>Uses an older version of the app");
        if (lastUpdated != null && lastUpdated.isPresent())
            text.append("<br>Last updated: ")
                    .append(DATE_TIME.format(lastUpdated.get().atZone(ZoneId.systemDefault())));
        if (unitDevice.local())
            return text.append("</div></html>").toString();
        if (lastUpdated == null && unitDevice.acknowledgedMillis() != 0)
            text.append("<br>Last up to date: ").append(DATE_TIME.format(
                    Instant.ofEpochMilli(unitDevice.acknowledgedMillis()).atZone(ZoneId.systemDefault())));
        if (unitDevice.removing())
            text.append("<br>Is being removed. Waiting until the other devices have confirmed it.");
        else if (unitDevice.behind())
            text.append("<br>Has not confirmed the latest changes yet. Until then, the space of deleted content "
                    + "cannot be reused.");
        return text.append("</div></html>").toString();
    }

    /** @param status {@code null} if not connected to the network */
    private String statusText(SyncStatus status, OtherDevices others) {
        boolean joining = actions.device.read(() -> {
            var unit = actions.device.findAnyUnit(unitId);
            return unit != null && unit.isJoining();
        });
        var lines = new StringBuilder("<html><div>").append(additionalText.get());
        var update = actions.device.status.requiredUpdate(unitId);
        if (update == RequiredUpdate.TO_JOIN)
            lines.append("Update the app on this computer to use this ").append(type).append(".<br>");
        else if (update == RequiredUpdate.TO_RECEIVE)
            lines.append(Theme.escape(StatusTexts.update(update))).append("<br>");
        else if (joining)
            lines.append("The data of this ").append(type).append(" is not available on this computer yet. It is "
                    + "downloaded from another device with the ").append(type).append(".<br>");
        lines.append(Theme.escape(StatusTexts.otherDevices(others, type)));
        if (status == null)
            return lines.append("</div></html>").toString();
        if (status.transfer() != null)
            lines.append("<br>Receiving changes: ").append(status.transfer().operations())
                    .append(status.transfer().operations() == 1 ? " change, " : " changes, ")
                    .append(Theme.size(status.transfer().bytes()));
        if (status.lastCompleted() != null)
            lines.append("<br>Last synchronized: ")
                    .append(DATE_TIME.format(status.lastCompleted().atZone(ZoneId.systemDefault())));
        if (status.lostSupplier() != null) {
            lines.append("<br>Waiting for the device \"").append(Theme.escape(status.lostSupplier().deviceName()))
                    .append("\", which has supplied the data so far but cannot be used at the moment.");
            if (status.lostSupplier().otherAvailable())
                lines.append(" Do you want to download the data from another device instead? "
                        + "What has been received so far is then discarded.");
        }
        if (status.problem() != null)
            lines.append("<br>").append(Theme.escape(status.problem()));
        return lines.append("</div></html>").toString();
    }
}
