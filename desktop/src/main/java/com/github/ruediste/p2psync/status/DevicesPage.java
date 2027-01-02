package com.github.ruediste.p2psync.status;

import java.util.List;
import java.util.stream.Collectors;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.Timer;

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

    private static final int INTERVAL_MILLIS = 1000;

    private final ProfileActions actions;
    private final JLabel summary = Theme.subheading("");
    private final JLabel syncStatus = Theme.muted("");
    private final JLabel warnings = Theme.subheading("");
    private final JPanel devicesPanel = Theme.column();
    private final Timer timer = new Timer(INTERVAL_MILLIS, event -> {
        if (isShowing())
            refresh();
    });
    /** What is shown, to only build the cards again if something has changed. */
    private List<String> shown;

    public DevicesPage(ProfileActions actions, Runnable addDevice, Runnable showDetails) {
        super(NAME, "My devices", "");
        this.actions = actions;
        summary.setName("devicesSummary");
        content.add(left(summary));
        content.add(Box.createVerticalStrut(8));
        syncStatus.setName("syncOverview");
        content.add(left(syncStatus));
        warnings.setName("devicesWarnings");
        content.add(left(warnings));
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
        JButton syncNow = Theme.secondaryButton("Sync now");
        syncNow.setName("devicesSyncNow");
        syncNow.addActionListener(event -> {
            actions.syncNow();
            refresh();
        });
        content.add(left(ProfileActions.row(add, syncNow, details)));
    }

    @Override
    public void addNotify() {
        super.addNotify();
        timer.start();
    }

    /** Called when the window is disposed. */
    @Override
    public void removeNotify() {
        timer.stop();
        super.removeNotify();
    }

    @Override
    public void refresh() {
        if (actions.device.haltedBy() != null)
            return;
        ProfileId profile = actions.currentProfile();
        SyncOverview overview = profile == null ? null : actions.device.status.syncOverview(profile);
        List<Participant> devices = overview == null ? List.of()
                : overview.devices().stream().map(SyncOverview.DeviceSync::device).toList();
        // downloading the data does not work before the update
        RequiredUpdate update = profile == null ? RequiredUpdate.NONE : actions.device.status.requiredUpdate(profile);
        summary.setText(Theme.html(update == RequiredUpdate.TO_JOIN ? StatusTexts.update(update)
                : StatusTexts.summary(devices)));
        syncStatus.setText(overview == null ? "" : Theme.html(StatusTexts.overview(overview)));
        warnings.setText(overview == null || overview.warnings().isEmpty() ? ""
                : Theme.html(overview.warnings().stream().map(StatusTexts::warning).collect(Collectors.joining("\n"))));
        List<String> cards = overview == null ? List.of() : overview.devices().stream().map(DevicesPage::card).toList();
        if (cards.equals(shown))
            return;
        shown = cards;
        devicesPanel.removeAll();
        for (int i = 0; i < cards.size(); i++) {
            Theme.RoundedPanel card = Theme.card();
            JLabel label = Theme.muted(cards.get(i));
            label.setName("myDevice-" + i);
            card.add(label);
            if (i > 0)
                devicesPanel.add(Box.createVerticalStrut(8));
            devicesPanel.add(left(card));
        }
        devicesPanel.revalidate();
        devicesPanel.repaint();
    }

    private static String card(SyncOverview.DeviceSync sync) {
        var text = new StringBuilder("<html><div><b>").append(Theme.escape(sync.device().name())).append("</b><br>")
                .append(Theme.escape(StatusTexts.state(sync)));
        if (!sync.device().local())
            text.append("<br>").append(sync.connected() ? "Connected" : "Not connected");
        String photos = StatusTexts.photos(sync.photos());
        if (!photos.isEmpty())
            text.append("<br>").append(Theme.escape(photos));
        if (sync.problem() != null)
            text.append("<br>").append(Theme.escape(StatusTexts.problem(sync.problem())));
        return text.append("</div></html>").toString();
    }
}
