package com.github.ruediste.p2psync.photo;

import java.util.List;
import java.util.function.Consumer;

import javax.swing.DefaultListCellRenderer;
import javax.swing.JComboBox;
import javax.swing.JOptionPane;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.sharing.ReplaceCopyDialog;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/** Creates, changes and removes albums. */
final class AlbumActions {
    private final ProfileActions actions;
    private final PhotoActions photoActions;
    private final Consumer<FullGuid> opener;

    /** @param opener shows an album, or the overview for {@code null} */
    AlbumActions(ProfileActions actions, PhotoActions photoActions, Consumer<FullGuid> opener) {
        this.actions = actions;
        this.photoActions = photoActions;
        this.opener = opener;
    }

    /** An album photos can be added to. */
    private record Target(FullGuid id, String label) {
        @Override
        public String toString() {
            return label;
        }
    }

    /** Asks for the name. */
    void create(ProfileId profile, List<PhotoHash> photos) {
        var name = JOptionPane.showInputDialog(actions.frame(), "Name of the album", "New album",
                JOptionPane.PLAIN_MESSAGE);
        if (name == null)
            return;
        run("Could not create the album", () -> {
            var id = actions.device.albums.create(profile, name.strip());
            if (photos.isEmpty())
                opener.accept(id);
            else
                add(profile, id, name.strip(), photos, () -> opener.accept(id));
        });
    }

    /** Asks for the album. */
    void add(ProfileId profile, List<PhotoHash> photos) {
        Background.run(() -> actions.device.albums.list(profile).stream()
                .filter(info -> actions.device.photos.canAdd(PhotoCollection.album(profile, info.id())))
                .map(info -> new Target(info.id(), info.label())).toList(), targets -> {
                    if (targets.isEmpty())
                        create(profile, photos);
                    else
                        choose(profile, photos, targets);
                }, error -> actions.reportError("Could not add the photos", error));
    }

    private void choose(ProfileId profile, List<PhotoHash> photos, List<Target> targets) {
        var albums = new JComboBox<>(targets.toArray(Target[]::new));
        albums.setName("targetAlbum");
        // the name can come from another profile
        var renderer = new DefaultListCellRenderer();
        renderer.putClientProperty("html.disable", true);
        albums.setRenderer(renderer);
        Object[] options = { "Add", "New album …", "Cancel" };
        int choice = JOptionPane.showOptionDialog(actions.frame(), new Object[] {
                "Add " + PhotoActions.photos(photos.size()) + " to the album", albums,
                Theme.muted("The members see them, including the place where they were taken.") }, "Add to album",
                JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, options, options[0]);
        if (choice == 0 && albums.getSelectedItem() instanceof Target target)
            add(profile, target.id, target.label, photos, () -> {
                // the library remains visible
            });
        else if (choice == 1)
            create(profile, photos);
    }

    private void add(ProfileId profile, FullGuid album, String label, List<PhotoHash> photos, Runnable completed) {
        Background.run(() -> {
            actions.device.albums.addFromLibrary(profile, album, photos);
            return null;
        }, ignored -> {
            actions.status("Added " + PhotoActions.photos(photos.size()) + " to the album \"" + label + "\"");
            completed.run();
        }, error -> actions.reportError("Could not add the photos", error));
    }

    /** Accepts an invitation, like in the conversation. */
    void join(ProfileId profile, SharedUnitInvitation invite) {
        run("Could not join the album", () -> {
            var albums = actions.device.albums;
            if (albums.needsReplacementConfirmation(invite.folder())) {
                if (!ReplaceCopyDialog.confirm(actions.frame(), invite.type(), invite.safeLabel()))
                    return;
                albums.replaceCopy(invite.folder());
            }
            albums.accept(profile, invite);
            actions.status("Joining the album " + invite.safeLabel());
        });
    }

    void postpone(ProfileId profile, SharedUnitInvitation invite) {
        run("Could not change the invitation", () -> {
            actions.device.albums.postponeInvitation(profile, invite.folder());
            actions.status("You can join the album later in the conversation.");
        });
    }

    void rename(ProfileId profile, SharedUnitInfo album) {
        var name = JOptionPane.showInputDialog(actions.frame(), "Name of the album", "Rename album",
                JOptionPane.PLAIN_MESSAGE, null, null, album.label());
        if (name != null)
            run("Could not rename the album",
                    () -> actions.device.albums.setLabel(profile, album.id(), name.toString().strip()));
    }

    void setPreviews(FullGuid album, boolean inAdvance) {
        run("Could not change the setting", () -> actions.device.albums.setPreviewsInAdvance(album, inAdvance));
    }

    void replaceCopy(FullGuid album) {
        run("Could not replace the photos", () -> actions.device.albums.replaceCopy(album));
    }

    /** Asks whether the photos of others have to be saved first. */
    void remove(ProfileId profile, SharedUnitInfo album) {
        Background.run(() -> actions.device.albums.notInLibrary(profile, album.id()),
                notSaved -> remove(profile, album, notSaved),
                error -> actions.reportError("Could not remove the album", error));
    }

    private void remove(ProfileId profile, SharedUnitInfo album, List<PhotoHash> notSaved) {
        boolean save = !notSaved.isEmpty();
        Object[] options = save ? new Object[] { "Save photos and remove", "Remove album", "Cancel" }
                : new Object[] { "Remove album", "Cancel" };
        String text = "<html><b>" + Theme.escape("Remove the album \"" + album.label() + "\"?") + "</b><br><br>"
                + "It is removed from all your devices. "
                + (album.members() > 1 ? "The other members keep it, and you are not a member anymore."
                        : "Nobody else has it.")
                + "<br>" + (save ? "<b>" + PhotoActions.photos(notSaved.size()) + (notSaved.size() == 1 ? " is" : " are")
                        + " not in your own photos.</b>" : "All its photos remain in your own photos.")
                + "</html>";
        int choice = JOptionPane.showOptionDialog(actions.frame(), text, "Remove album", JOptionPane.DEFAULT_OPTION,
                JOptionPane.WARNING_MESSAGE, null, options, options[options.length - 1]);
        if (save && choice == 0)
            photoActions.saveToLibrary(profile, album.id(), notSaved, "Remove album anyway",
                    () -> removeNow(profile, album.id()));
        else if (choice == (save ? 1 : 0))
            removeNow(profile, album.id());
    }

    private void removeNow(ProfileId profile, FullGuid album) {
        run("Could not remove the album", () -> {
            actions.device.albums.remove(profile, album);
            opener.accept(null);
        });
    }

    /**
     * Asks before removing a member, and whether the photos only the devices of this member
     * have should be saved first.
     *
     * @param remove removes the member
     */
    void removeMember(ProfileId profile, FullGuid album, ProfileId member, String name, Runnable remove) {
        Background.run(() -> actions.device.albums.onlyFromMember(profile, album, member),
                photos -> removeMember(profile, album, name, photos, remove),
                error -> actions.reportError("Could not remove the member", error));
    }

    private void removeMember(ProfileId profile, FullGuid album, String name, List<PhotoHash> photos,
            Runnable remove) {
        boolean save = !photos.isEmpty();
        boolean single = photos.size() == 1;
        Object[] options = save ? new Object[] { "Save photos and remove", "Remove without saving", "Cancel" }
                : new Object[] { "Remove member", "Cancel" };
        String text = "<html><b>Remove " + Theme.escape(name) + " from the album?</b><br><br>"
                + "The photos already on the devices of this member remain there, but further changes<br>"
                + "are not exchanged anymore."
                + (save ? "<br><br><b>" + PhotoActions.photos(photos.size()) + (single ? " is" : " are")
                        + " only on the devices of this member.</b><br>Afterwards, only a small version of "
                        + (single ? "it" : "them") + " remains in the album. Save " + (single ? "it" : "them")
                        + " to your own photos to keep " + (single ? "it" : "them") + "." : "")
                + "</html>";
        int choice = JOptionPane.showOptionDialog(actions.frame(), text, "Remove member", JOptionPane.DEFAULT_OPTION,
                JOptionPane.WARNING_MESSAGE, null, options, options[options.length - 1]);
        if (save && choice == 0)
            photoActions.saveToLibrary(profile, album, photos, "Remove member anyway", remove);
        else if (choice == (save ? 1 : 0))
            remove.run();
    }

    private void run(String failure, Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException error) {
            actions.reportRejection(failure, error.getMessage());
        } catch (RuntimeException error) {
            actions.reportError(failure, error);
        }
    }
}
