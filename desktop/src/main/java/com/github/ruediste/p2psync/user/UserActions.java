package com.github.ruediste.p2psync.user;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.filechooser.FileFilter;
import javax.swing.filechooser.FileNameExtensionFilter;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.NodeBlockedException;
import com.github.ruediste.p2psync.proto.Node.NodeUserConfigurationProto;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;
import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * The user management actions of the desktop application: creating users,
 * setting labels, and exporting and importing key pairs. Each action reports
 * its outcome in the status bar and notifies the application when the users
 * changed. Also keeps track of the current user, whose data (such as the
 * contacts) the pages show. Must be used on the EDT.
 */
public final class UserActions {
    static final String KEY_FILE_EXTENSION = ".p2pkey";
    private static final FileFilter KEY_FILE_FILTER = new FileNameExtensionFilter("p2p-sync key pair (*.p2pkey)",
            "p2pkey");

    public final Node node;
    private final Supplier<JFrame> frame;
    private final Consumer<String> status;
    private final Runnable usersChanged;
    /** The selected user; see {@link #currentUser()}. */
    private UserId currentUser;

    public UserActions(Node node, Supplier<JFrame> frame, Consumer<String> status, Runnable usersChanged) {
        this.node = Objects.requireNonNull(node);
        this.frame = Objects.requireNonNull(frame);
        this.status = Objects.requireNonNull(status);
        this.usersChanged = Objects.requireNonNull(usersChanged);
    }

    public static String displayName(NodeUserConfigurationProto config) {
        return config.getUserLabel().isBlank() ? "Unnamed user" : config.getUserLabel();
    }

    /**
     * The current user: the selected user if it still exists on the node,
     * otherwise the first user, or {@code null} if the node has no user.
     */
    public UserId currentUser() {
        var configs = node.userConfigurations();
        if (configs.stream().noneMatch(config -> NodeUserConfigs.userId(config).equals(currentUser)))
            currentUser = configs.isEmpty() ? null : NodeUserConfigs.userId(configs.get(0));
        return currentUser;
    }

    /** The configuration of the current user, or {@code null} if there is none. */
    public NodeUserConfigurationProto currentUserConfiguration() {
        UserId userId = currentUser();
        return node.userConfigurations().stream()
                .filter(config -> NodeUserConfigs.userId(config).equals(userId)).findFirst().orElse(null);
    }

    /** Makes the given user the current user. */
    public void selectUser(UserId userId) {
        currentUser = userId;
        usersChanged.run();
        var config = currentUserConfiguration();
        if (config != null)
            status.accept("Switched to user \"" + displayName(config) + "\"");
    }

    /** Refreshes all pages after the node state changed. */
    public void changed() {
        usersChanged.run();
    }

    /** The application window, or {@code null} before it has been created. */
    public JFrame frame() {
        return frame.get();
    }

    /** Shows a message in the status bar. */
    public void status(String message) {
        status.accept(message);
    }

    public void createUser(String label) {
        try {
            UserId userId = node.createUser(label);
            usersChanged.run();
            status.accept("Created user " + (label.isEmpty() ? userId.hex() : "\"" + label + "\""));
        } catch (RuntimeException error) {
            reportError("Could not create the user", error);
        }
    }

    public void setUserLabel(UserId userId, String label) {
        try {
            node.setUserLabel(userId, label);
            usersChanged.run();
            status.accept(label.isEmpty() ? "Removed the user label" : "Set the user label to \"" + label + "\"");
        } catch (RuntimeException error) {
            reportError("Could not set the user label", error);
        }
    }

    public void removeUser(UserId userId, NodeUserConfigurationProto config) {
        String name = displayName(config);
        if (node.folders.hasOtherNodes(userId))
            leaveUser(userId, name);
        else
            removeUserNow(userId, name);
    }

    /**
     * Removes a user which other nodes host as well. They have to be told, and have
     * to receive the latest changes of this node. If none is available, the user
     * decides whether to wait for one.
     */
    private void leaveUser(UserId userId, String name) {
        var network = node.network();
        boolean available = network != null && network.syncCtrl != null
                && network.syncCtrl.status(userId).nodes() > 0;
        String title = "<html><b>Remove user \"" + Theme.escape(name) + "\" from this node?</b><br><br>";
        int answer;
        if (available) {
            answer = JOptionPane.showConfirmDialog(frame.get(),
                    title + "The user remains available on the other nodes. The latest changes<br>"
                            + "are passed on to them before the data is deleted from this node."
                            + lostFolders(userId) + "</html>",
                    "Remove user", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        } else {
            answer = JOptionPane.showOptionDialog(frame.get(),
                    title + "No other node hosting the user can be reached at the moment.<br><br>"
                            + "<b>Wait:</b> the user is removed as soon as another node has received the<br>"
                            + "latest changes.<br>"
                            + "<b>Remove now:</b> changes no other node has received are lost. This node<br>"
                            + "has to be removed on one of the others as well." + lostFolders(userId) + "</html>",
                    "Remove user", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null,
                    new String[] { "Wait", "Remove now", "Cancel" }, "Wait");
            if (answer == 1) {
                removeUserConfirmed(userId, name);
                return;
            }
        }
        if (answer != 0)
            return;
        try {
            node.folders.startRemovingUser(userId);
            usersChanged.run();
            status.accept("Passing on the latest changes of user \"" + name + "\"");
        } catch (RuntimeException error) {
            reportError("Could not remove the user", error);
        }
    }

    private void removeUserNow(UserId userId, String name) {
        int answer = JOptionPane.showConfirmDialog(frame.get(),
                "<html><b>Remove user \"" + Theme.escape(name) + "\" from this node?</b><br><br>"
                        + "The key pair is deleted from this node. Unless it was exported or is<br>"
                        + "available on another node, the user identity is lost." + lostFolders(userId) + "<br><br>"
                        + "User ID " + userId.hex() + "</html>",
                "Remove user", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer == JOptionPane.OK_OPTION)
            removeUserConfirmed(userId, name);
    }

    /** Warns about files which are not available on another node. */
    private String lostFolders(UserId userId) {
        return node.folders.hasOnlyCopy(userId)
                ? "<br><br><b>No other node has some of the shared folders. Their files are lost.</b>"
                : "";
    }

    private void removeUserConfirmed(UserId userId, String name) {
        try {
            node.removeUser(userId);
            usersChanged.run();
            status.accept("Removed user \"" + name + "\"");
        } catch (RuntimeException error) {
            reportError("Could not remove the user", error);
        }
    }

    /** Asks for a new name of a node taking part in a unit. */
    public void renameNode(FullGuid unitId, Participant unitNode) {
        Object name = JOptionPane.showInputDialog(frame.get(), "Name of the node", "Rename node",
                JOptionPane.PLAIN_MESSAGE, null, null, unitNode.name());
        if (name == null || name.toString().strip().equals(unitNode.name()))
            return;
        changeNodes("Could not rename the node", "Renamed the node to \"" + name.toString().strip() + "\"",
                unitId, unit -> unit.renameParticipant(unitNode.id(), name.toString().strip(), currentUser()));
    }

    /**
     * Removes a node which has been lost from a unit.
     *
     * @param type of the data of the unit, such as "user"
     */
    public void removeNode(FullGuid unitId, String type, Participant unitNode) {
        int answer = JOptionPane.showConfirmDialog(frame.get(),
                "<html><b>Remove the node \"" + Theme.escape(unitNode.name()) + "\"?</b><br><br>"
                        + "Only do this if the node is lost or not used anymore. Changes it has not passed<br>"
                        + "on to another node are lost, even if it returns.<br><br>"
                        + "If the node is still available, remove the " + type + " there instead.</html>",
                "Remove node", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer == JOptionPane.OK_OPTION)
            changeNodes("Could not remove the node", "Removed the node \"" + unitNode.name() + "\"", unitId,
                    unit -> unit.removeParticipant(unitNode.id(), currentUser()));
    }

    private void changeNodes(String failure, String success, FullGuid unitId,
            Consumer<OperationBasedSyncUnit<?>> change) {
        try {
            node.modify(() -> {
                var unit = node.findAnyUnit(unitId);
                if (unit == null || unit.isJoining() || unit.hasLeft())
                    throw new IllegalArgumentException("The data is not available on this node anymore");
                change.accept(unit);
            });
            status.accept(success);
        } catch (IllegalArgumentException error) {
            reportRejection(failure, error.getMessage());
        } catch (RuntimeException error) {
            reportError(failure, error);
        }
    }

    public void exportKeyPair(UserId userId, NodeUserConfigurationProto config) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Export key pair of " + displayName(config));
        chooser.setFileFilter(KEY_FILE_FILTER);
        String base = config.getUserLabel().isBlank() ? userId.hex().substring(0, 12)
                : config.getUserLabel().replaceAll("[^\\p{L}\\p{N}._-]+", "_");
        chooser.setSelectedFile(new File(base + KEY_FILE_EXTENSION));
        if (chooser.showSaveDialog(frame.get()) != JFileChooser.APPROVE_OPTION)
            return;
        Path path = chooser.getSelectedFile().toPath();
        if (!path.getFileName().toString().contains("."))
            path = path.resolveSibling(path.getFileName() + KEY_FILE_EXTENSION);
        if (Files.exists(path) && JOptionPane.showConfirmDialog(frame.get(), "Overwrite " + path + "?",
                "Export key pair", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION)
            return;
        try {
            Files.write(path, node.exportUserKeyPair(userId));
            status.accept("Exported the key pair of " + displayName(config) + " to " + path);
        } catch (IOException | RuntimeException error) {
            reportError("Could not export the key pair", error);
        }
    }

    /**
     * Shows a QR code which can be scanned by the Android app, to use the same user
     * there.
     */
    public void showQrCode(UserId userId, NodeUserConfigurationProto config) {
        String name = displayName(config);
        if (JOptionPane.showConfirmDialog(frame.get(),
                "<html><b>Show the key pair of \"" + Theme.escape(name) + "\" as QR code?</b><br><br>"
                        + "Everybody who sees or photographs the code can act as this user and read<br>"
                        + "everything. Make sure that nobody is watching and the screen is not shared.</html>",
                "Show QR code", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.OK_OPTION)
            return;
        try {
            var code = new QrCodeComponent(UserQrCode.create(node.exportUserKeyPair(userId)));
            code.setName("userQrCode");
            JOptionPane.showMessageDialog(frame.get(),
                    new Object[] { "In the P2P Sync app on the phone, select \"Scan QR code\".", code },
                    "Key pair of " + name, JOptionPane.PLAIN_MESSAGE);
        } catch (RuntimeException error) {
            reportError("Could not show the QR code", error);
        }
    }

    public void importKeyPair() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Import key pair");
        chooser.setFileFilter(KEY_FILE_FILTER);
        if (chooser.showOpenDialog(frame.get()) != JFileChooser.APPROVE_OPTION)
            return;
        Path path = chooser.getSelectedFile().toPath();
        try {
            UserId userId = node.importUserKeyPair(Files.readAllBytes(path));
            usersChanged.run();
            status.accept("Imported user " + userId.hex() + " from " + path);
        } catch (IOException | RuntimeException error) {
            reportError("Could not import the key pair", error);
        }
    }

    public void reportError(String message, Exception error) {
        String detail = error.getMessage() == null ? error.toString() : error.getMessage();
        status.accept(message + ": " + detail);
        if (error instanceof NodeBlockedException)
            return; // the window shows that the application has to be restarted
        showError(message, detail);
    }

    /** Reports an expected outcome which prevents what the user wanted to do. */
    public void reportRejection(String message, String reason) {
        status.accept(message + ": " + reason);
        showError(message, reason);
    }

    private void showError(String message, String detail) {
        JOptionPane.showMessageDialog(frame.get(), message + ":\n" + detail, "p2p-sync",
                JOptionPane.ERROR_MESSAGE);
    }

    /**
     * A card offering to create a new user or to import an existing one from an
     * exported key pair. Component names start with {@code namePrefix}.
     */
    public Theme.RoundedPanel addUserCard(String namePrefix) {
        Theme.RoundedPanel card = Theme.card();
        card.setName(namePrefix + "addUser");

        card.add(Theme.subheading("Create a new user"));
        card.add(Box.createVerticalStrut(4));
        card.add(Theme.muted("<html><div>Generates a new key pair, and thereby a new user identity.</div></html>"));
        card.add(Box.createVerticalStrut(10));
        JTextField label = Theme.textField(24);
        label.setName(namePrefix + "newUserLabel");
        label.setMaximumSize(label.getPreferredSize());
        JButton create = Theme.primaryButton("Create user");
        create.setName(namePrefix + "createUser");
        Runnable doCreate = () -> {
            createUser(label.getText().strip());
            label.setText("");
        };
        create.addActionListener(event -> doCreate.run());
        label.addActionListener(event -> doCreate.run());
        card.add(Theme.formField("Label", row(label, create)));

        card.add(Box.createVerticalStrut(20));
        card.add(Theme.subheading("Import an existing user"));
        card.add(Box.createVerticalStrut(4));
        card.add(Theme.muted("<html><div>Uses a key pair exported on another node, so this node acts as the "
                + "same user.</div></html>"));
        card.add(Box.createVerticalStrut(10));
        JButton importButton = Theme.secondaryButton("Import key pair\u2026");
        importButton.setName(namePrefix + "importKeyPair");
        importButton.addActionListener(event -> importKeyPair());
        card.add(row(importButton));
        return card;
    }

    /** A left-aligned horizontal row of components separated by small gaps. */
    public static JPanel row(JComponent... components) {
        JPanel row = new JPanel();
        row.setOpaque(false);
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        for (int i = 0; i < components.length; i++) {
            if (i > 0)
                row.add(Box.createHorizontalStrut(8));
            row.add(components[i]);
        }
        row.add(Box.createHorizontalGlue());
        return row;
    }
}
