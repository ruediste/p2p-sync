package com.github.ruediste.p2psync.status;

import java.util.List;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * "My devices": tells whether the data of the current profile is on several devices, and
 * leads to adding a device. The technical part is on the page with the details.
 */
public final class DevicesPage extends Page {
    public static final String NAME = "devices";

    private final ProfileActions actions;
    private final JLabel summary = Theme.subheading("");
    private final JPanel devicesPanel = Theme.column();

    public DevicesPage(ProfileActions actions, Runnable addDevice, Runnable showDetails) {
        super(NAME, "My devices", "");
        this.actions = actions;
        summary.setName("devicesSummary");
        content.add(left(summary));
        content.add(Box.createVerticalStrut(12));
        devicesPanel.setName("myDevices");
        content.add(left(devicesPanel));
        content.add(Box.createVerticalStrut(16));
        JButton add = Theme.primaryButton("Add a device");
        add.setName("addDevice");
        add.addActionListener(event -> addDevice.run());
        JButton details = Theme.secondaryButton("Details and other profiles");
        details.setName("devicesDetails");
        details.addActionListener(event -> showDetails.run());
        content.add(left(ProfileActions.row(add, details)));
    }

    @Override
    public void refresh() {
        if (actions.device.haltedBy() != null)
            return;
        ProfileId profile = actions.currentProfile();
        List<Participant> devices = profile == null ? List.of() : actions.device.status.devices(profile);
        // downloading the data does not work before the update
        RequiredUpdate update = profile == null ? RequiredUpdate.NONE : actions.device.status.requiredUpdate(profile);
        summary.setText("<html><div>" + Theme.escape(update == RequiredUpdate.TO_JOIN ? StatusTexts.update(update)
                : StatusTexts.summary(devices)) + "</div></html>");
        devicesPanel.removeAll();
        for (int i = 0; i < devices.size(); i++) {
            Participant device = devices.get(i);
            Theme.RoundedPanel card = Theme.card();
            JLabel label = Theme.muted("<html><div><b>" + Theme.escape(device.name()) + "</b><br>"
                    + Theme.escape(StatusTexts.state(device)) + "</div></html>");
            label.setName("myDevice-" + i);
            card.add(label);
            if (i > 0)
                devicesPanel.add(Box.createVerticalStrut(8));
            devicesPanel.add(left(card));
        }
        devicesPanel.revalidate();
        devicesPanel.repaint();
    }
}
