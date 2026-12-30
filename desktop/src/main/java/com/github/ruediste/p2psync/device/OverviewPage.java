package com.github.ruediste.p2psync.device;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JLabel;

import com.github.ruediste.p2psync.proto.Device.DeviceUserConfigurationProto;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;
import com.github.ruediste.p2psync.user.DeviceUserConfigs;
import com.github.ruediste.p2psync.user.UserActions;

/** Start page with a summary of the device. */
public final class OverviewPage extends Page {
    public static final String NAME = "overview";

    private final UserActions actions;
    private final Device device;
    private final Theme.RoundedPanel usersCard = Theme.card();
    private final JLabel usersSummary = Theme.muted("");
    private final JLabel usersList = Theme.subheading("");

    public OverviewPage(UserActions actions, Runnable showUsers) {
        super(NAME, "Overview", "A summary of this p2p-sync device.");
        this.actions = actions;
        this.device = actions.device;

        usersCard.setName("overview-users");
        usersCard.add(Theme.subheading("Users"));
        usersCard.add(Box.createVerticalStrut(4));
        usersSummary.setName("overview-usersSummary");
        usersCard.add(usersSummary);
        usersCard.add(Box.createVerticalStrut(6));
        usersList.setName("overview-usersList");
        usersCard.add(usersList);
        usersCard.add(Box.createVerticalStrut(12));
        JButton manage = Theme.secondaryButton("Manage users");
        manage.setName("overview-manageUsers");
        manage.addActionListener(event -> showUsers.run());
        usersCard.add(UserActions.row(manage));
        content.add(left(usersCard));
    }

    @Override
    public void refresh() {
        var configs = device.userConfigurations();
        usersSummary.setText(configs.size() == 1 ? "This device synchronizes 1 user."
                : "This device synchronizes " + configs.size() + " users.");
        StringBuilder names = new StringBuilder("<html>");
        for (DeviceUserConfigurationProto config : configs) {
            if (names.length() > "<html>".length())
                names.append("<br>");
            names.append(Theme.escape(UserActions.displayName(config)));
            if (DeviceUserConfigs.userId(config).equals(actions.currentUser()))
                names.append(" <span style='font-weight:normal'>(current)</span>");
        }
        usersList.setText(names.append("</html>").toString());
    }
}
