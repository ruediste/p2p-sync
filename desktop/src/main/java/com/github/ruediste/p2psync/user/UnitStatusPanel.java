package com.github.ruediste.p2psync.user;

import java.awt.Component;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.function.Supplier;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JPanel;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.sync.SyncStatus;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows how the synchronization of a sync unit with other nodes is going, and
 * the nodes taking part in it. Allows renaming and removing the nodes. Must be
 * used on the EDT.
 */
public final class UnitStatusPanel extends JPanel {
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM);

    private final UserActions actions;
    private final FullGuid unitId;
    private final String type;
    private final String suffix;
    private final Supplier<String> additionalText;
    private final JLabel status = Theme.muted("");
    /** Only visible if this is possible. */
    private final JButton switchSupplier = Theme.secondaryButton("Use another node");
    private final JPanel nodesPanel = Theme.column();
    /** What the {@link #nodesPanel} shows. */
    private List<Participant> shownNodes = List.of();

    /**
     * @param type           of the data, such as "user"
     * @param suffix         of the component names, unique on the page
     * @param additionalText HTML shown before the status, can be empty
     */
    public UnitStatusPanel(UserActions actions, FullGuid unitId, String type, String suffix,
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
        add(left(UserActions.row(switchSupplier)));
        add(Box.createVerticalStrut(12));
        nodesPanel.setName(type + "Nodes-" + suffix);
        add(left(nodesPanel));
    }

    private static <T extends JComponent> T left(T component) {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        return component;
    }

    private void switchSupplier() {
        var network = actions.node.network();
        if (network == null || network.syncCtrl == null)
            return;
        network.syncCtrl.switchSupplier(unitId);
        actions.status("Downloading the data from another node");
        refresh();
    }

    /** Has to be called regularly. */
    public void refresh() {
        if (actions.node.blockedBy() != null)
            return;
        var network = actions.node.network();
        SyncStatus syncStatus = network == null || network.syncCtrl == null ? null
                : network.syncCtrl.status(unitId);
        status.setText(statusText(syncStatus));
        switchSupplier.setVisible(syncStatus != null && syncStatus.lostSupplier() != null
                && syncStatus.lostSupplier().otherAvailable());
        refreshNodes();
    }

    private boolean canChange(Participant unitNode) {
        return actions.node.read(() -> {
            var unit = actions.node.findAnyUnit(unitId);
            return unit != null && actions.currentUser() != null
                    && unit.canChangeParticipant(unitNode.id(), actions.currentUser());
        });
    }

    private void refreshNodes() {
        List<Participant> nodes = actions.node.read(() -> {
            var unit = actions.node.findAnyUnit(unitId);
            return unit == null || unit.isJoining() || unit.hasLeft() || unit.isExcluded() ? List.of()
                    : unit.participants();
        });
        // keep the components while the user might be using them
        if (nodes.equals(shownNodes))
            return;
        shownNodes = nodes;
        nodesPanel.removeAll();
        if (!nodes.isEmpty())
            nodesPanel.add(left(Theme.subheading("Nodes of this " + type)));
        for (int i = 0; i < nodes.size(); i++) {
            Participant unitNode = nodes.get(i);
            String nodeSuffix = "-" + suffix + "-" + i;
            JLabel description = Theme.muted(nodeText(unitNode));
            description.setName("node" + nodeSuffix);
            nodesPanel.add(Box.createVerticalStrut(8));
            nodesPanel.add(left(description));
            if (unitNode.removing() || !canChange(unitNode))
                continue;
            JButton rename = Theme.secondaryButton("Rename\u2026");
            rename.setName("renameNode" + nodeSuffix);
            rename.addActionListener(event -> {
                actions.renameNode(unitId, unitNode);
                refresh();
            });
            JButton remove = Theme.dangerButton("Remove node\u2026");
            remove.setName("removeNode" + nodeSuffix);
            remove.addActionListener(event -> {
                actions.removeNode(unitId, type, unitNode);
                refresh();
            });
            nodesPanel.add(Box.createVerticalStrut(4));
            nodesPanel.add(left(unitNode.local() ? UserActions.row(rename) : UserActions.row(rename, remove)));
        }
        nodesPanel.revalidate();
        nodesPanel.repaint();
    }

    private static String nodeText(Participant unitNode) {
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
    private String statusText(SyncStatus status) {
        boolean joining = actions.node.read(() -> {
            var unit = actions.node.findAnyUnit(unitId);
            return unit != null && unit.isJoining();
        });
        var lines = new StringBuilder("<html><div>").append(additionalText.get());
        if (joining)
            lines.append("The data of this ").append(type).append(" is not available on this node yet. It is "
                    + "downloaded from another node hosting the ").append(type).append(".<br>");
        if (status == null)
            return lines.append("Not connected to the network.</div></html>").toString();
        lines.append(switch (status.nodes()) {
            case 0 -> "No other node hosting this " + type + " has been found.";
            case 1 -> "1 other node hosting this " + type + " has been found.";
            default -> status.nodes() + " other nodes hosting this " + type + " have been found.";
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
}
