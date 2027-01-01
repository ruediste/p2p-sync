package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.Box;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.folder.ReplaceCopyDialog;
import com.github.ruediste.p2psync.folder.SharedFolderInfo;
import com.github.ruediste.p2psync.folder.SharedUnitType;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoOverviewService.Overview;
import com.github.ruediste.p2psync.photo.PhotoService.LibraryInfo;
import com.github.ruediste.p2psync.photo.PhotoService.State;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/** Shows the photos in the library or an album of the current profile. */
public final class PhotosPage extends Page {
    public static final String NAME = "photos";

    /**
     * What is read in the background.
     *
     * @param album    {@code null} if the library is shown
     * @param albums   all of them, by name
     * @param canAdd   whether photos can be added
     * @param overview {@code null} if the library is not available or not shown
     */
    private record Content(PhotoCollection collection, SharedFolderInfo album, List<SharedFolderInfo> albums,
            LibraryInfo info, List<PhotoStore.Position> photos, boolean canAdd, boolean previews, Overview overview) {
        ProfileId profile() {
            return collection.profile();
        }

        boolean isAvailable() {
            return album == null ? info.state() == State.AVAILABLE : album.state() == SharedFolderInfo.State.AVAILABLE;
        }
    }

    /** An entry in the list of the library and the albums. */
    private record Place(FullGuid album, String label) {
        @Override
        public String toString() {
            return label;
        }
    }

    private final ProfileActions actions;
    private final JLabel state = Theme.muted("");
    private final JButton replace = Theme.secondaryButton("Replace the photos");
    private final JLabel backup = Theme.muted("");
    private final JButton importFiles = Theme.secondaryButton("Add photos …");
    private final JComboBox<Month> months = new JComboBox<>();
    private final JComboBox<Place> places = new JComboBox<>();
    private final JButton newAlbum = Theme.secondaryButton("New album …");
    private final JButton members = Theme.secondaryButton("Share …");
    private final JButton rename = Theme.secondaryButton("Rename …");
    private final JButton removeAlbum = Theme.dangerButton("Remove album …");
    private final JCheckBox previews = new JCheckBox("Download previews in advance");
    private final JButton addToAlbum = Theme.secondaryButton("Add to album …");
    private final JButton saveToLibrary = Theme.secondaryButton("Save to my photos");
    private final AlbumActions albumActions;
    private final JButton save = Theme.secondaryButton("Save …");
    private final JButton delete = Theme.secondaryButton("Delete");
    private final JButton bin = Theme.secondaryButton("Recycle bin");
    private final PhotoActions photoActions;
    private final JButton settings = Theme.secondaryButton("Photo settings");
    private final PhotoList list = new PhotoList();
    private Content shown;
    /** The selected album, {@code null} for the library. */
    private FullGuid album;
    /** The profile {@link #album} was selected for. */
    private ProfileId albumProfile;
    private boolean updatingPlaces;
    private boolean updatingMonths;
    private boolean refreshing;
    private boolean refreshAgain;

    public PhotosPage(ProfileActions actions) {
        super(NAME, "Photos", "Your photos. They are the same on all your devices.",
                true);
        this.actions = actions;
        photoActions = new PhotoActions(actions);
        albumActions = new AlbumActions(actions, photoActions, this::openAlbum);
        places.setName("photoPlaces");
        places.setToolTipText("Show all photos or an album");
        places.setRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected,
                    boolean focused) {
                // the name can come from another profile
                putClientProperty("html.disable", true);
                return super.getListCellRendererComponent(list, value, index, isSelected, focused);
            }
        });
        places.addActionListener(event -> {
            if (!updatingPlaces && places.getSelectedItem() instanceof Place place && shown != null)
                openAlbum(place.album);
        });
        newAlbum.setName("newAlbum");
        newAlbum.addActionListener(event -> albumActions.create(shown.profile(), List.of()));
        members.setName("albumMembers");
        members.addActionListener(event -> new AlbumMembersDialog(actions, albumActions, shown.profile(), shown.album.id())
                .setVisible(true));
        rename.setName("renameAlbum");
        rename.addActionListener(event -> albumActions.rename(shown.profile(), shown.album));
        removeAlbum.setName("removeAlbum");
        removeAlbum.addActionListener(event -> albumActions.remove(shown.profile(), shown.album));
        previews.setName("albumPreviews");
        previews.setFont(Theme.BODY);
        previews.setOpaque(false);
        previews.addActionListener(event -> albumActions.setPreviews(shown.album.id(), previews.isSelected()));
        addToAlbum.setName("addToAlbum");
        addToAlbum.addActionListener(event -> albumActions.add(shown.profile(), selected()));
        saveToLibrary.setName("saveToLibrary");
        saveToLibrary.addActionListener(event -> photoActions.saveToLibrary(shown.profile(), shown.album.id(),
                selected(), null, null));
        state.setName("photosState");
        replace.setName("replacePhotos");
        replace.addActionListener(event -> replace());
        backup.setName("photosBackup");
        settings.setName("openPhotoSettings");
        settings.addActionListener(event -> {
            if (shown != null && shown.overview != null)
                new PhotoSettingsDialog(actions, shown.profile(), shown.overview).setVisible(true);
        });
        importFiles.setName("importPhotos");
        importFiles.addActionListener(event -> new PhotoImporter(actions).importFiles(shown.collection));
        months.setName("photoMonths");
        months.setToolTipText("Show the photos of a month");
        months.addActionListener(event -> {
            if (!updatingMonths && months.getSelectedItem() instanceof Month month)
                list.scrollToTop(month.index);
        });
        save.setName("savePhotos");
        save.addActionListener(event -> photoActions.save(shown.collection, selected()));
        delete.setName("deletePhotos");
        delete.addActionListener(event -> photoActions.delete(shown.collection, selected()));
        bin.setName("openRecycleBin");
        bin.addActionListener(event -> {
            if (shown != null)
                new RecycleBinDialog(actions, shown.collection).setVisible(true);
        });
        list.setName("photoList");
        list.addListSelectionListener(event -> updateButtons());
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "delete");
        list.getActionMap().put("delete", new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(java.awt.event.ActionEvent event) {
                if (delete.isEnabled())
                    delete.doClick();
            }
        });
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent event) {
                if (event.getClickCount() == 2)
                    open();
            }
        });
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "open");
        list.getActionMap().put("open", new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(java.awt.event.ActionEvent event) {
                open();
            }
        });
        JPanel top = Theme.column();
        JPanel albumButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        albumButtons.setOpaque(false);
        albumButtons.setBorder(new EmptyBorder(0, -8, 0, 0));
        albumButtons.add(places);
        albumButtons.add(newAlbum);
        albumButtons.add(members);
        albumButtons.add(rename);
        albumButtons.add(removeAlbum);
        top.add(left(albumButtons));
        top.add(Box.createVerticalStrut(8));
        top.add(left(state));
        top.add(left(previews));
        top.add(left(backup));
        top.add(left(replace));
        top.add(Box.createVerticalStrut(8));
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        buttons.setOpaque(false);
        buttons.setBorder(new EmptyBorder(0, -8, 0, 0));
        buttons.add(importFiles);
        buttons.add(months);
        buttons.add(addToAlbum);
        buttons.add(saveToLibrary);
        buttons.add(save);
        buttons.add(delete);
        buttons.add(bin);
        buttons.add(settings);
        top.add(left(buttons));
        top.add(Box.createVerticalStrut(8));
        JPanel panel = new JPanel(new BorderLayout());
        panel.setOpaque(false);
        panel.add(top, BorderLayout.NORTH);
        panel.add(Theme.scroll(list), BorderLayout.CENTER);
        content.add(left(panel));
        show(null);
    }

    // ------------------------------------------------------------------
    // Content
    // ------------------------------------------------------------------

    @Override
    public void refresh() {
        if (!isShowing() || actions.device.blockedBy() != null)
            return;
        if (refreshing) {
            refreshAgain = true;
            return;
        }
        var profile = actions.currentProfile();
        if (profile == null) {
            show(null);
            return;
        }
        refreshing = true;
        long start = System.nanoTime();
        if (!profile.equals(albumProfile))
            album = null;
        albumProfile = profile;
        var selected = album;
        Background.run(() -> read(profile, selected), result -> {
            // otherwise, another one is read next
            if (Objects.equals(selected, album) && profile.equals(actions.currentProfile()))
                show(result);
            refreshed(start);
        }, error -> refreshed(start)); // closed, or shown by the banner
    }

    /** The album can disappear, then the library is shown. */
    private Content read(ProfileId profile, FullGuid selected) {
        var photos = actions.device.photos;
        var albums = actions.device.albums.list(profile).stream()
                .sorted(Comparator.comparing(SharedFolderInfo::label, String.CASE_INSENSITIVE_ORDER)).toList();
        var info = albums.stream().filter(existing -> existing.id().equals(selected)).findFirst().orElse(null);
        var collection = new PhotoCollection(profile, info == null ? null : selected);
        return new Content(collection, info, albums, photos.info(profile), photos.timeline(collection),
                photos.canAdd(collection), info != null && actions.device.albums.isPreviewsInAdvance(selected),
                info == null ? actions.device.photoOverview.overview(profile) : null);
    }

    /** @param id {@code null} for the library */
    private void openAlbum(FullGuid id) {
        album = id;
        refresh();
    }

    private void refreshed(long start) {
        if (!refreshAgain) {
            refreshing = false;
            return;
        }
        // while a lot changes, reading must not use most of the time
        long millis = (System.nanoTime() - start) / 1_000_000;
        var timer = new Timer((int) Math.min(4 * millis, 60_000), event -> {
            refreshing = false;
            refreshAgain = false;
            refresh();
        });
        timer.setRepeats(false);
        timer.start();
    }

    private void show(Content current) {
        var previous = shown;
        shown = current;
        state.setText(current == null ? "" : text(current));
        var overview = current == null ? null : current.overview;
        backup.setText(overview == null ? "" : PhotoTexts.backup(overview));
        settings.setVisible(overview != null);
        boolean isAlbum = current != null && current.album != null;
        bin.setVisible(overview != null || isAlbum && current.canAdd);
        importFiles.setVisible(current != null && current.isAvailable() && current.canAdd);
        members.setVisible(isAlbum);
        rename.setVisible(isAlbum);
        removeAlbum.setVisible(isAlbum);
        previews.setVisible(isAlbum && current.isAvailable());
        newAlbum.setVisible(current != null);
        addToAlbum.setVisible(current != null && !isAlbum);
        saveToLibrary.setVisible(isAlbum);
        if (isAlbum) {
            members.setEnabled(current.isAvailable());
            members.setText(current.album.members() > 1 ? "Members (" + current.album.members() + ")" : "Share …");
            previews.setSelected(current.previews);
        }
        save.setVisible(current != null);
        delete.setVisible(current != null);
        replace.setVisible(isAlbum ? current.album.state() == SharedFolderInfo.State.REPLACEABLE
                : current != null && current.info.state() == State.REPLACEABLE);
        if (previous != null && current != null && previous.equals(current))
            return;
        if (current == null)
            list.clear();
        else
            list.show(current.collection, current.photos,
                    photo -> actions.device.photos.thumbnail(current.collection, photo),
                    overview == null ? Set.of() : overview.notBackedUp());
        updatePlaces();
        updateMonths();
        updateButtons();
    }

    private void updatePlaces() {
        var result = new ArrayList<Place>();
        result.add(new Place(null, "All photos"));
        if (shown != null)
            shown.albums.forEach(info -> result.add(new Place(info.id(), info.label())));
        updatingPlaces = true;
        places.setModel(new DefaultComboBoxModel<>(result.toArray(Place[]::new)));
        for (var place : result) {
            if (shown != null && Objects.equals(place.album, shown.collection.album()))
                places.setSelectedItem(place);
        }
        updatingPlaces = false;
        // the label of an album can be long
        places.setMaximumSize(places.getPreferredSize());
        places.setVisible(shown != null);
        revalidate();
    }

    /** @param index of its latest photo */
    private record Month(YearMonth month, int index) {
        @Override
        public String toString() {
            return month.format(DateTimeFormatter.ofPattern("MMMM yyyy"));
        }
    }

    private void updateMonths() {
        var result = new ArrayList<Month>();
        if (shown != null) {
            for (int i = 0; i < shown.photos.size(); i++) {
                var month = YearMonth.from(Instant.ofEpochMilli(shown.photos.get(i).time()).atZone(
                        ZoneId.systemDefault()));
                if (result.isEmpty() || !result.get(result.size() - 1).month.equals(month))
                    result.add(new Month(month, i));
            }
        }
        var selected = months.getSelectedItem() instanceof Month month ? month.month : null;
        updatingMonths = true;
        months.setModel(new DefaultComboBoxModel<>(result.toArray(Month[]::new)));
        result.stream().filter(month -> month.month.equals(selected)).findFirst().ifPresent(months::setSelectedItem);
        updatingMonths = false;
        months.setVisible(result.size() > 1);
    }

    private void updateButtons() {
        int count = list.getSelectedIndices().length;
        save.setEnabled(count > 0);
        delete.setEnabled(count > 0 && shown != null && shown.isAvailable() && shown.canAdd);
        addToAlbum.setEnabled(count > 0);
        saveToLibrary.setEnabled(count > 0 && shown != null && shown.info.state() == State.AVAILABLE);
    }

    private static String text(Content content) {
        int count = content.photos.size();
        if (content.album != null)
            return albumText(content.album.state(), count);
        return switch (content.info.state()) {
            case AVAILABLE -> count == 0 ? "There are no photos yet. Add some here, or on your phone."
                    : count == 1 ? "1 photo" : count + " photos";
            case JOINING -> "The photos are being downloaded from another device.";
            case LEAVING -> "The photos are being removed from this computer.";
            case EXCLUDED -> "This computer was removed from your photos, and joins again when it is connected "
                    + "to another device.";
            case REPLACEABLE -> "<html>This computer was removed from your photos. "
                    + onlyHere(content.info.onlyHere()) + "</html>";
        };
    }

    private static String albumText(SharedFolderInfo.State state, int count) {
        return switch (state) {
            case AVAILABLE -> count == 0 ? "There are no photos yet. Select some of your photos and add them to this album."
                    : count == 1 ? "1 photo" : count + " photos";
            case NOT_DOWNLOADED, JOINING -> "The album is being downloaded from another device.";
            case LEAVING -> "The album is being removed from this computer.";
            case EXCLUDED -> "You are not a member of this album anymore. You can still save what this computer has "
                    + "received.";
            case REPLACEABLE -> "<html>This computer was removed from the album, but can join again. The album on "
                    + "this computer contains changes no other device has received.</html>";
        };
    }

    private static String onlyHere(int count) {
        return count == 1 ? "1 photo is only on this computer." : count + " photos are only on this computer.";
    }

    private void replace() {
        var current = shown;
        if (current.album != null) {
            if (ReplaceCopyDialog.confirm(actions.frame(), SharedUnitType.ALBUM, current.album.label()))
                albumActions.replaceCopy(current.album.id());
            return;
        }
        Object[] options = { "Save photos …", "Replace the photos", "Cancel" };
        int choice = JOptionPane.showOptionDialog(actions.frame(),
                "<html><b>Replace the photos on this computer?</b><br><br>"
                + onlyHere(current.info.onlyHere()) + " <b>They are lost</b> when the current photos are "
                + "downloaded.</html>", "Replace the photos", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE,
                null, options, options[0]);
        if (choice == 0)
            photoActions.save(current.collection, actions.device.photos.onlyHere(current.profile()));
        if (choice != 1)
            return;
        try {
            actions.device.photos.replaceLibrary(current.profile());
        } catch (RuntimeException error) {
            actions.reportError("Could not replace the photos", error);
        }
        refresh();
    }

    // ------------------------------------------------------------------
    // Images
    // ------------------------------------------------------------------

    static BufferedImage decode(byte[] jpeg) {
        try {
            return jpeg == null ? null : ImageIO.read(new ByteArrayInputStream(jpeg));
        } catch (IOException e) {
            return null; // damaged
        }
    }

    private List<PhotoHash> selected() {
        return list.getSelectedValuesList().stream().map(PhotoStore.Position::original).toList();
    }

    private void open() {
        var photo = list.getSelectedValue();
        if (photo == null || shown == null)
            return;
        var entry = actions.device.photos.get(shown.collection, photo.original());
        if (entry != null)
            new PhotoViewer(actions, shown.collection, entry, list.loadedThumbnail(photo.original())).setVisible(true);
    }

    /** The largest centered image which fits. */
    static void paintImage(Graphics graphics, BufferedImage image, JComponent target, int margin) {
        int width = target.getWidth() - 2 * margin;
        int height = target.getHeight() - 2 * margin;
        double scale = Math.min((double) width / image.getWidth(), (double) height / image.getHeight());
        int imageWidth = Math.max(1, (int) (image.getWidth() * scale));
        int imageHeight = Math.max(1, (int) (image.getHeight() * scale));
        var copy = (java.awt.Graphics2D) graphics.create();
        copy.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        copy.drawImage(image, margin + (width - imageWidth) / 2, margin + (height - imageHeight) / 2, imageWidth,
                imageHeight, null);
        copy.dispose();
    }
}
