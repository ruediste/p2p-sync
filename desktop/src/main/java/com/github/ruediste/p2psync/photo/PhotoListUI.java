package com.github.ruediste.p2psync.photo;

import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.util.List;

import javax.swing.JComponent;
import javax.swing.JList;
import javax.swing.JViewport;
import javax.swing.plaf.basic.BasicListUI;

import com.github.ruediste.p2psync.photo.PhotoTimeline.Month;
import com.github.ruediste.p2psync.ui.Theme;

/**
 * Arranges the cells of a {@link PhotoList} by months, with a header above each of them. The header of
 * the first visible month remains at the top. Everything else is the one of a usual list: the selection
 * with the mouse and the keyboard, and the access for screen readers.
 */
final class PhotoListUI extends BasicListUI {
    private List<Month> months = List.of();
    private PhotoGrid grid;

    void setMonths(List<Month> months) {
        this.months = months;
        grid = null;
    }

    PhotoGrid grid() {
        int size = list.getModel().getSize();
        if (grid == null || grid.width != list.getWidth() || grid.size() != size)
            grid = new PhotoGrid(size, months, list.getWidth());
        return grid;
    }

    /** Where the header is painted, which covers the photos below while scrolling. */
    private static int headerTop(PhotoGrid.Group group, int visibleTop) {
        return Math.max(group.top(), Math.min(visibleTop, group.bottom() - group.header()));
    }

    /** Whether there is a photo at this place, and not a header or free space. */
    boolean isPhoto(Point point) {
        int index = grid().nearest(point.x, point.y);
        if (index < 0 || !grid().bounds(index).contains(point))
            return false;
        int visibleTop = visibleTop();
        return grid().groups(visibleTop, visibleTop).stream()
                .noneMatch(group -> point.y < headerTop(group, visibleTop) + group.header());
    }

    private int visibleTop() {
        return list.getParent() instanceof JViewport viewport ? viewport.getViewPosition().y : 0;
    }

    @Override
    public Dimension getPreferredSize(JComponent component) {
        return new Dimension(PhotoGrid.CELL, grid().height());
    }

    @Override
    public int locationToIndex(JList<?> list, Point location) {
        return grid().nearest(location.x, location.y);
    }

    @Override
    public Point indexToLocation(JList<?> list, int index) {
        return grid().contains(index) ? grid().bounds(index).getLocation() : null;
    }

    @Override
    public Rectangle getCellBounds(JList<?> list, int index1, int index2) {
        int first = Math.min(index1, index2);
        int last = Math.min(Math.max(index1, index2), grid().size() - 1);
        if (!grid().contains(first))
            return null;
        var start = grid().bounds(first);
        var end = grid().bounds(last);
        return start.y == end.y ? start.union(end)
                : new Rectangle(0, start.y, list.getWidth(), end.y + end.height - start.y);
    }

    @Override
    public void paint(Graphics graphics, JComponent component) {
        var clip = graphics.getClipBounds();
        if (clip == null)
            clip = new Rectangle(component.getSize());
        int size = grid().size();
        if (size == 0 || list.getCellRenderer() == null)
            return;
        // the nearest photos can be outside
        int last = grid().nearest(clip.x + clip.width - 1, clip.y + clip.height - 1);
        for (int index = grid().nearest(0, clip.y); index <= last; index++) {
            var bounds = grid().bounds(index);
            if (bounds.intersects(clip))
                paintCell(graphics, index, bounds, list.getCellRenderer(), list.getModel(),
                        list.getSelectionModel(), list.getLeadSelectionIndex());
        }
        int visibleTop = visibleTop();
        for (var group : grid().groups(Math.min(clip.y, visibleTop), clip.y + clip.height))
            if (group.header() > 0)
                paintHeader((Graphics2D) graphics, group, headerTop(group, visibleTop));
    }

    private void paintHeader(Graphics2D graphics, PhotoGrid.Group group, int top) {
        graphics.setColor(list.getBackground());
        graphics.fillRect(0, top, list.getWidth(), group.header());
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        graphics.setFont(Theme.SUBHEADING);
        graphics.setColor(Theme.INK);
        var metrics = graphics.getFontMetrics();
        graphics.drawString(PhotoTexts.month(group.month().month()), 8,
                top + (group.header() - metrics.getHeight()) / 2 + metrics.getAscent());
    }
}
