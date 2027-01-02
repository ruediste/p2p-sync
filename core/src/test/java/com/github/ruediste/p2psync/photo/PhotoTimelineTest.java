package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.photo.PhotoTimeline.Month;

/** Tests grouping photos by the month at the place where they were taken. */
class PhotoTimelineTest {
    private final Map<PhotoHash, PhotoEntry> entries = new HashMap<>();
    private final List<PhotoHash> read = new ArrayList<>();
    private final Random random = new Random(7);

    private PhotoStore.Position add(long time, Integer offsetMinutes) {
        byte[] content = new byte[20];
        random.nextBytes(content);
        var id = TestPhotos.hash(content);
        entries.put(id, new PhotoEntry(id, "", time, offsetMinutes, 1, 1, 0, PhotoFormat.JPEG, id, 1, null, null));
        return new PhotoStore.Position(time, id);
    }

    private PhotoStore.Position add(String time, int offsetHours) {
        return add(Instant.parse(time).toEpochMilli(), offsetHours * 60);
    }

    private final Function<List<PhotoStore.Position>, Map<PhotoHash, YearMonth>> reader = photos -> {
        photos.forEach(photo -> read.add(photo.original()));
        return photos.stream().collect(Collectors.toMap(PhotoStore.Position::original,
                photo -> entries.get(photo.original()).month()));
    };

    /**
     * Groups photos taken around midnight at the end of February in different time zones, so their order is
     * not the one of the months. Verifies that there is a single group for each month, and the order within them.
     */
    @Test
    void timeZoneDecides() {
        var lateFebruary = add("2024-03-01T05:00:00Z", -8);
        var earlyMarch = add("2024-02-29T18:00:00Z", 9);
        var february = add("2024-02-29T12:00:00Z", 0);
        var january = add("2024-01-15T12:00:00Z", 0);
        var result = PhotoTimeline.group(List.of(lateFebruary, earlyMarch, february, january), reader);
        assertEquals(List.of(earlyMarch, lateFebruary, february, january), result.photos());
        assertEquals(List.of(new Month(YearMonth.of(2024, 3), 0, 1), new Month(YearMonth.of(2024, 2), 1, 2),
                new Month(YearMonth.of(2024, 1), 3, 1)), result.months());
        // the month of this one is clear
        assertTrue(!read.contains(january.original()));
        assertEquals(new PhotoTimeline(List.of(), List.of()), PhotoTimeline.group(List.of(), reader));
    }

    /**
     * Groups many photos with random times, also extreme ones, and random time zones, some without one or with a
     * damaged one. Verifies that each photo is in the month of its entry, that the months are in order and
     * complete, and that only few entries had to be read.
     */
    @Test
    void randomPhotos() {
        var photos = new ArrayList<PhotoStore.Position>();
        for (int i = 0; i < 5000; i++) {
            long time = switch (random.nextInt(500)) {
                case 0 -> random.nextLong();
                case 1 -> -random.nextLong(100_000_000_000L);
                default -> 1_600_000_000_000L + random.nextLong(100_000_000_000L);
            };
            photos.add(add(time, switch (random.nextInt(20)) {
                case 0 -> null;
                case 1 -> random.nextInt();
                default -> random.nextInt(-18 * 60, 18 * 60 + 1);
            }));
        }
        photos.sort(Comparator.comparing(PhotoStore.Position::time).reversed());
        var result = PhotoTimeline.group(photos, reader);
        assertEquals(photos.size(), result.photos().size());
        assertEquals(new HashSet<>(photos), new HashSet<>(result.photos()));
        int next = 0;
        YearMonth previous = null;
        for (var month : result.months()) {
            assertEquals(next, month.start());
            assertTrue(previous == null || month.month().isBefore(previous));
            previous = month.month();
            for (var photo : result.photos().subList(next, next += month.count()))
                assertEquals(month.month(), entries.get(photo.original()).month());
        }
        assertEquals(photos.size(), next);
        assertTrue(read.size() < 600, read.size() + " photos read");
    }
}
