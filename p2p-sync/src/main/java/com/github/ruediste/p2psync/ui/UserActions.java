package com.github.ruediste.p2psync.ui;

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
import javax.swing.JFileChooser;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.filechooser.FileFilter;
import javax.swing.filechooser.FileNameExtensionFilter;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.NodeUserConfigs;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationProto;

/**
 * The user management actions of the desktop application: creating users,
 * setting labels, and exporting and importing key pairs. Each action reports
 * its outcome in the status bar and notifies the application when the users
 * changed. Also keeps track of the current user, whose data (such as the
 * contacts) the pages show. Must be used on the EDT.
 */
final class UserActions {
    static final String KEY_FILE_EXTENSION = ".p2pkey";
    private static final FileFilter KEY_FILE_FILTER = new FileNameExtensionFilter("p2p-sync key pair (*.p2pkey)",
            "p2pkey");

    final Node node;
    private final Supplier<JFrame> frame;
    private final Consumer<String> status;
    private final Runnable usersChanged;
    /** The selected user; see {@link #currentUser()}. */
    private UserId currentUser;

    UserActions(Node node, Supplier<JFrame> frame, Consumer<String> status, Runnable usersChanged) {
        this.node = Objects.requireNonNull(node);
        this.frame = Objects.requireNonNull(frame);
        this.status = Objects.requireNonNull(status);
        this.usersChanged = Objects.requireNonNull(usersChanged);
    }

    static String displayName(NodeUserConfigurationProto config) {
        return config.getUserLabel().isBlank() ? "Unnamed user" : config.getUserLabel();
    }

    /**
     * The current user: the selected user if it still exists on the node,
     * otherwise the first user, or {@code null} if the node has no user.
     */
    UserId currentUser() {
        var configs = node.userConfigurations();
        if (configs.stream().noneMatch(config -> NodeUserConfigs.userId(config).equals(currentUser)))
            currentUser = configs.isEmpty() ? null : NodeUserConfigs.userId(configs.get(0));
        return currentUser;
    }

    /** The configuration of the current user, or {@code null} if there is none. */
    NodeUserConfigurationProto currentUserConfiguration() {
        UserId userId = currentUser();
        return node.userConfigurations().stream()
                .filter(config -> NodeUserConfigs.userId(config).equals(userId)).findFirst().orElse(null);
    }

    /** Makes the given user the current user. */
    void selectUser(UserId userId) {
        currentUser = userId;
        usersChanged.run();
        var config = currentUserConfiguration();
        if (config != null)
            status.accept("Switched to user \"" + displayName(config) + "\"");
    }

    /** Refreshes all pages after the node state changed. */
    void changed() {
        usersChanged.run();
    }

    /** The application window, or {@code null} before it has been created. */
    JFrame frame() {
        return frame.get();
    }

    /** Shows a message in the status bar. */
    void status(String message) {
        status.accept(message);
    }

    void createUser(String label) {
        try {
            UserId userId = node.createUser(label);
            usersChanged.run();
            status.accept("Created user " + (label.isEmpty() ? userId.hex() : "\"" + label + "\""));
        } catch (RuntimeException error) {
            reportError("Could not create the user", error);
        }
    }

    void setUserLabel(UserId userId, String label) {
        try {
            node.setUserLabel(userId, label);
            usersChanged.run();
            status.accept(label.isEmpty() ? "Removed the user label" : "Set the user label to \"" + label + "\"");
        } catch (RuntimeException error) {
            reportError("Could not set the user label", error);
        }
    }

    void removeUser(UserId userId, NodeUserConfigurationProto config) {
        String name = displayName(config);
        int answer = JOptionPane.showConfirmDialog(frame.get(),
                "<html><b>Remove user \"" + Theme.escape(name) + "\" from this node?</b><br><br>"
                        + "The key pair is deleted from this node. Unless it was exported or is<br>"
                        + "available on another node, the user identity is lost.<br><br>"
                        + "User ID " + userId.hex() + "</html>",
                "Remove user", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (answer != JOptionPane.OK_OPTION)
            return;
        try {
            node.removeUser(userId);
            usersChanged.run();
            status.accept("Removed user \"" + name + "\"");
        } catch (RuntimeException error) {
            reportError("Could not remove the user", error);
        }
    }

    void exportKeyPair(UserId userId, NodeUserConfigurationProto config) {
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

    void importKeyPair() {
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

    void reportError(String message, Exception error) {
        String detail = error.getMessage() == null ? error.toString() : error.getMessage();
        status.accept(message + ": " + detail);
        JOptionPane.showMessageDialog(frame.get(), message + ":\n" + detail, "p2p-sync",
                JOptionPane.ERROR_MESSAGE);
    }

    /**
     * A card offering to create a new user or to import an existing one from an
     * exported key pair. Component names start with {@code namePrefix}.
     */
    Theme.RoundedPanel addUserCard(String namePrefix) {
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
        // open the dialog later, so the triggering event (e.g. a SwingDrive click) returns first
        importButton.addActionListener(event -> SwingUtilities.invokeLater(this::importKeyPair));
        card.add(row(importButton));
        return card;
    }

    /** A left-aligned horizontal row of components separated by small gaps. */
    static JPanel row(JComponent... components) {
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
