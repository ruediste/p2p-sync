package com.github.ruediste.p2psync.folder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.Timer;

import com.github.ruediste.p2psync.fuse.FuseMount;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.profile.UnitStatusPanel;
import com.github.ruediste.p2psync.sharing.ReplaceCopyDialog;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.sharing.SharedUnitMembersPanel;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Manages the shared folders of the current profile: creates, renames and removes
 * them, and selects which are downloaded to this device. Shows how the
 * synchronization is going, and the files of a folder, see
 * {@link SharedFolderBrowser}.
 */
public final class SharedFoldersPage extends Page {
    public static final String NAME = "folders";

    private static final int STATUS_INTERVAL_MILLIS = 500;

    private final ProfileActions actions;
    private final SharedFolderMountAppCtrl folderMount;
    private final JCheckBox onlySelected = new JCheckBox("Only download the selected folders to this computer");
    private final JTextField newName = Theme.textField(24);
    private final JTextField mountPath = Theme.textField(32);
    private final JButton mount = Theme.secondaryButton("");
    private final JLabel mountStatus = Theme.muted("");
    private final JPanel foldersPanel = Theme.column();
    private final SharedFolderBrowser browser;
    private final SharedUnitMembersPanel membersPanel;
    private final List<UnitStatusPanel> statusPanels = new ArrayList<>();
    private final Timer statusTimer = new Timer(STATUS_INTERVAL_MILLIS, event -> {
        if (isShowing())
            refreshStatus();
    });
    /** What is shown at the moment. */
    private List<SharedUnitInfo> shownFolders;
    private ProfileId shownProfile;
    private boolean shownOnlySelected;

    public SharedFoldersPage(ProfileActions actions, SharedFolderMountAppCtrl folderMount) {
        super(NAME, "Folders", "Your shared folders. Their files are the same on all your devices on which they are "
                + "downloaded.");
        this.actions = actions;
        this.folderMount = folderMount;
        browser = new SharedFolderBrowser(actions);
        membersPanel = new SharedUnitMembersPanel(actions);
        onlySelected.setName("onlySelectedFolders");
        onlySelected.setFont(Theme.BODY);
        onlySelected.setOpaque(false);
        onlySelected.addActionListener(event -> run("Could not change the setting",
                () -> actions.device.folders.setOnlySelected(onlySelected.isSelected())));
        content.add(left(onlySelected));
        content.add(Box.createVerticalStrut(12));
        content.add(left(foldersPanel));
        content.add(Box.createVerticalStrut(20));
        content.add(left(browser));
        content.add(left(membersPanel));
        content.add(Box.createVerticalStrut(20));
        content.add(section("Create a folder"));
        content.add(Box.createVerticalStrut(10));
        newName.setName("newFolderName");
        newName.setMaximumSize(newName.getPreferredSize());
        newName.addActionListener(event -> create());
        JButton create = Theme.primaryButton("Create folder");
        create.setName("createFolder");
        create.addActionListener(event -> create());
        content.add(left(Theme.formField("Name", ProfileActions.row(newName, create))));
        content.add(Box.createVerticalStrut(20));
        content.add(section("Use the folders and photos in other applications"));
        content.add(Box.createVerticalStrut(10));
        mountPath.setName("mountPath");
        mountPath.setMaximumSize(mountPath.getPreferredSize());
        mountPath.setText(folderMount.configuredPath()
                .orElse(Path.of(System.getProperty("user.home"), "p2p-sync")).toString());
        mount.setName("mountFolders");
        mount.addActionListener(event -> changeMount());
        content.add(left(Theme.formField("Show them as files of this computer, in this empty folder",
                ProfileActions.row(mountPath, mount))));
        content.add(Box.createVerticalStrut(6));
        JLabel allProfiles = Theme.muted(Theme.html("Contains the folders and photos of all profiles on this computer, "
                + "whichever is selected here. Other applications can access all of them."));
        allProfiles.setName("mountProfiles");
        content.add(left(allProfiles));
        content.add(Box.createVerticalStrut(6));
        mountStatus.setName("mountStatus");
        content.add(left(mountStatus));
    }

    private void changeMount() {
        run("Could not change the folder", () -> folderMount
                .configure(folderMount.mountedPath().isPresent() ? null : Path.of(mountPath.getText().strip())));
    }

    private void refreshMount() {
        var unavailable = FuseMount.unavailableReason();
        var mounted = folderMount.mountedPath();
        mount.setText(mounted.isPresent() ? "Unmount" : "Mount");
        mount.setEnabled(mounted.isPresent() || unavailable.isEmpty());
        mountPath.setEnabled(mounted.isEmpty() && unavailable.isEmpty());
        mountStatus.setText(mounted.map(path -> "Available at " + path).or(() -> unavailable)
                .or(() -> folderMount.problem().map(problem -> "Could not mount: " + problem))
                .orElse("Not mounted"));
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
        statusPanels.forEach(UnitStatusPanel::refresh);
        refreshMount();
    }

    private boolean run(String failure, Runnable action) {
        try {
            action.run();
            refresh();
            return true;
        } catch (IllegalArgumentException error) {
            actions.reportRejection(failure, error.getMessage());
        } catch (RuntimeException error) {
            actions.reportError(failure, error);
        }
        refresh();
        return false;
    }

    private void create() {
        ProfileId profile = actions.currentProfile();
        String name = newName.getText().strip();
        if (run("Could not create the folder", () -> browser.show(profile,
                actions.device.folders.create(profile, name)))) {
            newName.setText("");
            actions.status("Created the folder \"" + name + "\"");
        }
    }

    private void rename(SharedUnitInfo folder) {
        ProfileId profile = actions.currentProfile();
        Object name = JOptionPane.showInputDialog(actions.frame(), "Name of the folder", "Rename folder",
                JOptionPane.PLAIN_MESSAGE, null, null, folder.label());
        if (name != null)
            run("Could not rename the folder",
                    () -> actions.device.folders.setLabel(profile, folder.id(), name.toString().strip()));
    }

    private void remove(SharedUnitInfo folder) {
        ProfileId profile = actions.currentProfile();
        if (confirm("Remove the folder \"" + folder.label() + "\"?",
                "The folder and its files are removed from <b>all your devices</b>. If there are other<br>"
                        + "members, they keep it, and you are not a member anymore. Otherwise, <b>the "
                        + "files are lost</b>.",
                "Remove folder"))
            run("Could not remove the folder", () -> actions.device.folders.remove(profile, folder.id()));
    }

    private void select(SharedUnitInfo folder, boolean selected) {
        if (!selected && folder.state() == SharedUnitInfo.State.AVAILABLE && !folder.otherDevices()
                && !confirm("Remove the files of \"" + folder.label() + "\"?",
                        "No other device has this folder. <b>The files are lost.</b>", "Remove files")) {
            shownFolders = null; // restores the check box
            refresh();
            return;
        }
        run("Could not change the selection", () -> actions.device.folders.select(folder.id(), selected));
    }

    private boolean confirm(String question, String details, String title) {
        return JOptionPane.showConfirmDialog(actions.frame(),
                "<html><b>" + Theme.escape(question) + "</b><br><br>" + details + "</html>", title,
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION;
    }

    @Override
    public void refresh() {
        if (actions.device.haltedBy() != null)
            return;
        ProfileId profile = actions.currentProfile();
        List<SharedUnitInfo> folders = profile == null ? List.of() : actions.device.folders.list(profile);
        browser.refresh(profile, folders);
        membersPanel.refresh(profile, folders);
        boolean selectable = actions.device.folders.isOnlySelected();
        onlySelected.setSelected(selectable);
        refreshMount();
        // keep the components while the user might be using them
        if (folders.equals(shownFolders) && profile != null && profile.equals(shownProfile)
                && selectable == shownOnlySelected)
            return;
        shownFolders = folders;
        shownProfile = profile;
        shownOnlySelected = selectable;
        foldersPanel.removeAll();
        statusPanels.clear();
        if (folders.isEmpty())
            foldersPanel.add(left(Theme.emptyState("No folders", "Create a folder to share files between devices.")));
        for (int i = 0; i < folders.size(); i++) {
            foldersPanel.add(left(buildCard(i, folders.get(i))));
            foldersPanel.add(Box.createVerticalStrut(12));
        }
        refreshStatus();
        foldersPanel.revalidate();
        foldersPanel.repaint();
    }

    private JPanel buildCard(int index, SharedUnitInfo folder) {
        Theme.RoundedPanel card = Theme.card();
        card.setName("folder-" + index);
        JLabel heading = Theme.subheading("");
        // the label can come from another profile
        heading.putClientProperty("html.disable", true);
        heading.setText(folder.label());
        heading.setName("folderHeading-" + index);
        card.add(heading);
        card.add(Box.createVerticalStrut(4));
        var status = new UnitStatusPanel(actions, folder.id(), "folder", String.valueOf(index), () -> switch (folder
                .state()) {
            case NOT_DOWNLOADED -> "Not downloaded to this computer.<br>";
            case LEAVING -> "The files are being removed from this computer. Waiting until another device has received "
                    + "the latest changes.<br>";
            case EXCLUDED -> "You are not a member of this folder anymore. The files on this computer are kept, but they "
                    + "cannot be changed and are not synchronized.<br>";
            case REPLACEABLE -> "This computer was removed from the folder, but can join again. Its files contain "
                    + "changes no other device has received. They are lost when they are replaced with the current "
                    + "ones, so save copies of what you need first.<br>";
            case JOINING, AVAILABLE -> "";
        });
        statusPanels.add(status);
        card.add(status);
        card.add(Box.createVerticalStrut(12));
        if (shownOnlySelected) {
            var selected = new JCheckBox("Download to this computer", folder.selected());
            selected.setName("selectFolder-" + index);
            selected.setFont(Theme.BODY);
            selected.setOpaque(false);
            selected.addActionListener(event -> select(folder, selected.isSelected()));
            card.add(left(selected));
            card.add(Box.createVerticalStrut(8));
        }
        JButton open = Theme.primaryButton("Show files");
        open.setName("openFolder-" + index);
        open.setEnabled(folder.readable());
        open.addActionListener(event -> {
            browser.show(actions.currentProfile(), folder.id());
            refresh();
        });
        JButton members = Theme
                .secondaryButton(folder.members() > 1 ? "Members (" + folder.members() + ")" : "Share\u2026");
        members.setName("folderMembers-" + index);
        members.setEnabled(folder.state() == SharedUnitInfo.State.AVAILABLE);
        members.addActionListener(event -> {
            membersPanel.show(folder.id());
            refresh();
        });
        JButton rename = Theme.secondaryButton("Rename\u2026");
        rename.setName("renameFolder-" + index);
        rename.addActionListener(event -> rename(folder));
        JButton remove = Theme.dangerButton("Remove folder\u2026");
        remove.setName("removeFolder-" + index);
        remove.addActionListener(event -> remove(folder));
        card.add(ProfileActions.row(open, members, rename, remove));
        if (folder.state() == SharedUnitInfo.State.REPLACEABLE) {
            JButton replace = Theme.secondaryButton("Replace the files\u2026");
            replace.setName("replaceCopy-" + index);
            replace.addActionListener(event -> replaceCopy(folder));
            card.add(Box.createVerticalStrut(8));
            card.add(left(ProfileActions.row(replace)));
        }
        return card;
    }

    private void replaceCopy(SharedUnitInfo folder) {
        if (ReplaceCopyDialog.confirm(actions.frame(), SharedUnitType.FOLDER, folder.label()))
            run("Could not replace the files", () -> actions.device.folders.replaceCopy(folder.id()));
    }
}
