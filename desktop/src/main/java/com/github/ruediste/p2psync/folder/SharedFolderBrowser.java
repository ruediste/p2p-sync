package com.github.ruediste.p2psync.folder;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

import javax.swing.Box;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingWorker;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows the files of a shared folder, one directory at a time, and allows
 * changing them. Not visible if no folder is shown. Remembers what was shown for
 * each profile and folder until the application is closed. Must be used on the EDT.
 */
final class SharedFolderBrowser extends JPanel {
    private static final int PAGE_SIZE = 200;
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT);

    private final ProfileActions actions;
    private final DirectoryPathBar pathBar = new DirectoryPathBar(this::showDirectory);
    /** Why another directory is shown than before. */
    private final JLabel deleted = Theme.muted("");
    private final DefaultListModel<SharedFolderEntry> entries = new DefaultListModel<>();
    private final JList<SharedFolderEntry> list = new JList<>(entries);
    private final JButton more = Theme.ghostButton("Show more");
    private final JButton up = Theme.secondaryButton("Up");

    /** Only enabled if the profile can change the files. */
    private final List<JButton> changing = new ArrayList<>();

    /** What is shown of a folder. */
    private static final class Position {
        DirectoryPath path = DirectoryPath.ROOT;
        /** The number of entries to be shown. */
        int limit = PAGE_SIZE;
        /** The directory shown before, if it was deleted, otherwise {@code null}. */
        String deleted;
    }

    private record PositionKey(ProfileId profile, FullGuid folder) {
    }

    private final Map<PositionKey, Position> positions = new HashMap<>();
    /** The folder shown for each profile. */
    private final Map<ProfileId, FullGuid> shownFolders = new HashMap<>();

    private ProfileId profile;
    /** {@code null} if none is shown. */
    private FullGuid folder;
    private String label = "";
    /** Of the folder. */
    private Position position = new Position();

    SharedFolderBrowser(ProfileActions actions) {
        super(new BorderLayout(0, 8));
        this.actions = actions;
        setOpaque(false);
        setName("folderBrowser");
        setVisible(false);
        // names can come from other profiles
        deleted.putClientProperty("html.disable", true);
        deleted.setName("directoryDeleted");
        list.setName("folderFiles");
        list.setFont(Theme.BODY);
        list.setVisibleRowCount(12);
        list.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> component, Object value, int index,
                    boolean selected, boolean focused) {
                putClientProperty("html.disable", true);
                return super.getListCellRendererComponent(component, describe((SharedFolderEntry) value), index,
                        selected, focused);
            }
        });
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent event) {
                if (event.getClickCount() == 2)
                    open();
            }
        });
        more.setName("moreFiles");
        more.addActionListener(event -> {
            position.limit += PAGE_SIZE;
            refreshEntries();
        });

        var top = Theme.column();
        top.add(left(pathBar));
        deleted.setAlignmentX(LEFT_ALIGNMENT);
        top.add(deleted);
        top.add(Box.createVerticalStrut(8));
        // two rows, as there is not enough space in a small window
        top.add(left(ProfileActions.row(button(up, "folderUp", this::up),
                button(Theme.secondaryButton("Open"), "openDirectory", this::open),
                changing(button(Theme.secondaryButton("Add files\u2026"), "addFiles", this::addFiles)),
                button(Theme.secondaryButton("Save a copy\u2026"), "saveCopy", this::saveCopy))));
        top.add(Box.createVerticalStrut(8));
        top.add(left(ProfileActions.row(
                changing(button(Theme.secondaryButton("New folder\u2026"), "newDirectory", this::createDirectory)),
                changing(button(Theme.secondaryButton("Rename\u2026"), "renameFile", this::rename)),
                changing(button(Theme.dangerButton("Delete\u2026"), "deleteFile", this::delete)))));
        add(top, BorderLayout.NORTH);
        add(Theme.scroll(list), BorderLayout.CENTER);
        add(ProfileActions.row(more), BorderLayout.SOUTH);
    }

    private static JPanel left(JPanel panel) {
        panel.setAlignmentX(LEFT_ALIGNMENT);
        return panel;
    }

    private static JButton button(JButton button, String name, Runnable action) {
        button.setName(name);
        button.addActionListener(event -> action.run());
        return button;
    }

    private JButton changing(JButton button) {
        changing.add(button);
        return button;
    }

    private static String describe(SharedFolderEntry entry) {
        if (entry.directory())
            return entry.name() + "/";
        return entry.name() + "    " + Theme.size(entry.size()) + "    "
                + DATE_TIME.format(Instant.ofEpochSecond(0, entry.modificationNanos()).atZone(ZoneId.systemDefault()));
    }

    /**
     * Shows a folder at the position where the user has left it, at first its root
     * directory. Visible after the next refresh.
     */
    void show(ProfileId profile, FullGuid folder) {
        shownFolders.put(profile, folder);
    }

    /** @param folders those of the profile */
    void refresh(ProfileId profile, List<SharedUnitInfo> folders) {
        this.profile = profile;
        folder = shownFolders.get(profile);
        var info = folders.stream().filter(existing -> existing.id().equals(folder)
                && existing.readable()).findFirst();
        if (info.isEmpty()) {
            folder = null;
            shownFolders.remove(profile);
        } else {
            label = info.get().label();
            position = positions.computeIfAbsent(new PositionKey(profile, folder), key -> new Position());
        }
        setVisible(folder != null);
        changing.forEach(button -> button.setEnabled(info.isPresent() && info.get().writable()));
        if (folder != null)
            refreshEntries();
    }

    private void showDirectory(DirectoryPath path) {
        position.path = path;
        position.limit = PAGE_SIZE;
        position.deleted = null;
        list.clearSelection();
        refreshEntries();
    }

    private void refreshEntries() {
        if (folder == null || actions.device.haltedBy() != null)
            return;
        var shown = actions.device.read(() -> {
            var unit = actions.device.findFolder(folder);
            if (unit == null)
                return null;
            // could have been moved or deleted by another device
            var path = position.path.existing(unit.files);
            if (!path.directory().equals(position.path.directory())) {
                position.deleted = position.path.name();
                position.limit = PAGE_SIZE;
            }
            position.path = path;
            return unit.files.list(path.directory(), -1, position.limit + 1);
        });
        if (shown == null)
            return;
        int limit = position.limit;
        pathBar.show(label, position.path);
        deleted.setVisible(position.deleted != null);
        if (position.deleted != null)
            deleted.setText("The folder \"" + position.deleted + "\" was deleted. \""
                    + (position.path.isRoot() ? label : position.path.name()) + "\" is shown instead.");
        up.setEnabled(!position.path.isRoot());
        more.setVisible(shown.size() > limit);
        var visible = shown.subList(0, Math.min(limit, shown.size()));
        if (Collections.list(entries.elements()).equals(visible))
            return;
        var selected = list.getSelectedValue();
        entries.clear();
        visible.forEach(entries::addElement);
        if (selected != null)
            visible.stream().filter(entry -> entry.id().equals(selected.id())).findFirst()
                    .ifPresent(entry -> list.setSelectedValue(entry, false));
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void up() {
        showDirectory(position.path.parent());
    }

    private void open() {
        var selected = list.getSelectedValue();
        if (selected != null && selected.directory())
            showDirectory(position.path.child(selected));
    }

    /** The selected file or directory. Tells the user to select one if needed. */
    private Optional<SharedFolderEntry> selected() {
        if (list.getSelectedValue() == null)
            actions.status("Select a file or folder first");
        return Optional.ofNullable(list.getSelectedValue());
    }

    private void change(String failure, Consumer<SharedFolderStore> change) {
        FullGuid changed = folder;
        try {
            actions.device.modify(() -> {
                var unit = actions.device.findFolder(changed);
                if (unit == null)
                    throw new NoSuchElementException("The folder is not available anymore");
                change.accept(unit.files);
            });
        } catch (IllegalArgumentException | NoSuchElementException error) {
            actions.reportRejection(failure, error.getMessage());
        } catch (RuntimeException error) {
            actions.reportError(failure, error);
        }
        refreshEntries();
    }

    private String askName(String title, String initial) {
        Object name = JOptionPane.showInputDialog(actions.frame(), "Name", title, JOptionPane.PLAIN_MESSAGE, null,
                null, initial);
        return name == null ? null : name.toString();
    }

    private void createDirectory() {
        // another one could be shown after entering the name
        FullGuid parent = position.path.directory();
        String name = askName("New folder", "");
        if (name != null)
            change("Could not create the folder", files -> files.createDirectory(profile, parent, name));
    }

    private void rename() {
        selected().ifPresent(entry -> {
            String name = askName("Rename", entry.name());
            if (name != null && !name.equals(entry.name()))
                change("Could not rename \"" + entry.name() + "\"",
                        files -> files.move(profile, entry.id(), entry.parent(), name));
        });
    }

    private void delete() {
        selected().ifPresent(entry -> {
            int answer = JOptionPane.showConfirmDialog(actions.frame(),
                    "<html><b>Delete \"" + Theme.escape(entry.name()) + "\""
                            + (entry.directory() ? " and everything in it" : "") + "?</b><br><br>"
                            + "It is deleted on all devices, and cannot be restored.</html>",
                    "Delete", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
            if (answer == JOptionPane.OK_OPTION)
                change("Could not delete \"" + entry.name() + "\"", files -> files.delete(profile, entry.id()));
        });
    }

    private void addFiles() {
        var chooser = new JFileChooser();
        chooser.setDialogTitle("Add files");
        chooser.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
        chooser.setMultiSelectionEnabled(true);
        if (chooser.showOpenDialog(actions.frame()) != JFileChooser.APPROVE_OPTION)
            return;
        var files = List.of(chooser.getSelectedFiles());
        ProfileId addingProfile = profile;
        FullGuid target = folder;
        FullGuid targetDirectory = position.path.directory();
        runInBackground("Adding files", "Could not add the files", () -> {
            for (var file : files)
                actions.device.folders.addFile(addingProfile, target, targetDirectory, file.toPath());
            return "Added " + files.size() + (files.size() == 1 ? " file" : " files");
        });
    }

    private void saveCopy() {
        selected().ifPresent(entry -> {
            var chooser = new JFileChooser();
            chooser.setDialogTitle("Save a copy of " + entry.name());
            chooser.setSelectedFile(new File(chooser.getCurrentDirectory(), entry.name()));
            if (chooser.showSaveDialog(actions.frame()) != JFileChooser.APPROVE_OPTION)
                return;
            Path target = chooser.getSelectedFile().toPath();
            if (Files.exists(target) && JOptionPane.showConfirmDialog(actions.frame(), "Overwrite " + target + "?",
                    "Save a copy", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION)
                return;
            FullGuid source = folder;
            runInBackground("Saving a copy", "Could not save a copy of \"" + entry.name() + "\"", () -> {
                actions.device.folders.saveCopy(source, entry.id(), target);
                return "Saved a copy to " + target;
            });
        });
    }

    /** @param task returns the message shown afterwards */
    private void runInBackground(String progress, String failure, Callable<String> task) {
        actions.status(progress + "\u2026");
        new SwingWorker<String, Void>() {
            @Override
            protected String doInBackground() throws Exception {
                return task.call();
            }

            @Override
            protected void done() {
                try {
                    actions.status(get());
                } catch (ExecutionException e) {
                    actions.reportError(failure, e.getCause() instanceof Exception cause ? cause : e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                refreshEntries();
            }
        }.execute();
    }
}
