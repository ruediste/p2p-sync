package com.github.ruediste.p2psync.photo;

import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;

import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.JComponent;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;

import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.ComparedPhoto;
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.Version;
import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows the same part of two versions of a photo, either side by side or in place of each
 * other. Each pixel of the photo is shown by one or several pixels of the screen, without
 * smoothing. Only the visible part is decoded, and both versions appear at the same time, so
 * the time needed for loading does not reveal anything in a blind test.
 */
final class ComparisonCanvas extends JComponent {
    private static final long serialVersionUID = 1L;
    private static final int GAP = 4;

    /** @param labels for the first and the second version */
    record Content(ComparedPhoto photo, Version reduced, boolean originalFirst, String firstLabel, String secondLabel) {
        private Path file(boolean second) {
            return second == originalFirst ? reduced.file() : photo.file();
        }
    }

    /** The decoded part of both versions. The position is the one in the photo as it is shown. */
    private record Loaded(Path original, Path reduced, PhotoTile part, BufferedImage originalImage, BufferedImage reducedImage) {
        boolean belongsTo(Content content) {
            return original.equals(content.photo.file()) && reduced.equals(content.reduced.file());
        }
    }

    private transient Content content;
    private transient Loaded loaded;
    private transient PhotoPosition position = new PhotoPosition(0, 0, 1);
    private boolean sideBySide;
    private boolean swapped;
    private boolean isLoading;
    private String problem;
    /** Pixels of the screen for each one of the user interface. */
    private double screenScale = 1;

    ComparisonCanvas() {
        setPreferredSize(new Dimension(900, 520));
        setFocusable(true);
        setCursor(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR));
        var mouse = new MouseAdapter() {
            private Point last;

            @Override
            public void mousePressed(MouseEvent event) {
                requestFocusInWindow();
                last = event.getPoint();
            }

            @Override
            public void mouseDragged(MouseEvent event) {
                if (last == null)
                    return;
                move((event.getX() - last.x) * screenScale, (event.getY() - last.y) * screenScale);
                last = event.getPoint();
            }

            @Override
            public void mouseClicked(MouseEvent event) {
                swap();
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "swap");
        getActionMap().put("swap", new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(ActionEvent event) {
                swap();
            }
        });
    }

    /**
     * Starts with the first version.
     *
     * @param content      {@code null} if there is nothing to compare
     * @param keepPosition whether another version of the same photo is shown
     */
    void show(Content content, boolean keepPosition) {
        this.content = content;
        problem = null;
        swapped = false;
        if (content != null && !keepPosition)
            position = PhotoPosition.of(content.reduced.worst(), position.zoom());
        setToolTipText(null);
        repaint();
    }

    void setZoom(int zoom) {
        position = position.withZoom(zoom);
        repaint();
    }

    int zoom() {
        return position.zoom();
    }

    void setSideBySide(boolean sideBySide) {
        this.sideBySide = sideBySide;
        swapped = false;
        repaint();
    }

    void swap() {
        if (!sideBySide && content != null) {
            swapped = !swapped;
            repaint();
        }
    }

    /** For tests: whether the second version is shown in place of the first one. */
    boolean isSwapped() {
        return swapped;
    }

    /** For tests: whether the visible part has been decoded. */
    boolean isReady() {
        return content != null && loaded != null && loaded.belongsTo(content) && loaded.part.contains(visible(false));
    }

    PhotoPosition position() {
        return position;
    }

    private void move(double dx, double dy) {
        if (content == null)
            return;
        position = limited(position.dragged(dx, dy));
        repaint();
    }

    private int viewWidth() {
        return Math.max(1, (int) ((sideBySide ? (getWidth() - GAP) / 2 : getWidth()) * screenScale));
    }

    private int viewHeight() {
        return Math.max(1, (int) (getHeight() * screenScale));
    }

    private PhotoPosition limited(PhotoPosition position) {
        return position.within(viewWidth(), viewHeight(), content.photo.shownWidth(), content.photo.shownHeight());
    }

    private PhotoTile visible(boolean margin) {
        return position.visible(viewWidth(), viewHeight(), content.photo.shownWidth(), content.photo.shownHeight(), margin);
    }

    // ------------------------------------------------------------------
    // Loading
    // ------------------------------------------------------------------

    /** Only one part is decoded at a time. Once it is there, the next one is loaded if necessary. */
    private void load() {
        if (isLoading || problem != null || isReady())
            return;
        isLoading = true;
        var wanted = content;
        var part = visible(true);
        var previous = loaded;
        Background.run(() -> {
            var original = previous != null && previous.original.equals(wanted.photo.file()) && previous.part.equals(part)
                    ? previous.originalImage
                    : decode(wanted.photo.file(), wanted.photo, part);
            return new Loaded(wanted.photo.file(), wanted.reduced.file(), part, original,
                    decode(wanted.reduced.file(), wanted.photo, part));
        }, result -> {
            isLoading = false;
            loaded = result;
            repaint();
        }, error -> {
            isLoading = false;
            // the files are deleted when closing the window
            problem = "The photo could not be shown.";
            repaint();
        });
    }

    /** @param part as it is shown, like the result */
    static BufferedImage decode(Path file, ComparedPhoto photo, PhotoTile part) throws IOException {
        var stored = PhotoOrientation.toStored(part, photo.orientation(), photo.width(), photo.height());
        var reader = ImageIO.getImageReadersByFormatName("jpeg").next();
        try (var input = ImageIO.createImageInputStream(file.toFile())) {
            reader.setInput(input, true, true);
            var parameters = reader.getDefaultReadParam();
            parameters.setSourceRegion(new Rectangle(stored.x(), stored.y(), stored.width(), stored.height()));
            return Images.transform(reader.read(0, parameters), photo.orientation(), PhotoSource.ALL_PIXELS);
        } finally {
            reader.dispose();
        }
    }

    // ------------------------------------------------------------------
    // Painting
    // ------------------------------------------------------------------

    @Override
    protected void paintComponent(Graphics graphics) {
        var copy = (Graphics2D) graphics.create();
        copy.setColor(Color.BLACK);
        copy.fillRect(0, 0, getWidth(), getHeight());
        screenScale = copy.getTransform().getScaleX();
        if (content != null) {
            position = limited(position);
            load();
            if (sideBySide) {
                int width = (getWidth() - GAP) / 2;
                paintVersion(copy, 0, width, false);
                paintVersion(copy, width + GAP, width, true);
            } else
                paintVersion(copy, 0, getWidth(), swapped);
        }
        copy.dispose();
    }

    private void paintVersion(Graphics2D graphics, int x, int width, boolean second) {
        var view = (Graphics2D) graphics.create(x, 0, width, getHeight());
        view.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        if (loaded != null && loaded.belongsTo(content)) {
            var pixels = (Graphics2D) view.create();
            pixels.scale(1 / screenScale, 1 / screenScale);
            pixels.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            var image = content.file(second).equals(loaded.original) ? loaded.originalImage : loaded.reducedImage;
            int zoom = position.zoom();
            pixels.drawImage(image, position.left(viewWidth()) + loaded.part.x() * zoom,
                    position.top(viewHeight()) + loaded.part.y() * zoom, image.getWidth() * zoom, image.getHeight() * zoom,
                    null);
            pixels.dispose();
        } else
            label(view, problem != null ? problem : "Loading …", width / 2, getHeight() / 2, true);
        label(view, second ? content.secondLabel : content.firstLabel, 12, 12, false);
        view.dispose();
    }

    private static void label(Graphics2D graphics, String text, int x, int y, boolean center) {
        graphics.setFont(Theme.SUBHEADING);
        var metrics = graphics.getFontMetrics();
        int width = SwingUtilities.computeStringWidth(metrics, text);
        int left = center ? x - width / 2 : x;
        graphics.setColor(new Color(0, 0, 0, 170));
        graphics.fillRect(left - 6, y - 4, width + 12, metrics.getHeight() + 8);
        graphics.setColor(Color.WHITE);
        graphics.drawString(text, left, y + metrics.getAscent());
    }
}
