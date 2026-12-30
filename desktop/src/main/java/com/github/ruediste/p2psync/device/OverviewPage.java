package com.github.ruediste.p2psync.device;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JLabel;

import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/** Start page with a summary of the device. */
public final class OverviewPage extends Page {
    public static final String NAME = "overview";

    private final ProfileActions actions;
    private final Device device;
    private final Theme.RoundedPanel profilesCard = Theme.card();
    private final JLabel profilesSummary = Theme.muted("");
    private final JLabel profilesList = Theme.subheading("");

    public OverviewPage(ProfileActions actions, Runnable showProfiles) {
        super(NAME, "Overview", "A summary of this p2p-sync device.");
        this.actions = actions;
        this.device = actions.device;

        profilesCard.setName("overview-profiles");
        profilesCard.add(Theme.subheading("Profiles"));
        profilesCard.add(Box.createVerticalStrut(4));
        profilesSummary.setName("overview-profilesSummary");
        profilesCard.add(profilesSummary);
        profilesCard.add(Box.createVerticalStrut(6));
        profilesList.setName("overview-profilesList");
        profilesCard.add(profilesList);
        profilesCard.add(Box.createVerticalStrut(12));
        JButton manage = Theme.secondaryButton("Manage profiles");
        manage.setName("overview-manageProfiles");
        manage.addActionListener(event -> showProfiles.run());
        profilesCard.add(ProfileActions.row(manage));
        content.add(left(profilesCard));
    }

    @Override
    public void refresh() {
        var configs = device.profileConfigurations();
        profilesSummary.setText(configs.size() == 1 ? "This device synchronizes 1 profile."
                : "This device synchronizes " + configs.size() + " profiles.");
        StringBuilder names = new StringBuilder("<html>");
        for (DeviceProfileConfigurationProto config : configs) {
            if (names.length() > "<html>".length())
                names.append("<br>");
            names.append(Theme.escape(ProfileActions.displayName(config)));
            if (DeviceProfileConfigs.profileId(config).equals(actions.currentProfile()))
                names.append(" <span style='font-weight:normal'>(current)</span>");
        }
        profilesList.setText(names.append("</html>").toString());
    }
}
