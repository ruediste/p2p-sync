package com.github.ruediste.p2psync.photo;

import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Point;
import java.awt.image.BufferedImage;
import java.text.DateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import javax.swing.AbstractListModel;
import javax.swing.DefaultListSelectionModel;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JViewport;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;

import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/** Shows the thumbnails of photos. They are loaded when they become visible. */
final class PhotoList extends JList<PhotoStore.Position> {
    private static final long serialVersionUID = 1L;
    private static final int CELL_PIXELS = 168;
    private static final int MAX_CACHED_THUMBNAILS = 500;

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

    private final PhotoListModel model;
    private final transient Map<PhotoHash, BufferedImage> thumbnails = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<PhotoHash, BufferedImage> eldest) {
            return size() > MAX_CACHED_THUMBNAILS;
        }
    };
    private final transient Set<PhotoHash> loading = new HashSet<>();
    private transient Object source;
    private transient Function<PhotoHash, byte[]> loader;
    private transient Set<PhotoHash> marked = Set.of();

    /**
     * The photo whose place was kept by the last change. It is used again until the user scrolls, as the first
     * photo of its row can be another one now. Otherwise, photos added one by one would move the list.
     */
    private transient PhotoStore.Position kept;
    /** How much of the row of {@link #kept} is above the visible part. */
    private int keptOffset;
    /** The start of the visible part after the last change. */
    private int keptStart;
    /** The rows contain other photos if the width has changed. */
    private int keptWidth;

    PhotoList() {
        super(new PhotoListModel());
        model = (PhotoListModel) getModel();
        setLayoutOrientation(JList.HORIZONTAL_WRAP);
        setVisibleRowCount(-1);
        setFixedCellWidth(CELL_PIXELS);
        setFixedCellHeight(CELL_PIXELS);
        setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        setBackground(Theme.PAPER);
        setCellRenderer(new ThumbnailRenderer());
    }

    /** The list is scrolled, not the page. */
    @Override
    public Dimension getPreferredScrollableViewportSize() {
        return new Dimension(3 * CELL_PIXELS, CELL_PIXELS);
    }

    void clear() {
        show(null, List.of(), null, Set.of());
    }

    /**
     * Keeps the selection. The visible photos remain at the same place if others are added or removed, except
     * at the top, where new ones appear.
     *
     * @param source identifies where the photos come from. The thumbnails are loaded again if
     *               it changes
     * @param loader returns the JPEG file, called in the background
     * @param marked the photos which are not backed up
     */
    void show(Object source, List<PhotoStore.Position> photos, Function<PhotoHash, byte[]> loader,
            Set<PhotoHash> marked) {
        boolean sameSource = java.util.Objects.equals(source, this.source);
        if (!sameSource) {
            thumbnails.clear();
            loading.clear();
        }
        this.source = source;
        this.loader = loader;
        this.marked = marked;
        repaint();
        if (model.photos.equals(photos))
            return;
        var previous = model.photos;
        var selected = getSelectedValuesList();
        int anchor = getAnchorSelectionIndex();
        int lead = getLeadSelectionIndex();
        var visible = getVisibleRect();
        if (!sameSource || visible.y <= 0)
            kept = null;
        else if (kept == null || visible.y != keptStart || getWidth() != keptWidth) {
            int first = locationToIndex(visible.getLocation());
            kept = first < 0 ? null : previous.get(first);
            keptOffset = first < 0 ? 0 : visible.y - indexToLocation(first).y;
        }
        model.set(photos);

        var indices = new HashMap<PhotoStore.Position, Integer>();
        for (int i = 0; i < photos.size(); i++)
            indices.put(photos.get(i), i);
        setSelectedIndices(selected.stream().map(indices::get).filter(java.util.Objects::nonNull)
                .mapToInt(Integer::intValue).toArray());
        // where the keyboard continues
        if (getSelectionModel() instanceof DefaultListSelectionModel selection
                && index(indices, previous, anchor) instanceof Integer newAnchor
                && index(indices, previous, lead) instanceof Integer newLead) {
            selection.setAnchorSelectionIndex(newAnchor);
            selection.moveLeadSelectionIndex(newLead);
        }
        keepPlace(previous, indices);
    }

    private void keepPlace(List<PhotoStore.Position> previous, Map<PhotoStore.Position, Integer> indices) {
        if (kept != null) {
            // the next one if it was removed, or the last one of the list
            kept = previous.subList(previous.indexOf(kept), previous.size()).stream().filter(indices::containsKey)
                    .findFirst().orElse(model.photos.isEmpty() ? null : model.photos.get(model.photos.size() - 1));
        }
        if (!(getParent() instanceof JViewport viewport))
            return;
        // the height of the list is needed
        viewport.getParent().validate();
        int start = kept == null ? 0 : indexToLocation(indices.get(kept)).y + keptOffset;
        keptStart = Math.max(0, Math.min(start, getHeight() - viewport.getHeight()));
        keptWidth = getWidth();
        viewport.setViewPosition(new Point(0, keptStart));
    }

    private static Integer index(Map<PhotoStore.Position, Integer> indices, List<PhotoStore.Position> previous,
            int index) {
        return index < 0 || index >= previous.size() ? null : indices.get(previous.get(index));
    }

    /** Scrolls so the row of the photo is the first one. */
    void scrollToTop(int index) {
        var bounds = getCellBounds(index, index);
        if (bounds == null)
            return;
        bounds.height = Math.max(bounds.height, getVisibleRect().height);
        scrollRectToVisible(bounds);
    }

    /** {@code null} if it has not been loaded. */
    BufferedImage loadedThumbnail(PhotoHash photo) {
        return thumbnails.get(photo);
    }

    /** {@code null} while it is being loaded. */
    private BufferedImage thumbnail(PhotoHash photo) {
        var image = thumbnails.get(photo);
        if (image == null && loader != null && loading.add(photo)) {
            var from = source;
            var current = loader;
            Background.run(() -> PhotosPage.decode(current.apply(photo)), result -> {
                if (!java.util.Objects.equals(from, source))
                    return;
                loading.remove(photo);
                if (result != null) {
                    thumbnails.put(photo, result);
                    repaint();
                }
            }, error -> loading.remove(photo));
        }
        return image;
    }

    private final class ThumbnailRenderer extends JComponent implements ListCellRenderer<PhotoStore.Position> {
        private static final long serialVersionUID = 1L;
        private transient PhotoHash photo;
        private boolean selected;
        private boolean notBackedUp;

        ThumbnailRenderer() {
            setPreferredSize(new Dimension(CELL_PIXELS, CELL_PIXELS));
        }

        @Override
        public Component getListCellRendererComponent(JList<? extends PhotoStore.Position> list,
                PhotoStore.Position value, int index, boolean isSelected, boolean cellHasFocus) {
            photo = value.original();
            selected = isSelected;
            notBackedUp = marked.contains(photo);
            getAccessibleContext().setAccessibleName("Photo of "
                    + DateFormat.getDateTimeInstance().format(new Date(value.time()))
                    + (notBackedUp ? ", not backed up" : ""));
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
                PhotosPage.paintImage(graphics, image, this, 4);
            if (notBackedUp)
                paintNotBackedUp((java.awt.Graphics2D) graphics);
        }

        /** An arrow in the lower right corner. */
        private void paintNotBackedUp(java.awt.Graphics2D graphics) {
            int size = 24;
            int x = getWidth() - size - 8;
            int y = getHeight() - size - 8;
            graphics.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,
                    java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setColor(Theme.INK);
            graphics.fillOval(x, y, size, size);
            graphics.setColor(Theme.CARD);
            graphics.setStroke(new java.awt.BasicStroke(2));
            int center = x + size / 2;
            graphics.drawLine(center, y + 6, center, y + size - 6);
            graphics.drawLine(center, y + 6, center - 5, y + 11);
            graphics.drawLine(center, y + 6, center + 5, y + 11);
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
