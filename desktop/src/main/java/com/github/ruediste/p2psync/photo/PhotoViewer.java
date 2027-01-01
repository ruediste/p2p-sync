package com.github.ruediste.p2psync.photo;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Desktop;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.DateFormat;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.TimeZone;

import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JViewport;
import javax.swing.KeyStroke;
import javax.swing.Scrollable;
import javax.swing.border.EmptyBorder;

import com.github.ruediste.p2psync.profile.PersonNames;
import com.github.ruediste.p2psync.profile.PersonNames.Kind;
import com.github.ruediste.p2psync.profile.PersonNames.PersonName;
import com.github.ruediste.p2psync.photo.PhotoSource.MissingLibraryException;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;
import com.github.ruediste.p2psync.profile.ProfileActions;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows a photo in a window: first the thumbnail, then the display preview, and the full
 * file if the user wants to see its actual size.
 */
final class PhotoViewer extends JDialog {
    private static final long serialVersionUID = 1L;

    interface Opener {
        /** Opens a file using the application chosen by the user for its type. */
        void open(File file) throws IOException;
    }

    private static final Opener SYSTEM = file -> {
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN))
            throw new IOException("This computer does not support opening files");
        Desktop.getDesktop().open(file);
    };
    /** Replaced by tests. */
    static volatile Opener opener = SYSTEM;

    private final transient ProfileActions actions;
    private final transient PhotoCollection photos;
    /** Who added the photo to the album, {@code null} in the library. */
    private final transient PersonName addedBy;
    private final transient PhotoEntry photo;
    private final String description;
    private final Canvas canvas = new Canvas();
    private final JLabel status = Theme.muted("Loading the photo …");
    private final JButton size = Theme.secondaryButton("Actual size");
    private final JButton open = Theme.secondaryButton("Open");
    private transient BufferedImage image;
    private transient BufferedImage fullImage;
    private volatile boolean closed;

    PhotoViewer(ProfileActions actions, PhotoCollection photos, PhotoEntry photo, BufferedImage thumbnail) {
        super(actions.frame(), photo.name());
        this.actions = actions;
        this.photos = photos;
        this.photo = photo;
        addedBy = photos.isLibrary() ? null
                : actions.device.read(() -> new PersonNames(actions.device.profileSyncUnit(photos.profile()))
                        .get(photo.addedBy()));
        description = description(photo) + (addedBy == null ? ""
                : ", added by " + (addedBy.kind() == Kind.MYSELF ? "you" : addedBy.text()));
        image = thumbnail;
        setName("photoViewer");
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosed(WindowEvent event) {
                closed = true;
            }
        });
        var scroll = new JScrollPane(canvas);
        scroll.setBorder(null);
        scroll.setPreferredSize(new Dimension(900, 640));
        status.setName("photoViewerStatus");
        size.setName("photoViewerSize");
        size.setVisible(photo.duration() == 0);
        size.addActionListener(event -> changeSize());
        open.setName("photoViewerOpen");
        open.setToolTipText("Open a copy with another application");
        open.addActionListener(event -> open());
        JPanel buttons = Theme.row(8);
        buttons.add(size);
        buttons.add(open);
        JPanel bottom = new JPanel(new BorderLayout(12, 0));
        bottom.setOpaque(false);
        bottom.setBorder(new EmptyBorder(8, 12, 8, 12));
        bottom.add(status, BorderLayout.CENTER);
        bottom.add(buttons, BorderLayout.EAST);
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBackground(Theme.PAPER);
        panel.add(scroll, BorderLayout.CENTER);
        panel.add(bottom, BorderLayout.SOUTH);
        setContentPane(panel);
        getRootPane().registerKeyboardAction(event -> dispose(), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
        pack();
        setLocationRelativeTo(actions.frame());
        loadPreview();
    }

    private static String description(PhotoEntry photo) {
        var format = DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT);
        // the time at the place where it was taken
        if (photo.utcOffsetMinutes() != null)
            format.setTimeZone(TimeZone.getTimeZone(ZoneOffset.ofTotalSeconds(photo.utcOffsetMinutes() * 60)));
        return format.format(new Date(photo.takenAt())) + (photo.duration() > 0 ? ", video" : "");
    }

    private void showStatus(String problem) {
        status.setText("<html>" + Theme.escape(problem == null ? description : description + ". " + problem) + "</html>");
    }

    private String notAvailable(String action) {
        if (!actions.device.photos.canBeSupplied(photos, photo.id()))
            return "The full quality is not available anymore.";
        return addedBy == null || addedBy.kind() == Kind.MYSELF
                ? "Connect to another device with this photo to " + action + "."
                : "You can " + action + " once a device of " + addedBy.name() + " can be reached.";
    }

    private static String problem(Exception error) {
        return error instanceof MissingLibraryException missing
                ? "Install " + missing.library + " to see it in full quality."
                : error instanceof UnreadablePhotoException ? "The photo could not be decoded."
                        : error instanceof IOException ? error.getMessage() + "." : "The photo could not be loaded.";
    }

    // ------------------------------------------------------------------
    // Loading
    // ------------------------------------------------------------------

    private void loadPreview() {
        Background.run(() -> {
            var result = PhotosPage.decode(actions.device.photos.displayPreview(photos, photo));
            // finds out why it could not be created
            return result == null && actions.device.photos.isStoredHere(photo) ? loadFull() : result;
        }, result -> {
            if (result != null && canvas.fit)
                image = result;
            showStatus(result != null ? null
                    : notAvailable("see it in full quality"));
            canvas.repaint();
        }, error -> showStatus(problem(error)));
    }

    /** {@code null} if it is not available. */
    private BufferedImage loadFull() throws IOException, UnreadablePhotoException {
        return PhotosPage.decode(actions.device.photos.fullImage(photos, photo, PhotoActions.observer(() -> closed)));
    }

    private void changeSize() {
        if (!canvas.fit) {
            canvas.setFit(true, null);
            return;
        }
        if (fullImage != null) {
            canvas.setFit(false, null);
            return;
        }
        size.setEnabled(false);
        status.setText("Loading all details …");
        Background.run(this::loadFull, result -> {
            size.setEnabled(true);
            if (result == null) {
                showStatus(notAvailable("see its actual size"));
                return;
            }
            showStatus(null);
            fullImage = result;
            image = result;
            canvas.setFit(false, null);
        }, error -> {
            size.setEnabled(true);
            showStatus(problem(error));
        });
    }

    // ------------------------------------------------------------------
    // Other Applications
    // ------------------------------------------------------------------

    /** Copies the full file to a temporary one, which is deleted when the application ends. */
    private void open() {
        open.setEnabled(false);
        status.setText("Loading the file …");
        Background.run(() -> {
            var file = export();
            if (file != null)
                opener.open(file.toFile());
            return file != null;
        }, available -> {
            open.setEnabled(true);
            showStatus(available ? null : notAvailable("open it"));
        }, error -> {
            open.setEnabled(true);
            showStatus("It could not be opened: " + error.getMessage());
        });
    }

    private Path export() throws IOException {
        var directory = TemporaryDirectory.create(TemporaryDirectory.defaultParent());
        directory.toFile().deleteOnExit();
        // the name comes from another device. The file must not be started as a program
        String name = photo.fileName();
        String extension = "." + photo.format().extension;
        int dot = name.lastIndexOf('.');
        var file = PhotoActions.create(directory, name.endsWith(extension) ? name
                : (dot > 0 ? name.substring(0, dot) : "photo") + extension);
        file.toFile().deleteOnExit();
        boolean completed = false;
        try {
            try (var out = Files.newOutputStream(file)) {
                completed = actions.device.photos.export(photos, photo, out, PhotoActions.observer(() -> closed));
            }
            // changes would be lost
            file.toFile().setReadOnly();
            return completed ? file : null;
        } finally {
            if (!completed)
                TemporaryDirectory.delete(directory);
        }
    }

    // ------------------------------------------------------------------
    // Painting
    // ------------------------------------------------------------------

    /** Shows the image reduced to the size of the window, or in its actual size. */
    private final class Canvas extends JComponent implements Scrollable {
        private static final long serialVersionUID = 1L;
        private boolean fit = true;
        private transient Point dragStart;

        Canvas() {
            var mouse = new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent event) {
                    dragStart = event.getLocationOnScreen();
                }

                @Override
                public void mouseDragged(MouseEvent event) {
                    if (fit || dragStart == null || !(getParent() instanceof JViewport viewport))
                        return;
                    var current = event.getLocationOnScreen();
                    var visible = viewport.getViewRect();
                    visible.translate(dragStart.x - current.x, dragStart.y - current.y);
                    dragStart = current;
                    scrollRectToVisible(visible);
                }

                @Override
                public void mouseClicked(MouseEvent event) {
                    if (!size.isVisible() || !size.isEnabled())
                        return;
                    if (fit && fullImage != null)
                        setFit(false, event.getPoint());
                    else
                        changeSize();
                }
            };
            addMouseListener(mouse);
            addMouseMotionListener(mouse);
        }

        /** @param point which becomes the center, {@code null} for the center of the image */
        void setFit(boolean fit, Point point) {
            this.fit = fit;
            size.setText(fit ? "Actual size" : "Fit to window");
            setCursor(Cursor.getPredefinedCursor(fit ? Cursor.DEFAULT_CURSOR : Cursor.MOVE_CURSOR));
            var window = getParent().getSize();
            double x = point == null ? 0.5 : point.getX() / getWidth();
            double y = point == null ? 0.5 : point.getY() / getHeight();
            revalidate();
            repaint();
            if (fit)
                return;
            getParent().getParent().validate();
            scrollRectToVisible(new Rectangle((int) (x * image.getWidth()) - window.width / 2, (int) (y
                    * image.getHeight()) - window.height / 2, window.width, window.height));
        }

        @Override
        public Dimension getPreferredSize() {
            return fit || image == null ? new Dimension(1, 1) : new Dimension(image.getWidth(), image.getHeight());
        }

        @Override
        protected void paintComponent(Graphics graphics) {
            graphics.setColor(Color.BLACK);
            graphics.fillRect(0, 0, getWidth(), getHeight());
            if (image == null)
                return;
            if (fit)
                PhotosPage.paintImage(graphics, image, this, 0);
            else
                graphics.drawImage(image, (getWidth() - image.getWidth()) / 2, (getHeight() - image.getHeight()) / 2,
                        null);
        }

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) {
            return 40;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
            return 400;
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return fit || image != null && image.getWidth() < getParent().getWidth();
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return fit || image != null && image.getHeight() < getParent().getHeight();
        }
    }
}
