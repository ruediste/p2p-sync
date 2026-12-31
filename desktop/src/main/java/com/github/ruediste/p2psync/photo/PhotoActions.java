package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.JButton;
import javax.swing.JDialog;
import javax.swing.JFileChooser;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoTransferService.TransferObserver;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/** What can be done with the selected photos. Asks for the details and reports the result. */
final class PhotoActions {
    private final ProfileActions actions;

    PhotoActions(ProfileActions actions) {
        this.actions = actions;
    }

    static String photos(int count) {
        return count == 1 ? "1 photo" : count + " photos";
    }

    void delete(ProfileId profile, List<PhotoHash> photos) {
        if (photos.isEmpty())
            return;
        boolean single = photos.size() == 1;
        Object[] options = { "Delete everywhere", "Cancel" };
        if (JOptionPane.showOptionDialog(actions.frame(), "<html><b>Delete " + photos(photos.size())
                + " everywhere?</b><br><br>" + (single ? "It is" : "They are") + " deleted on all your devices. "
                + "You can restore " + (single ? "it" : "them") + " from the recycle bin for 30 days.</html>",
                "Delete everywhere", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options,
                options[1]) != 0)
            return;
        Background.run(() -> {
            actions.device.photos.delete(profile, photos);
            return null;
        }, ignored -> {
            // the page is refreshed by the change
        }, error -> actions.reportError("Could not delete the photos", error));
    }

    // ------------------------------------------------------------------
    // Saving
    // ------------------------------------------------------------------

    private record Saved(int count, int unavailable) {
    }

    /** Copies the full files to a directory. */
    void save(ProfileId profile, List<PhotoHash> photos) {
        if (photos.isEmpty())
            return;
        var chooser = new JFileChooser();
        chooser.setDialogTitle("Save " + photos(photos.size()));
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (chooser.showDialog(actions.frame(), "Save here") != JFileChooser.APPROVE_OPTION)
            return;
        var directory = chooser.getSelectedFile().toPath();
        var cancelled = new AtomicBoolean();
        var dialog = new JDialog(actions.frame(), "Saving photos", true);
        dialog.setName("savingPhotos");
        dialog.setDefaultCloseOperation(JDialog.DO_NOTHING_ON_CLOSE);
        var progress = Theme.muted("0 of " + photos(photos.size()));
        progress.setName("saveProgress");
        JButton cancel = Theme.secondaryButton("Cancel");
        cancel.addActionListener(event -> {
            cancelled.set(true);
            cancel.setEnabled(false);
        });
        JPanel panel = Theme.column();
        panel.setBorder(new EmptyBorder(16, 24, 16, 24));
        panel.add(progress);
        panel.add(javax.swing.Box.createVerticalStrut(12));
        panel.add(cancel);
        dialog.setContentPane(panel);
        dialog.pack();
        dialog.setMinimumSize(new java.awt.Dimension(320, 120));
        dialog.setLocationRelativeTo(actions.frame());
        Background.run(() -> {
            int saved = 0;
            int unavailable = 0;
            for (var photo : photos) {
                if (cancelled.get())
                    break;
                if (save(profile, photo, directory, cancelled))
                    saved++;
                else if (!cancelled.get())
                    unavailable++;
                int current = saved + unavailable;
                SwingUtilities.invokeLater(() -> progress.setText(current + " of " + photos(photos.size())));
            }
            return new Saved(saved, unavailable);
        }, result -> {
            dialog.dispose();
            if (result.unavailable > 0)
                JOptionPane.showMessageDialog(actions.frame(), "<html>" + photos(result.count) + " saved.<br>"
                        + photos(result.unavailable) + " could not be saved. Connect to another device which has "
                        + (result.unavailable == 1 ? "it" : "them") + ", and try again.</html>", "Saving photos",
                        JOptionPane.WARNING_MESSAGE);
        }, error -> {
            dialog.dispose();
            actions.reportError("Could not save the photos", error);
        });
        dialog.setVisible(true);
    }

    /** Returns whether the photo was available. */
    private boolean save(ProfileId profile, PhotoHash photo, Path directory, AtomicBoolean cancelled)
            throws IOException {
        var entry = actions.device.photos.get(profile, photo);
        if (entry == null)
            return false;
        Path target = null;
        boolean completed = false;
        try {
            target = create(directory, entry.fileName());
            try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.WRITE)) {
                completed = actions.device.photos.export(profile, entry, out, new TransferObserver() {
                    @Override
                    public boolean isStopped() {
                        return cancelled.get();
                    }

                    @Override
                    public void received(long bytes) {
                        // the number of photos is shown
                    }
                });
            }
            if (completed)
                Files.setLastModifiedTime(target, FileTime.fromMillis(entry.takenAt()));
            return completed;
        } finally {
            if (!completed && target != null)
                Files.deleteIfExists(target);
        }
    }

    /** Existing files are not replaced. */
    static Path create(Path directory, String name) throws IOException {
        int dot = name.lastIndexOf('.');
        for (int i = 1;; i++) {
            var file = directory.resolve(i == 1 ? name
                    : dot <= 0 ? name + " (" + i + ")"
                            : name.substring(0, dot) + " (" + i + ")" + name.substring(dot));
            try {
                return Files.createFile(file);
            } catch (FileAlreadyExistsException e) {
                // try the next name
            }
        }
    }
}
