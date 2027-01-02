package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.photo.PhotoTimeline.Month;

class PhotoGridTest {

    /**
     * Arranges months of random sizes at random widths. Verifies that every photo is found at its own place, that
     * rows follow each other without overlapping the headers, and that moving down and up again leads to the same
     * photo, unless the row below is shorter or it is the last one.
     */
    @Test
    void randomMonths() {
        var random = new Random(1);
        for (int run = 0; run < 200; run++) {
            var months = new ArrayList<Month>();
            int size = 0;
            for (int i = random.nextInt(1, 8); i > 0; i--) {
                int count = random.nextInt(1, 30);
                months.add(new Month(YearMonth.of(2026, i), size, count));
                size += count;
            }
            int columns = random.nextInt(1, 7);
            var grid = new PhotoGrid(size, months, columns * PhotoGrid.CELL + random.nextInt(PhotoGrid.CELL));
            for (var month : months)
                assertEquals(grid.bounds(month.start()).y - PhotoGrid.HEADER, grid.topWithHeader(month.start()));
            for (int i = 0; i < size; i++) {
                var bounds = grid.bounds(i);
                assertEquals(i, grid.nearest(bounds.x, bounds.y));
                assertEquals(i, grid.nearest(bounds.x + PhotoGrid.CELL - 1, bounds.y + PhotoGrid.CELL - 1));
                if (i > 0) {
                    var previous = grid.bounds(i - 1);
                    int start = i;
                    if (months.stream().anyMatch(month -> month.start() == start))
                        assertEquals(previous.y + PhotoGrid.CELL + PhotoGrid.HEADER, bounds.y);
                    else
                        assertEquals(bounds.x == 0 ? previous.y + PhotoGrid.CELL : previous.y, bounds.y);
                }
                int down = grid.vertical(i, true);
                if (down == i)
                    assertEquals(grid.height() - PhotoGrid.CELL, bounds.y);
                else {
                    assertTrue(grid.bounds(down).y > bounds.y && grid.bounds(down).x <= bounds.x);
                    if (grid.bounds(down).x == bounds.x)
                        assertEquals(i, grid.vertical(down, false));
                }
            }
        }
    }

    /** Arranges photos without months, and no photos at all. Verifies that there is no space for headers. */
    @Test
    void withoutMonths() {
        var grid = new PhotoGrid(5, List.of(), 2 * PhotoGrid.CELL);
        assertEquals(3 * PhotoGrid.CELL, grid.height());
        assertEquals(0, grid.topWithHeader(0));
        assertEquals(4, grid.nearest(PhotoGrid.CELL + 1, 3 * PhotoGrid.CELL));
        var empty = new PhotoGrid(0, List.of(), 100);
        assertEquals(0, empty.height());
        assertEquals(-1, empty.nearest(10, 10));
    }
}
