package com.github.ruediste.p2psync.photo;

import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.text.DateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntUnaryOperator;

import javax.swing.AbstractAction;
import javax.swing.AbstractListModel;
import javax.swing.DefaultListSelectionModel;
import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JViewport;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;

import com.github.ruediste.p2psync.ui.Background;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Shows the thumbnails of photos, grouped by month. They are loaded when they become visible. For the
 * arrangement, see {@link PhotoListUI}.
 */
final class PhotoList extends JList<PhotoStore.Position> {
    private static final long serialVersionUID = 1L;
    private static final int MAX_CACHED_THUMBNAILS = 500;

    private final class PhotoListModel extends AbstractListModel<PhotoStore.Position> {
        private static final long serialVersionUID = 1L;
        private transient PhotoTimeline timeline = PhotoTimeline.ungrouped(List.of());

        void set(PhotoTimeline timeline) {
            int previous = getSize();
            this.timeline = timeline;
            ui().setMonths(timeline.months());
            if (previous > 0)
                fireIntervalRemoved(this, 0, previous - 1);
            if (getSize() > 0)
                fireIntervalAdded(this, 0, getSize() - 1);
        }

        @Override
        public int getSize() {
            return timeline.photos().size();
        }

        @Override
        public PhotoStore.Position getElementAt(int index) {
            return timeline.photos().get(index);
        }
    }

    /**
     * @param photo  the first visible one
     * @param offset how much of its row is above the visible part, negative if the header is visible
     */
    private record Place(PhotoStore.Position photo, int offset) {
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
    private transient Place kept;
    /** Where the user was in each source. Nothing is stored for the top. */
    private final transient Map<Object, Place> places = new HashMap<>();
    /** The start of the visible part after the last change. */
    private int keptStart;
    /** The rows contain other photos if the width has changed. */
    private int keptWidth;
    private boolean pressedOutside;

    PhotoList() {
        model = new PhotoListModel();
        setModel(model);
        setLayoutOrientation(JList.HORIZONTAL_WRAP);
        setVisibleRowCount(-1);
        setFixedCellWidth(PhotoGrid.CELL);
        setFixedCellHeight(PhotoGrid.CELL);
        setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        setBackground(Theme.PAPER);
        setCellRenderer(new ThumbnailRenderer());
        addMovement("PreviousRow", index -> ui().grid().vertical(index, false));
        addMovement("NextRow", index -> ui().grid().vertical(index, true));
        addMovement("PreviousColumn", index -> Math.max(0, index - 1));
        addMovement("NextColumn", index -> Math.min(model.getSize() - 1, index + 1));
        addMovement("scrollUp", index -> page(index, false));
        addMovement("scrollDown", index -> page(index, true));
    }

    /** Called by the constructor of the super class too. */
    @Override
    public void updateUI() {
        setUI(new PhotoListUI());
    }

    private PhotoListUI ui() {
        return (PhotoListUI) getUI();
    }

    private int page(int index, boolean down) {
        int rows = Math.max(1, (getVisibleRect().height - PhotoGrid.HEADER) / PhotoGrid.CELL);
        for (int i = 0; i < rows; i++)
            index = ui().grid().vertical(index, down);
        return index;
    }

    /**
     * Replaces the actions of the list which expect that all rows are complete.
     *
     * @param name of the action, without the prefix "select"
     */
    private void addMovement(String name, IntUnaryOperator movement) {
        String action = name.startsWith("scroll") ? name : "select" + name;
        addMovement(action, movement, this::setSelectedIndex);
        addMovement(action + "ExtendSelection", movement, index -> setSelectionInterval(
                Math.max(0, getAnchorSelectionIndex()), index));
        addMovement(action + "ChangeLead", movement, index -> {
            if (getSelectionModel() instanceof DefaultListSelectionModel selection)
                selection.moveLeadSelectionIndex(index);
        });
    }

    private void addMovement(String action, IntUnaryOperator movement, IntConsumer change) {
        getActionMap().put(action, new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(ActionEvent event) {
                if (model.getSize() == 0)
                    return;
                int lead = getLeadSelectionIndex();
                int next = ui().grid().contains(lead) ? movement.applyAsInt(lead) : 0;
                change.accept(next);
                ensureIndexIsVisible(next);
            }
        });
    }

    /** The header at the top is painted at another place whenever the list is scrolled. */
    @Override
    public void addNotify() {
        super.addNotify();
        if (getParent() instanceof JViewport viewport)
            viewport.setScrollMode(JViewport.SIMPLE_SCROLL_MODE);
    }

    /** The number of rows depends on the width. */
    @Override
    @SuppressWarnings("deprecation")
    public void reshape(int x, int y, int width, int height) {
        boolean resized = width != getWidth();
        super.reshape(x, y, width, height);
        // the container is being laid out at the moment
        if (resized && getPreferredSize().height != height)
            SwingUtilities.invokeLater(this::revalidate);
    }

    /** Also shows the header of the first row, and nothing is covered by the one at the top. */
    @Override
    public void ensureIndexIsVisible(int index) {
        var bounds = getCellBounds(index, index);
        if (bounds == null)
            return;
        int header = model.timeline.months().isEmpty() ? 0 : PhotoGrid.HEADER;
        bounds.y -= header;
        bounds.height += header;
        scrollRectToVisible(bounds);
    }

    @Override
    public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) {
        return PhotoGrid.CELL / 2;
    }

    @Override
    public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
        return Math.max(PhotoGrid.CELL / 2, visible.height - PhotoGrid.HEADER - PhotoGrid.CELL / 2);
    }

    /** Pressing the mouse on a header or next to the photos does not select the nearest photo. */
    @Override
    protected void processMouseEvent(MouseEvent event) {
        if (event.getID() == MouseEvent.MOUSE_PRESSED)
            pressedOutside = !ui().isPhoto(event.getPoint());
        if (pressedOutside && event.getID() == MouseEvent.MOUSE_PRESSED)
            requestFocusInWindow();
        else if (!pressedOutside || event.getID() != MouseEvent.MOUSE_RELEASED
                && event.getID() != MouseEvent.MOUSE_CLICKED)
            super.processMouseEvent(event);
    }

    @Override
    protected void processMouseMotionEvent(MouseEvent event) {
        if (!pressedOutside || event.getID() != MouseEvent.MOUSE_DRAGGED)
            super.processMouseMotionEvent(event);
    }

    /** The list is scrolled, not the page. */
    @Override
    public Dimension getPreferredScrollableViewportSize() {
        return new Dimension(3 * PhotoGrid.CELL, PhotoGrid.CELL);
    }

    void clear() {
        show(null, PhotoTimeline.ungrouped(List.of()), null, Set.of());
    }

    /**
     * Keeps the selection. The visible photos remain at the same place if others are added or removed, except
     * at the top, where new ones appear.
     *
     * @param source identifies where the photos come from. If it changes, the thumbnails are loaded again,
     *               nothing is selected, and the place is the one when this source was shown the last time
     * @param loader returns the JPEG file, called in the background
     * @param marked the photos which are not backed up
     */
    void show(Object source, PhotoTimeline timeline, Function<PhotoHash, byte[]> loader, Set<PhotoHash> marked) {
        boolean sameSource = Objects.equals(source, this.source);
        if (sameSource && model.timeline.equals(timeline)) {
            this.loader = loader;
            this.marked = marked;
            repaint();
            return;
        }
        updateKept();
        if (!sameSource) {
            thumbnails.clear();
            loading.clear();
            if (kept == null)
                places.remove(this.source);
            else
                places.put(this.source, kept);
            kept = places.get(source);
        }
        this.source = source;
        this.loader = loader;
        this.marked = marked;
        repaint();
        var previous = model.timeline.photos();
        var photos = timeline.photos();
        var selected = sameSource ? getSelectedValuesList() : List.<PhotoStore.Position>of();
        int anchor = sameSource ? getAnchorSelectionIndex() : -1;
        int lead = sameSource ? getLeadSelectionIndex() : -1;
        // a single event for the listeners
        getSelectionModel().setValueIsAdjusting(true);
        model.set(timeline);

        var indices = new HashMap<PhotoStore.Position, Integer>();
        for (int i = 0; i < photos.size(); i++)
            indices.put(photos.get(i), i);
        select(selected.stream().map(indices::get).filter(Objects::nonNull).sorted().toList());
        // where the keyboard continues
        if (getSelectionModel() instanceof DefaultListSelectionModel selection
                && index(indices, previous, anchor) instanceof Integer newAnchor
                && index(indices, previous, lead) instanceof Integer newLead) {
            selection.setAnchorSelectionIndex(newAnchor);
            selection.moveLeadSelectionIndex(newLead);
        }
        getSelectionModel().setValueIsAdjusting(false);
        keepPlace(indices);
    }

    /** @param indices in ascending order */
    private void select(List<Integer> indices) {
        clearSelection();
        for (int first = 0, i = 1; i <= indices.size(); i++) {
            if (i == indices.size() || indices.get(i) != indices.get(i - 1) + 1) {
                addSelectionInterval(indices.get(first), indices.get(i - 1));
                first = i;
            }
        }
    }

    private void updateKept() {
        var visible = getVisibleRect();
        if (visible.y <= 0)
            kept = null;
        else if (kept == null || visible.y != keptStart || getWidth() != keptWidth) {
            int first = locationToIndex(visible.getLocation());
            kept = first < 0 ? null
                    : new Place(model.getElementAt(first), visible.y - indexToLocation(first).y);
        }
    }

    private void keepPlace(Map<PhotoStore.Position, Integer> indices) {
        var photos = model.timeline.photos();
        if (kept != null && !indices.containsKey(kept.photo)) {
            // the next one if it was removed, or the last one of the list
            long time = kept.photo.time();
            var next = photos.stream().filter(photo -> photo.time() <= time).findFirst()
                    .orElse(photos.isEmpty() ? null : photos.get(photos.size() - 1));
            kept = next == null ? null : new Place(next, kept.offset);
        }
        if (!(getParent() instanceof JViewport viewport))
            return;
        // the height of the list is needed
        viewport.getParent().validate();
        int start = kept == null ? 0 : indexToLocation(indices.get(kept.photo)).y + kept.offset;
        keptStart = Math.max(0, Math.min(start, getHeight() - viewport.getHeight()));
        keptWidth = getWidth();
        viewport.setViewPosition(new Point(0, keptStart));
    }

    private static Integer index(Map<PhotoStore.Position, Integer> indices, List<PhotoStore.Position> previous,
            int index) {
        return index < 0 || index >= previous.size() ? null : indices.get(previous.get(index));
    }

    /** Scrolls so the row of the photo is the first one, below the header. */
    void scrollToTop(int index) {
        if (ui().grid().contains(index))
            scrollRectToVisible(new Rectangle(0, ui().grid().topWithHeader(index), 1, getVisibleRect().height));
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
                if (!Objects.equals(from, source))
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
            setPreferredSize(new Dimension(PhotoGrid.CELL, PhotoGrid.CELL));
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
