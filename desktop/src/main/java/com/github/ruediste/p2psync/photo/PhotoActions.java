package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import javax.swing.JCheckBox;
import javax.swing.JFileChooser;
import javax.swing.JLabel;
import javax.swing.JOptionPane;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoAlbumService.Containing;
import com.github.ruediste.p2psync.photo.PhotoService.AddObserver;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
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

    void delete(PhotoCollection collection, List<PhotoHash> photos) {
        if (photos.isEmpty())
            return;
        if (collection.isLibrary())
            Background.run(() -> actions.device.albums.containing(collection.profile(), photos),
                    albums -> deleteFromLibrary(collection, photos, albums), this::notDeleted);
        else
            Background.run(() -> photos.stream()
                    .filter(photo -> actions.device.photos.mayModify(collection, photo)).toList(),
                    permitted -> deleteFromAlbum(collection, permitted, photos.size() - permitted.size()),
                    this::notDeleted);
    }

    private void notDeleted(Exception error) {
        actions.reportError("Could not delete the photos", error);
    }

    private void deleteFromLibrary(PhotoCollection library, List<PhotoHash> photos, List<Containing> albums) {
        boolean single = photos.size() == 1;
        var content = new ArrayList<Object>();
        content.add("<html><b>Delete " + photos(photos.size()) + " everywhere?</b><br><br>"
                + (single ? "It is" : "They are") + " deleted on all your devices. You can restore "
                + (single ? "it" : "them") + " from the recycle bin for 30 days.</html>");
        var alsoThere = new JCheckBox();
        var deletable = albums.stream().filter(Containing::mayDelete).toList();
        if (!deletable.isEmpty()) {
            content.add(plain("Contained in " + names(deletable) + ". The other members see "
                    + (single ? "it" : "them") + " there."));
            alsoThere.setText(deletable.size() == 1 ? "Also delete from this album" : "Also delete from these albums");
            alsoThere.setName("alsoDeleteFromAlbums");
            content.add(alsoThere);
        }
        var others = albums.stream().filter(album -> !album.mayDelete()).toList();
        if (!others.isEmpty())
            content.add(plain((single ? "It remains" : "They remain") + " in " + names(others)
                    + ", as you are not permitted to delete " + (single ? "it" : "them") + " there."));
        if (!confirm(content.toArray(), "Delete everywhere"))
            return;
        run(() -> {
            if (alsoThere.isSelected())
                deletable.forEach(album -> actions.device.photos.delete(PhotoCollection.album(library.profile(),
                        album.album().id()), album.photos()));
            actions.device.photos.delete(library, photos);
        });
    }

    private static String names(List<Containing> albums) {
        return (albums.size() == 1 ? "the album " : "the albums ") + albums.stream()
                .map(album -> "\"" + album.album().label() + "\"").collect(Collectors.joining(", "));
    }

    /** Names can come from other profiles. */
    static JLabel plain(String text) {
        var result = Theme.muted("");
        result.putClientProperty("html.disable", true);
        result.setText(text);
        return result;
    }

    /** @param others the number of selected photos which cannot be deleted */
    private void deleteFromAlbum(PhotoCollection album, List<PhotoHash> photos, int others) {
        if (photos.isEmpty()) {
            actions.reportRejection("Could not delete the photos",
                    "Only the member who added a photo, and those who can invite, can delete it.");
            return;
        }
        boolean single = photos.size() == 1;
        if (confirm(new Object[] { "<html><b>Delete " + photos(photos.size()) + " from the album?</b><br><br>"
                + (single ? "It disappears" : "They disappear") + " for all members, but not where somebody has saved "
                + (single ? "it" : "them") + ".<br>You can restore " + (single ? "it" : "them")
                + " from the recycle bin of the album for 30 days."
                + (others == 0 ? "" : "<br><br>" + photos(others) + (others == 1 ? " remains, as it was"
                        : " remain, as they were") + " added by somebody else.") + "</html>" }, "Delete from album"))
            run(() -> actions.device.photos.delete(album, photos));
    }

    private boolean confirm(Object[] content, String action) {
        Object[] options = { action, "Cancel" };
        return JOptionPane.showOptionDialog(actions.frame(), content, action, JOptionPane.DEFAULT_OPTION,
                JOptionPane.WARNING_MESSAGE, null, options, options[1]) == 0;
    }

    private void run(Runnable deletion) {
        Background.run(() -> {
            deletion.run();
            return null;
        }, ignored -> {
            // the page is refreshed by the change
        }, this::notDeleted);
    }

    // ------------------------------------------------------------------
    // Saving to the Library
    // ------------------------------------------------------------------

    /**
     * Copies photos of an album to the library.
     *
     * @param anyway    what the user can choose if some could not be saved, {@code null} if
     *                  nothing follows
     * @param completed what follows. Called if all photos are in the library, or if the user
     *                  chooses so. Can be {@code null}
     */
    void saveToLibrary(ProfileId profile, FullGuid album, List<PhotoHash> photos, String anyway, Runnable completed) {
        if (photos.isEmpty())
            return;
        var dialog = new ProgressDialog(actions.frame(), "Saving photos", "saveProgress", "0 of " + photos(photos.size()));
        Background.run(() -> actions.device.albums.saveToLibrary(profile, album, photos, new AddObserver() {
            @Override
            public void progress(int count, boolean waiting) {
                dialog.show(count + " of " + photos(photos.size()));
            }

            @Override
            public boolean isCancelled() {
                return dialog.isCancelled();
            }
        }), results -> {
            dialog.dispose();
            int saved = (int) results.stream().filter(result -> result == AddResult.ADDED || result == AddResult.PRESENT)
                    .count();
            int noSpace = (int) results.stream().filter(AddResult.NO_SPACE::equals).count();
            int unavailable = (int) results.stream().filter(AddResult.UNAVAILABLE::equals).count();
            int failed = results.size() - saved - noSpace - unavailable;
            if (failed + noSpace + unavailable > 0) {
                String text = "<html>" + photos(saved) + " saved."
                        + (noSpace == 0 ? "" : "<br>There is not enough space for " + photos(noSpace) + ".")
                        + (failed == 0 ? "" : "<br>" + photos(failed) + " could not be saved. Try again when a device "
                                + "of the member who added " + (failed == 1 ? "it" : "them") + " can be reached.")
                        + (unavailable == 0 ? "" : "<br>" + unavailable(unavailable)) + "</html>";
                Object[] options = anyway == null || dialog.isCancelled() ? new Object[] { "OK" }
                        : new Object[] { anyway, "Cancel" };
                int choice = JOptionPane.showOptionDialog(actions.frame(), text, "Saving photos",
                        JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options,
                        options[options.length - 1]);
                if (options.length > 1 && choice == 0)
                    completed.run();
            } else if (!dialog.isCancelled()) {
                actions.status("Saved " + photos(saved) + " to your photos");
                if (completed != null)
                    completed.run();
            }
        }, error -> {
            dialog.dispose();
            actions.reportError("Could not save the photos", error);
        });
        dialog.setVisible(true);
    }

    // ------------------------------------------------------------------
    // Saving
    // ------------------------------------------------------------------

    /** Nobody can supply the full files anymore. */
    private static String unavailable(int count) {
        return photos(count) + (count == 1 ? " is" : " are") + " not available anymore, as you do not share the "
                + "album anymore with the member who added " + (count == 1 ? "it" : "them") + ".";
    }

    /**
     * @param failed      the number of photos which could be available later
     * @param unavailable the number of those which are not available anymore
     */
    private record Saved(int count, int failed, int unavailable) {
    }

    /** Copies the full files to a directory. */
    void save(PhotoCollection collection, List<PhotoHash> photos) {
        if (photos.isEmpty())
            return;
        var chooser = new JFileChooser();
        chooser.setDialogTitle("Save " + photos(photos.size()));
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (chooser.showDialog(actions.frame(), "Save here") != JFileChooser.APPROVE_OPTION)
            return;
        var directory = chooser.getSelectedFile().toPath();
        var dialog = new ProgressDialog(actions.frame(), "Saving photos", "saveProgress", "0 of " + photos(photos.size()));
        Background.run(() -> {
            int saved = 0;
            int failed = 0;
            int unavailable = 0;
            for (var photo : photos) {
                if (dialog.isCancelled())
                    break;
                if (save(collection, photo, directory, dialog::isCancelled))
                    saved++;
                else if (!dialog.isCancelled()) {
                    if (actions.device.photos.canBeSupplied(collection, photo))
                        failed++;
                    else
                        unavailable++;
                }
                dialog.show(saved + failed + unavailable + " of " + photos(photos.size()));
            }
            return new Saved(saved, failed, unavailable);
        }, result -> {
            dialog.dispose();
            if (result.failed + result.unavailable > 0)
                JOptionPane.showMessageDialog(actions.frame(), "<html>" + photos(result.count) + " saved."
                        + (result.failed == 0 ? "" : "<br>" + photos(result.failed) + " could not be saved. Connect to "
                                + "another device which has " + (result.failed == 1 ? "it" : "them") + ", and try again.")
                        + (result.unavailable == 0 ? "" : "<br>" + unavailable(result.unavailable)) + "</html>",
                        "Saving photos",
                        JOptionPane.WARNING_MESSAGE);
        }, error -> {
            dialog.dispose();
            actions.reportError("Could not save the photos", error);
        });
        dialog.setVisible(true);
    }

    /** Returns whether the photo was available. */
    private boolean save(PhotoCollection collection, PhotoHash photo, Path directory, BooleanSupplier cancelled)
            throws IOException {
        var entry = actions.device.photos.get(collection, photo);
        if (entry == null)
            return false;
        Path target = null;
        boolean completed = false;
        try {
            target = create(directory, entry.fileName());
            try (OutputStream out = Files.newOutputStream(target, StandardOpenOption.WRITE)) {
                completed = actions.device.photos.export(collection, entry, out, observer(cancelled));
            }
            if (completed)
                Files.setLastModifiedTime(target, FileTime.fromMillis(entry.takenAt()));
            return completed;
        } finally {
            if (!completed && target != null)
                Files.deleteIfExists(target);
        }
    }

    /** The progress within a file is not shown. */
    static TransferObserver observer(BooleanSupplier isStopped) {
        return new TransferObserver() {
            @Override
            public boolean isStopped() {
                return isStopped.getAsBoolean();
            }

            @Override
            public void received(long bytes) {
                // not shown
            }
        };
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
