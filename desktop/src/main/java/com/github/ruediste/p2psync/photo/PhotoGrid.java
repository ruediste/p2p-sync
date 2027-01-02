package com.github.ruediste.p2psync.photo;

import java.awt.Rectangle;
import java.util.List;

import com.github.ruediste.p2psync.photo.PhotoTimeline.Month;

/**
 * Where the photos of a {@link PhotoList} and the headers of the months are. The photos of each month start
 * with a new row. The effort only depends on the number of months.
 */
final class PhotoGrid {
    /** The width and height of a photo. */
    static final int CELL = 168;
    static final int HEADER = 36;

    /**
     * @param month {@code null} if there is no header
     * @param top   the start of the header
     */
    record Group(Month month, int start, int count, int top, int header, int bottom) {
    }

    final int width;
    private final int size;
    private final int columns;
    private final Group[] groups;

    /** @param months contain all photos. Without any, there are no headers */
    PhotoGrid(int size, List<Month> months, int width) {
        this.size = size;
        this.width = width;
        columns = Math.max(1, width / CELL);
        boolean headers = !months.isEmpty();
        groups = new Group[headers ? months.size() : 1];
        int top = 0;
        for (int i = 0; i < groups.length; i++) {
            var month = headers ? months.get(i) : null;
            int start = headers ? month.start() : 0;
            int count = headers ? month.count() : size;
            int header = headers ? HEADER : 0;
            int bottom = top + header + (count + columns - 1) / columns * CELL;
            groups[i] = new Group(month, start, count, top, header, bottom);
            top = bottom;
        }
    }

    int size() {
        return size;
    }

    int height() {
        return groups[groups.length - 1].bottom;
    }

    private interface Position {
        int of(Group group);
    }

    /** The last group which starts at the position or before, otherwise the first one. */
    private int find(int value, Position start) {
        int low = 0;
        int high = groups.length - 1;
        while (low < high) {
            int middle = (low + high + 1) / 2;
            if (start.of(groups[middle]) <= value)
                low = middle;
            else
                high = middle - 1;
        }
        return low;
    }

    private Group groupOf(int index) {
        return groups[find(index, Group::start)];
    }

    /** The groups between two positions. */
    List<Group> groups(int top, int bottom) {
        return List.of(groups).subList(find(top, Group::top), find(bottom, Group::top) + 1);
    }

    boolean contains(int index) {
        return index >= 0 && index < size;
    }

    Rectangle bounds(int index) {
        var group = groupOf(index);
        int position = index - group.start;
        return new Rectangle(position % columns * CELL, group.top + group.header + position / columns * CELL, CELL, CELL);
    }

    /** The top of the header, if the photo is in the first row of a month. Otherwise, the one of the photo. */
    int topWithHeader(int index) {
        var group = groupOf(index);
        return index - group.start < columns ? group.top : bounds(index).y;
    }

    /** The nearest photo, -1 if there are none. */
    int nearest(int x, int y) {
        if (size == 0)
            return -1;
        var group = groups[find(y, Group::top)];
        int row = Math.max(0, Math.min(y, group.bottom - 1) - group.top - group.header) / CELL;
        int column = Math.max(0, Math.min(x / CELL, columns - 1));
        return Math.min(group.start + row * columns + column, group.start + group.count - 1);
    }

    /** The photo in the row above or below. If there is none at this place, the last one of the row. */
    int vertical(int index, boolean down) {
        var group = groupOf(index);
        int position = index - group.start;
        int column = position % columns;
        int row = position / columns + (down ? 1 : -1);
        int next = find(index, Group::start);
        if (row < 0 || row * columns >= group.count) {
            next += down ? 1 : -1;
            if (next < 0 || next >= groups.length)
                return index;
            group = groups[next];
            row = down ? 0 : (group.count - 1) / columns;
        }
        return group.start + Math.min(row * columns + column, group.count - 1);
    }
}
