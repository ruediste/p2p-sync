package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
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
import java.util.List;
import java.util.Set;

import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.Box;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoOverviewService.Overview;
import com.github.ruediste.p2psync.photo.PhotoService.LibraryInfo;
import com.github.ruediste.p2psync.photo.PhotoService.State;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/** Shows the photos in the library of the current profile. */
public final class PhotosPage extends Page {
    public static final String NAME = "photos";

    /**
     * What is read in the background.
     *
     * @param overview {@code null} if the library is not available
     */
    private record Content(ProfileId profile, LibraryInfo info, List<PhotoStore.Position> photos, Overview overview) {
    }

    private final ProfileActions actions;
    private final JLabel state = Theme.muted("");
    private final JButton replace = Theme.secondaryButton("Replace photos");
    private final JLabel backup = Theme.muted("");
    private final JButton importFiles = Theme.secondaryButton("Import …");
    private final JComboBox<Month> months = new JComboBox<>();
    private final JButton save = Theme.secondaryButton("Save …");
    private final JButton delete = Theme.secondaryButton("Delete");
    private final JButton bin = Theme.secondaryButton("Recycle bin");
    private final PhotoActions photoActions;
    private final JButton settings = Theme.secondaryButton("Photo settings");
    private final PhotoList list = new PhotoList();
    private Content shown;
    private boolean updatingMonths;
    private boolean refreshing;
    private boolean refreshAgain;

    public PhotosPage(ProfileActions actions) {
        super(NAME, "Photos", "The photos of the current profile. They are the same on all devices of the profile.",
                true);
        this.actions = actions;
        photoActions = new PhotoActions(actions);
        state.setName("photosState");
        replace.setName("replacePhotos");
        replace.addActionListener(event -> replace());
        backup.setName("photosBackup");
        settings.setName("openPhotoSettings");
        settings.addActionListener(event -> {
            if (shown != null && shown.overview != null)
                new PhotoSettingsDialog(actions, shown.profile, shown.overview).setVisible(true);
        });
        importFiles.setName("importPhotos");
        importFiles.addActionListener(event -> new PhotoImporter(actions).importFiles(shown.profile));
        months.setName("photoMonths");
        months.setToolTipText("Show the photos of a month");
        months.addActionListener(event -> {
            if (!updatingMonths && months.getSelectedItem() instanceof Month month)
                list.scrollToTop(month.index);
        });
        save.setName("savePhotos");
        save.addActionListener(event -> photoActions.save(shown.profile, selected()));
        delete.setName("deletePhotos");
        delete.addActionListener(event -> photoActions.delete(shown.profile, selected()));
        bin.setName("openRecycleBin");
        bin.addActionListener(event -> {
            if (shown != null)
                new RecycleBinDialog(actions, shown.profile).setVisible(true);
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
        top.add(left(state));
        top.add(left(backup));
        top.add(left(replace));
        top.add(Box.createVerticalStrut(8));
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        buttons.setOpaque(false);
        buttons.setBorder(new EmptyBorder(0, -8, 0, 0));
        buttons.add(importFiles);
        buttons.add(months);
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
        var photos = actions.device.photos;
        Background.run(() -> new Content(profile, photos.info(profile), photos.timeline(profile),
                actions.device.photoOverview.overview(profile)), result -> {
            show(result);
            refreshed(start);
        }, error -> refreshed(start)); // closed, or shown by the banner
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
        bin.setVisible(overview != null);
        importFiles.setVisible(current != null && current.info.state() == State.AVAILABLE);
        save.setVisible(current != null);
        delete.setVisible(current != null);
        replace.setVisible(current != null && current.info.state() == State.REPLACEABLE);
        if (previous != null && current != null && previous.equals(current))
            return;
        if (current == null)
            list.clear();
        else
            list.show(current.profile, current.photos, photo -> actions.device.photos.thumbnail(current.profile, photo),
                    overview == null ? Set.of() : overview.notBackedUp());
        updateMonths();
        updateButtons();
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
        delete.setEnabled(count > 0 && shown != null && shown.info.state() == State.AVAILABLE);
    }

    private static String text(Content content) {
        int count = content.photos.size();
        return switch (content.info.state()) {
            case AVAILABLE -> count == 0 ? "There are no photos yet. Import some, or add them on your phone."
                    : count == 1 ? "1 photo" : count + " photos";
            case JOINING -> "The photos are being downloaded from another device.";
            case LEAVING -> "The photos are being removed from this device.";
            case EXCLUDED -> "This device was removed from the photo library, and joins it again when it is connected "
                    + "to another device.";
            case REPLACEABLE -> "<html>This device was removed from the photo library. "
                    + onlyHere(content.info.onlyHere()) + "</html>";
        };
    }

    private static String onlyHere(int count) {
        return count == 1 ? "1 photo is only on this device." : count + " photos are only on this device.";
    }

    private void replace() {
        var current = shown;
        Object[] options = { "Save photos …", "Replace photos", "Cancel" };
        int choice = JOptionPane.showOptionDialog(actions.frame(), "<html><b>Replace the photos on this device?</b><br><br>"
                + onlyHere(current.info.onlyHere()) + " <b>They are lost</b> when the current photos are "
                + "downloaded.</html>", "Replace photos", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE,
                null, options, options[0]);
        if (choice == 0)
            photoActions.save(current.profile, actions.device.photos.onlyHere(current.profile));
        if (choice != 1)
            return;
        try {
            actions.device.photos.replaceLibrary(current.profile);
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
        var entry = actions.device.photos.get(shown.profile, photo.original());
        if (entry != null)
            new PhotoViewer(actions, shown.profile, entry, list.loadedThumbnail(photo.original())).setVisible(true);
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
