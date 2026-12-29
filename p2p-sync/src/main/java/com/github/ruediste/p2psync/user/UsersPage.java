package com.github.ruediste.p2psync.user;

import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.Timer;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationProto;
import com.github.ruediste.p2psync.sync.SyncStatus;
import com.github.ruediste.p2psync.sync.UnitNode;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * User management: lists the users of the node, lets the user set their labels
 * and export their key pairs, and create or import further users. Also shows
 * how the synchronization of each user with other nodes is going.
 */
public final class UsersPage extends Page {
    public static final String NAME = "users";

    private static final int STATUS_INTERVAL_MILLIS = 500;
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM);

    private final UserActions actions;
    private final JButton syncNow = Theme.secondaryButton("Sync now");
    /** Shows the synchronization status of each user. */
    private final Map<UserId, JLabel> statusLabels = new HashMap<>();
    /**
     * Allow joining the unit of a user using another node. Only visible if this is
     * possible.
     */
    private final Map<UserId, JButton> switchButtons = new HashMap<>();
    /** Contain the nodes hosting each user. */
    private final Map<UserId, JPanel> nodePanels = new HashMap<>();
    /** What the {@link #nodePanels} show. */
    private final Map<UserId, List<UnitNode>> shownNodes = new HashMap<>();
    private final Timer statusTimer = new Timer(STATUS_INTERVAL_MILLIS, event -> {
        if (isShowing())
            refreshStatus();
    });
    private final JPanel usersPanel = Theme.column();

    public UsersPage(UserActions actions) {
        super(NAME, "Users", "The users this node synchronizes. The current user is the one whose data, such "
                + "as the contacts, is shown. Export a key pair to use the same user on another node. The "
                + "exported file contains the unencrypted private key: keep it secret.");
        this.actions = actions;
        syncNow.setName("syncNow");
        syncNow.setToolTipText("Retrieves the changes of all known nodes now, instead of within a minute");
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
        var network = actions.node.network();
        if (network == null || network.syncCtrl == null) {
            actions.status("This node is not connected to the network");
            return;
        }
        int peers = network.syncCtrl.syncNow();
        actions.status(peers == 0 ? "No other node has been found"
                : "Synchronizing with " + peers + (peers == 1 ? " node" : " nodes"));
    }

    private void switchSupplier(UserId user) {
        var network = actions.node.network();
        if (network == null || network.syncCtrl == null)
            return;
        network.syncCtrl.switchSupplier(user);
        actions.status("Downloading the data from another node");
        refreshStatus();
    }

    private void refreshStatus() {
        if (actions.node.blockedBy() == null)
            statusLabels.forEach((user, label) -> {
                var network = actions.node.network();
                SyncStatus status = network == null || network.syncCtrl == null ? null
                        : network.syncCtrl.status(user);
                label.setText(statusText(user, status));
                switchButtons.get(user).setVisible(status != null && status.lostSupplier() != null
                        && status.lostSupplier().otherAvailable());
                refreshNodes(user);
            });
    }

    private void refreshNodes(UserId user) {
        List<UnitNode> nodes = actions.node.read(() -> {
            var unit = actions.node.findUserSyncUnit(user);
            return unit == null ? List.of() : unit.nodes();
        });
        // keep the components while the user might be using them
        if (nodes.equals(shownNodes.put(user, nodes)))
            return;
        JPanel panel = nodePanels.get(user);
        panel.removeAll();
        if (!nodes.isEmpty())
            panel.add(left(Theme.subheading("Nodes of this user")));
        for (int i = 0; i < nodes.size(); i++) {
            UnitNode unitNode = nodes.get(i);
            String suffix = "-" + panel.getName().substring("userNodes-".length()) + "-" + i;
            JLabel description = Theme.muted(nodeText(unitNode));
            description.setName("node" + suffix);
            panel.add(Box.createVerticalStrut(8));
            panel.add(left(description));
            if (unitNode.removing())
                continue;
            JButton rename = Theme.secondaryButton("Rename\u2026");
            rename.setName("renameNode" + suffix);
            rename.addActionListener(event -> {
                actions.renameNode(user, unitNode);
                refreshStatus();
            });
            JButton remove = Theme.dangerButton("Remove node\u2026");
            remove.setName("removeNode" + suffix);
            remove.addActionListener(event -> {
                actions.removeNode(user, unitNode);
                refreshStatus();
            });
            panel.add(Box.createVerticalStrut(4));
            panel.add(left(unitNode.local() ? UserActions.row(rename) : UserActions.row(rename, remove)));
        }
        panel.revalidate();
        panel.repaint();
    }

    private static String nodeText(UnitNode unitNode) {
        var text = new StringBuilder("<html><div><b>").append(Theme.escape(unitNode.name())).append("</b>");
        if (unitNode.local())
            return text.append(" (this node)</div></html>").toString();
        if (unitNode.acknowledgedMillis() != 0)
            text.append("<br>Last confirmed changes: ").append(DATE_TIME.format(
                    Instant.ofEpochMilli(unitNode.acknowledgedMillis()).atZone(ZoneId.systemDefault())));
        if (unitNode.removing())
            text.append("<br>Is being removed. Waiting until the other nodes have confirmed it.");
        else if (unitNode.behind())
            text.append("<br>Has not confirmed the latest changes yet. Until then, the space of deleted content "
                    + "cannot be reused.");
        return text.append("</div></html>").toString();
    }

    /** @param status {@code null} if not connected to the network */
    private String statusText(UserId user, SyncStatus status) {
        boolean joining = actions.node.read(() -> {
            var unit = actions.node.findAnyUserSyncUnit(user);
            return unit != null && unit.isJoining();
        });
        var lines = new StringBuilder("<html><div>");
        if (actions.node.read(() -> {
            var unit = actions.node.findAnyUserSyncUnit(user);
            return unit != null && unit.hasLeft();
        }))
            lines.append("This user is being removed from this node. Waiting until another node has received "
                    + "the latest changes.<br>");
        if (joining)
            lines.append("The data of this user is not available on this node yet. It is downloaded from "
                    + "another node hosting the user.<br>");
        if (status == null)
            return lines.append("Not connected to the network.</div></html>").toString();
        lines.append(switch (status.nodes()) {
            case 0 -> "No other node hosting this user has been found.";
            case 1 -> "1 other node hosting this user has been found.";
            default -> status.nodes() + " other nodes hosting this user have been found.";
        });
        if (status.transfer() != null)
            lines.append("<br>Receiving changes: ").append(status.transfer().operations())
                    .append(status.transfer().operations() == 1 ? " change, " : " changes, ")
                    .append(Theme.size(status.transfer().bytes()));
        if (status.lastCompleted() != null)
            lines.append("<br>Last synchronized: ")
                    .append(DATE_TIME.format(status.lastCompleted().atZone(ZoneId.systemDefault())));
        if (status.lostSupplier() != null) {
            lines.append("<br>Waiting for the node \"").append(Theme.escape(status.lostSupplier().nodeName()))
                    .append("\", which has supplied the data so far but cannot be used at the moment.");
            if (status.lostSupplier().otherAvailable())
                lines.append(" Do you want to download the data from another node instead? "
                        + "What has been received so far is then discarded.");
        }
        if (status.problem() != null)
            lines.append("<br>").append(Theme.escape(status.problem()));
        return lines.append("</div></html>").toString();
    }

    @Override
    public void refresh() {
        usersPanel.removeAll();
        statusLabels.clear();
        switchButtons.clear();
        nodePanels.clear();
        shownNodes.clear();
        List<NodeUserConfigurationProto> configs = actions.node.userConfigurations();
        for (int index = 0; index < configs.size(); index++) {
            if (index > 0)
                usersPanel.add(Box.createVerticalStrut(12));
            usersPanel.add(left(buildUserCard(index, configs.get(index))));
        }
        refreshStatus();
        usersPanel.revalidate();
        usersPanel.repaint();
    }

    private JPanel buildUserCard(int index, NodeUserConfigurationProto config) {
        UserId userId = NodeUserConfigs.userId(config);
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
        JLabel status = Theme.muted("");
        status.setName("userSyncStatus-" + index);
        statusLabels.put(userId, status);
        card.add(status);
        JButton switchSupplier = Theme.secondaryButton("Use another node");
        switchSupplier.setName("switchSupplier-" + index);
        switchSupplier.setVisible(false);
        switchSupplier.addActionListener(event -> switchSupplier(userId));
        switchButtons.put(userId, switchSupplier);
        card.add(UserActions.row(switchSupplier));
        card.add(Box.createVerticalStrut(12));
        JPanel nodes = Theme.column();
        nodes.setName("userNodes-" + index);
        nodePanels.put(userId, nodes);
        card.add(left(nodes));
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
        JButton remove = Theme.dangerButton("Remove user\u2026");
        remove.setName("removeUser-" + index);
        remove.addActionListener(event -> actions.removeUser(userId, config));
        card.add(Theme.formField("Label", UserActions.row(labelField, setLabel)));
        card.add(Box.createVerticalStrut(12));
        if (current) {
            card.add(UserActions.row(export, remove));
        } else {
            JButton select = Theme.primaryButton("Make current");
            select.setName("selectUser-" + index);
            select.addActionListener(event -> actions.selectUser(userId));
            card.add(UserActions.row(select, export, remove));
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
