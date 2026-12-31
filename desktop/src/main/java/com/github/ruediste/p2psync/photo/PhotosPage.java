package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.AbstractListModel;
import javax.swing.Box;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoService.LibraryInfo;
import com.github.ruediste.p2psync.photo.PhotoService.State;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Page;
import com.github.ruediste.p2psync.ui.Theme;

/** Shows the photos in the library of the current profile. */
public final class PhotosPage extends Page {
    public static final String NAME = "photos";

    private static final int CELL_PIXELS = 168;
    private static final int MAX_CACHED_THUMBNAILS = 500;

    /** What is read in the background. */
    private record Content(ProfileId profile, LibraryInfo info, List<PhotoStore.Position> photos) {
    }

    private static final class PhotoListModel extends AbstractListModel<PhotoStore.Position> {
        private static final long serialVersionUID = 1L;
        private transient List<PhotoStore.Position> photos = List.of();

        void set(List<PhotoStore.Position> photos) {
            int previous = this.photos.size();
            this.photos = photos;
            if (previous > 0)
                fireIntervalRemoved(this, 0, previous - 1);
            if (!photos.isEmpty())
                fireIntervalAdded(this, 0, photos.size() - 1);
        }

        @Override
        public int getSize() {
            return photos.size();
        }

        @Override
        public PhotoStore.Position getElementAt(int index) {
            return photos.get(index);
        }
    }

    private final ProfileActions actions;
    private final JLabel state = Theme.muted("");
    private final JButton replace = Theme.secondaryButton("Replace photos");
    private final PhotoListModel model = new PhotoListModel();
    private final JList<PhotoStore.Position> list = new JList<>(model) {
        private static final long serialVersionUID = 1L;

        /** The list is scrolled, not the page. */
        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return new Dimension(3 * CELL_PIXELS, CELL_PIXELS);
        }
    };
    private final Map<PhotoHash, BufferedImage> thumbnails = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<PhotoHash, BufferedImage> eldest) {
            return size() > MAX_CACHED_THUMBNAILS;
        }
    };
    private final Set<PhotoHash> loading = new HashSet<>();
    private Content shown;
    private boolean refreshing;
    private boolean refreshAgain;

    public PhotosPage(ProfileActions actions) {
        super(NAME, "Photos", "The photos of the current profile. They are the same on all devices of the profile.",
                true);
        this.actions = actions;
        state.setName("photosState");
        replace.setName("replacePhotos");
        replace.addActionListener(event -> replace());
        list.setName("photoList");
        list.setLayoutOrientation(JList.HORIZONTAL_WRAP);
        list.setVisibleRowCount(-1);
        list.setFixedCellWidth(CELL_PIXELS);
        list.setFixedCellHeight(CELL_PIXELS);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setBackground(Theme.PAPER);
        list.setCellRenderer(new ThumbnailRenderer());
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
        top.add(left(replace));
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
        var photos = actions.device.photos;
        Background.run(() -> new Content(profile, photos.info(profile), photos.timeline(profile)), result -> {
            show(result);
            refreshed();
        }, error -> refreshed()); // closed, or shown by the banner
    }

    private void refreshed() {
        refreshing = false;
        if (refreshAgain) {
            refreshAgain = false;
            refresh();
        }
    }

    private void show(Content current) {
        var previous = shown;
        shown = current;
        state.setText(current == null ? "" : text(current));
        replace.setVisible(current != null && current.info.state() == State.REPLACEABLE);
        if (previous != null && current != null && previous.equals(current))
            return;
        if (previous == null || current == null || !previous.profile.equals(current.profile))
            thumbnails.clear();
        var selected = list.getSelectedValue();
        model.set(current == null ? List.of() : current.photos);
        if (selected != null && current != null)
            list.setSelectedIndex(current.photos.indexOf(selected));
    }

    private static String text(Content content) {
        int count = content.photos.size();
        return switch (content.info.state()) {
            case AVAILABLE -> count == 0 ? "There are no photos yet. Add some on your phone."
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
        Object[] options = { "Replace photos", "Cancel" };
        if (JOptionPane.showOptionDialog(actions.frame(), "<html><b>Replace the photos on this device?</b><br><br>"
                + onlyHere(current.info.onlyHere()) + " <b>They are lost</b> when the current photos are "
                + "downloaded.</html>", "Replace photos", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE,
                null, options, options[1]) != 0)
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

    /** {@code null} while it is being loaded. */
    private BufferedImage thumbnail(PhotoHash photo) {
        var image = thumbnails.get(photo);
        if (image == null && shown != null && loading.add(photo)) {
            var profile = shown.profile;
            Background.run(() -> decode(actions.device.photos.thumbnail(profile, photo)), result -> {
                loading.remove(photo);
                if (result != null && shown != null && shown.profile.equals(profile)) {
                    thumbnails.put(photo, result);
                    list.repaint();
                }
            }, error -> loading.remove(photo));
        }
        return image;
    }

    private void open() {
        var photo = list.getSelectedValue();
        if (photo == null || shown == null)
            return;
        var entry = actions.device.photos.get(shown.profile, photo.original());
        if (entry != null)
            new PhotoViewer(actions, shown.profile, entry, thumbnails.get(photo.original())).setVisible(true);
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

    private final class ThumbnailRenderer extends JComponent implements ListCellRenderer<PhotoStore.Position> {
        private static final long serialVersionUID = 1L;
        private transient PhotoHash photo;
        private boolean selected;

        ThumbnailRenderer() {
            setPreferredSize(new Dimension(CELL_PIXELS, CELL_PIXELS));
        }

        @Override
        public Component getListCellRendererComponent(JList<? extends PhotoStore.Position> list,
                PhotoStore.Position value, int index, boolean isSelected, boolean cellHasFocus) {
            photo = value.original();
            selected = isSelected;
            getAccessibleContext().setAccessibleName("Photo of "
                    + DateFormat.getDateTimeInstance().format(new Date(value.time())));
            return this;
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            // the list also asks for cells which are not visible
            var image = thumbnail(photo);
            graphics.setColor(selected ? Theme.GREEN : Theme.PAPER);
            graphics.fillRect(0, 0, getWidth(), getHeight());
            if (image == null) {
                graphics.setColor(Theme.LINE);
                graphics.fillRect(4, 4, getWidth() - 8, getHeight() - 8);
            } else
                paintImage(graphics, image, this, 4);
        }

        @Override
        public javax.accessibility.AccessibleContext getAccessibleContext() {
            if (accessibleContext == null)
                accessibleContext = new AccessibleJComponent() {
                    private static final long serialVersionUID = 1L;
                };
            return accessibleContext;
        }
    }
}
