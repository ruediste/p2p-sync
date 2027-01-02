package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Graphics;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JToggleButton;
import javax.swing.KeyStroke;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import javax.swing.plaf.basic.BasicToggleButtonUI;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoAlbumService.Album;
import com.github.ruediste.p2psync.photo.PhotoAlbumService.OpenInvitation;
import com.github.ruediste.p2psync.photo.PhotoOverviewService.Overview;
import com.github.ruediste.p2psync.photo.PhotoService.LibraryInfo;
import com.github.ruediste.p2psync.photo.PhotoService.State;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.sharing.ReplaceCopyDialog;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.ChoiceList;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;
import com.github.ruediste.p2psync.ui.WrappingRow;

/** Shows the photos of the current profile, and the albums it takes part in. */
public final class PhotosPage extends Page {
    public static final String NAME = "photos";

    /** What is read in the background. */
    private sealed interface Content {
    }

    /** @param invitations those which are not answered yet */
    private record Albums(ProfileId profile, List<Album> albums, List<OpenInvitation> invitations)
            implements Content {
    }

    /**
     * The library or an album.
     *
     * @param album    {@code null} if the library is shown
     * @param canAdd   whether photos can be added
     * @param overview {@code null} if the library is not available or not shown
     */
    private record Photos(PhotoCollection collection, Album album, LibraryInfo info, PhotoTimeline timeline,
            boolean canAdd, boolean previews, Overview overview) implements Content {
        ProfileId profile() {
            return collection.profile();
        }

        boolean isAvailable() {
            return album == null ? info.state() == State.AVAILABLE
                    : album.info().state() == SharedUnitInfo.State.AVAILABLE;
        }
    }

    /**
     * What the user has chosen.
     *
     * @param albums whether it is the overview of the albums, or one of them
     * @param album  {@code null} for the overview and the library
     */
    private record View(boolean albums, FullGuid album) {
        static final View LIBRARY = new View(false, null);
        static final View OVERVIEW = new View(true, null);
    }

    private final ProfileActions actions;
    private final JToggleButton myPhotos = viewButton("My photos", View.LIBRARY);
    private final JToggleButton albums = viewButton("Albums", View.OVERVIEW);
    private final JButton back = Theme.ghostButton("← All albums");
    private final JLabel albumName = Theme.heading("");
    private final JPanel albumTitle = new WrappingRow(8, back, albumName);
    private final JLabel state = Theme.muted("");
    private final JButton replace = Theme.secondaryButton("Replace the photos");
    private final JLabel backup = Theme.muted("");
    private final JButton importFiles = Theme.secondaryButton("Add photos …");
    private final ChoiceList<Month> months = new ChoiceList<>(this::scrollTo);
    /** The index of the latest photo of each month. */
    private Map<Month, Integer> monthIndices = Map.of();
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
    private final JButton cancelSelection = Theme.secondaryButton("Cancel");
    private final JButton bin = Theme.secondaryButton("Recycle bin");
    private final PhotoActions photoActions;
    private final JButton settings = Theme.secondaryButton("Photo settings");
    private final PhotoList list = new PhotoList();
    private final JLabel selectionCount = Theme.subheading("");
    private final CardLayout buttonLayout = new CardLayout();
    /** As high as the higher one, so nothing moves when selecting photos, for example with a double click. */
    private final JPanel buttons = new JPanel(buttonLayout);
    private final AlbumOverview albumOverview;
    private final CardLayout viewLayout = new CardLayout();
    private final JPanel views = new JPanel(viewLayout);
    /** {@code null} if nothing could be read yet. */
    private Content latest;
    /** The {@link #latest} if it is the library or an album. Otherwise {@code null}. */
    private Photos shown;
    private View view = View.LIBRARY;
    /** The profile {@link #view} was chosen for. */
    private ProfileId viewProfile;
    /** Identifies what is being read, or waiting until it is read again. Otherwise {@code null}. */
    private transient Object reading;
    /** What was shown the last time in each view of the profile. */
    private final transient Map<View, Content> remembered = new HashMap<>();
    private boolean refreshAgain;

    public PhotosPage(ProfileActions actions) {
        super(NAME, "Photos", "“My photos” are your own photos, which are the same on all your devices. Photos others "
                + "have added to albums are only in “Albums”, until you save them to your photos.", true);
        this.actions = actions;
        photoActions = new PhotoActions(actions);
        albumActions = new AlbumActions(actions, photoActions, this::openAlbum);
        albumOverview = new AlbumOverview(actions, albumActions, this::openAlbum);
        myPhotos.setName("myPhotos");
        albums.setName("albums");
        var group = new ButtonGroup();
        group.add(myPhotos);
        group.add(albums);
        back.setName("backToAlbums");
        back.addActionListener(event -> open(View.OVERVIEW));
        albumName.setName("albumName");
        // the name can come from another profile
        albumName.putClientProperty("html.disable", true);
        newAlbum.setName("newAlbum");
        newAlbum.addActionListener(event -> albumActions.create(viewProfile, List.of()));
        members.setName("albumMembers");
        members.addActionListener(event -> new AlbumMembersDialog(actions, albumActions, shown.profile(),
                shown.album.info().id()).setVisible(true));
        rename.setName("renameAlbum");
        rename.addActionListener(event -> albumActions.rename(shown.profile(), shown.album.info()));
        removeAlbum.setName("removeAlbum");
        removeAlbum.addActionListener(event -> albumActions.remove(shown.profile(), shown.album.info()));
        previews.setName("albumPreviews");
        previews.setFont(Theme.BODY);
        previews.setOpaque(false);
        previews.addActionListener(event -> albumActions.setPreviews(shown.album.info().id(),
                previews.isSelected()));
        addToAlbum.setName("addToAlbum");
        addToAlbum.addActionListener(event -> albumActions.add(shown.profile(), selected()));
        saveToLibrary.setName("saveToLibrary");
        saveToLibrary.addActionListener(event -> photoActions.saveToLibrary(shown.profile(),
                shown.album.info().id(), selected(), null, null));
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
        list.addListSelectionListener(event -> {
            if (!event.getValueIsAdjusting())
                updateButtons();
        });
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "clearSelection");
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), "delete");
        list.getActionMap().put("delete", new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(java.awt.event.ActionEvent event) {
                if (delete.isVisible() && !list.isSelectionEmpty())
                    delete.doClick();
            }
        });
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent event) {
                if (event.getClickCount() == 2)
                    openPhoto();
            }
        });
        list.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "open");
        list.getActionMap().put("open", new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(java.awt.event.ActionEvent event) {
                openPhoto();
            }
        });
        list.getActionMap().put("clearSelection", new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(java.awt.event.ActionEvent event) {
                list.clearSelection();
            }
        });
        selectionCount.setName("photosSelected");
        cancelSelection.setName("cancelSelection");
        cancelSelection.addActionListener(event -> list.clearSelection());
        buttons.setOpaque(false);
        buttons.add(new WrappingRow(8, newAlbum, importFiles, months, members, rename, removeAlbum, bin, settings),
                "view");
        buttons.add(new WrappingRow(8, selectionCount, addToAlbum, saveToLibrary, save, delete, cancelSelection),
                "selection");
        JPanel top = Theme.column();
        top.add(left(new WrappingRow(0, myPhotos, albums)));
        top.add(Box.createVerticalStrut(8));
        top.add(left(albumTitle));
        top.add(left(state));
        top.add(left(previews));
        top.add(left(backup));
        top.add(left(replace));
        top.add(Box.createVerticalStrut(8));
        top.add(left(buttons));
        top.add(Box.createVerticalStrut(8));
        views.setOpaque(false);
        views.add(Theme.scroll(list), "photos");
        views.add(albumOverview, "albums");
        JPanel panel = new JPanel(new BorderLayout());
        panel.setOpaque(false);
        panel.add(top, BorderLayout.NORTH);
        panel.add(views, BorderLayout.CENTER);
        content.add(left(panel));
        show(null);
    }

    // ------------------------------------------------------------------
    // Content
    // ------------------------------------------------------------------

    @Override
    public void refresh() {
        if (!isShowing() || actions.device.haltedBy() != null)
            return;
        var profile = actions.currentProfile();
        if (profile == null) {
            show(null);
            return;
        }
        if (!profile.equals(viewProfile)) {
            view = view.albums ? View.OVERVIEW : View.LIBRARY;
            remembered.clear();
            reading = null;
        }
        viewProfile = profile;
        if (reading != null) {
            refreshAgain = true;
            return;
        }
        refreshAgain = false;
        var task = new Object();
        reading = task;
        long start = System.nanoTime();
        var chosen = view;
        Background.run(() -> read(profile, chosen), result -> {
            // otherwise, something else is shown or being read
            if (reading == task && profile.equals(actions.currentProfile()))
                show(result);
            refreshed(task, start);
        }, error -> refreshed(task, start)); // closed, or shown by the banner
    }

    /** An album can disappear, then the overview is shown. */
    private Content read(ProfileId profile, View view) {
        var photos = actions.device.photos;
        var service = actions.device.albums;
        var album = view.album == null ? null : service.album(profile, view.album);
        if (view.albums && album == null)
            return new Albums(profile, service.albums(profile), service.openInvitations(profile));
        var collection = new PhotoCollection(profile, view.album);
        return new Photos(collection, album, photos.info(profile), photos.months(collection),
                photos.canAdd(collection), album != null && service.isPreviewsInAdvance(view.album),
                album == null ? actions.device.photoOverview.overview(profile) : null);
    }

    /** @param id {@code null} for the overview */
    private void openAlbum(FullGuid id) {
        open(new View(true, id));
    }

    private void open(View chosen) {
        view = chosen;
        // with many photos, reading takes a while
        var content = remembered.get(chosen);
        if (content != null)
            show(content);
        // does not wait for what was shown before
        reading = null;
        refresh();
    }

    private JToggleButton viewButton(String text, View target) {
        var button = new JToggleButton(text) {
            private static final long serialVersionUID = 1L;

            @Override
            public void updateUI() {
                // the others paint a selected button with their own color
                setUI(new BasicToggleButtonUI());
            }
        };
        button.setFont(Theme.SUBHEADING);
        button.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Theme.LINE),
                new EmptyBorder(7, 16, 7, 16)));
        button.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        button.addChangeListener(event -> {
            button.setBackground(button.isSelected() ? Theme.GREEN : Theme.CARD);
            button.setForeground(button.isSelected() ? Color.WHITE : Theme.INK);
        });
        button.setBackground(Theme.CARD);
        button.addActionListener(event -> open(target));
        return button;
    }

    private void refreshed(Object task, long start) {
        if (reading != task)
            return;
        if (!refreshAgain) {
            reading = null;
            return;
        }
        // while a lot changes, reading must not use most of the time
        long millis = (System.nanoTime() - start) / 1_000_000;
        var timer = new Timer((int) Math.min(4 * millis, 60_000), event -> {
            if (reading == task) {
                reading = null;
                refresh();
            }
        });
        timer.setRepeats(false);
        timer.start();
    }

    private void show(Content current) {
        boolean unchanged = current != null && current.equals(latest);
        latest = current;
        shown = current instanceof Photos photos ? photos : null;
        if (current instanceof Albums)
            view = View.OVERVIEW;
        if (current != null)
            remembered.put(view, current);
        (view.albums ? albums : myPhotos).setSelected(true);
        var overview = shown == null ? null : shown.overview;
        boolean isAlbum = shown != null && shown.album != null;
        var info = isAlbum ? shown.album.info() : null;
        state.setText(current == null ? "" : Theme.html(text(current)));
        backup.setText(overview == null ? "" : Theme.html(PhotoTexts.backup(overview)));
        albumTitle.setVisible(isAlbum);
        newAlbum.setVisible(current instanceof Albums);
        settings.setVisible(overview != null);
        bin.setVisible(overview != null || isAlbum && shown.canAdd);
        importFiles.setVisible(shown != null && shown.isAvailable() && shown.canAdd);
        members.setVisible(isAlbum);
        rename.setVisible(isAlbum);
        removeAlbum.setVisible(isAlbum);
        previews.setVisible(isAlbum && shown.isAvailable());
        if (isAlbum) {
            albumName.setText(info.label());
            members.setEnabled(shown.isAvailable());
            members.setText(info.members() > 1 ? "Members (" + info.members() + ")" : "Share …");
            previews.setSelected(shown.previews);
        }
        replace.setVisible(isAlbum ? info.state() == SharedUnitInfo.State.REPLACEABLE
                : shown != null && shown.info.state() == State.REPLACEABLE);
        addToAlbum.setVisible(shown != null && !isAlbum);
        saveToLibrary.setVisible(isAlbum && shown.info.state() == State.AVAILABLE);
        delete.setVisible(shown != null && shown.isAvailable() && shown.canAdd);
        if (unchanged)
            return;
        viewLayout.show(views, current instanceof Albums ? "albums" : "photos");
        if (current instanceof Albums overviewContent)
            // the library remains as it is, so it is at the same place afterwards
            albumOverview.show(overviewContent.profile, overviewContent.albums, overviewContent.invitations);
        else if (shown == null)
            list.clear();
        else {
            var collection = shown.collection;
            list.show(collection, shown.timeline, photo -> actions.device.photos.thumbnail(collection, photo),
                    overview == null ? Set.of() : overview.notBackedUp());
        }
        updateMonths();
        updateButtons();
    }

    /** An entry in the list of the months. */
    private record Month(YearMonth month) {
        @Override
        public String toString() {
            return PhotoTexts.month(month);
        }
    }

    private void updateMonths() {
        var result = new LinkedHashMap<Month, Integer>();
        if (shown != null)
            shown.timeline.months().forEach(month -> result.put(new Month(month.month()), month.start()));
        monthIndices = result;
        months.update(List.copyOf(result.keySet()), months.selected());
        months.setVisible(result.size() > 1);
    }

    private void scrollTo(Month month) {
        // its photos can have been deleted while the list was open
        var index = monthIndices.get(month);
        if (index != null)
            list.scrollToTop(index);
    }

    private void updateButtons() {
        int count = shown == null ? 0 : list.getSelectionModel().getSelectedItemsCount();
        selectionCount.setText(PhotoTexts.photos(count) + " selected");
        buttonLayout.show(buttons, count > 0 ? "selection" : "view");
    }

    private static String text(Content content) {
        return switch (content) {
            case Albums albums -> albums.albums.isEmpty()
                    ? "There are no albums yet. Create one to share some of your photos."
                    : albums.albums.size() == 1 ? "1 album" : albums.albums.size() + " albums";
            case Photos photos when photos.album != null -> albumText(photos.album);
            case Photos photos -> libraryText(photos.info, photos.timeline.photos().size());
        };
    }

    private static String libraryText(LibraryInfo info, int count) {
        return switch (info.state()) {
            case AVAILABLE -> count == 0 ? "There are no photos yet. Add some here, or on your phone."
                    : PhotoTexts.photos(count);
            case JOINING -> "The photos are being downloaded from another device.";
            case LEAVING -> "The photos are being removed from this computer.";
            case EXCLUDED -> "This computer was removed from your photos, and joins again when it is connected "
                    + "to another device.";
            case REPLACEABLE -> "This computer was removed from your photos. " + onlyHere(info.onlyHere());
        };
    }

    private static String albumText(Album album) {
        String problem = PhotoTexts.albumProblem(album.info().state());
        return problem != null ? problem
                : album.photos() == 0
                        ? "There are no photos yet. Select some of your photos and add them to this album."
                        : PhotoTexts.album(album);
    }

    private static String onlyHere(int count) {
        return count == 1 ? "1 photo is only on this computer." : count + " photos are only on this computer.";
    }

    private void replace() {
        var current = shown;
        if (current.album != null) {
            if (ReplaceCopyDialog.confirm(actions.frame(), SharedUnitType.ALBUM, current.album.info().label()))
                albumActions.replaceCopy(current.album.info().id());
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

    private void openPhoto() {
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
