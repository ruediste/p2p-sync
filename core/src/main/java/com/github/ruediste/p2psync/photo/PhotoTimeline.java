package com.github.ruediste.p2psync.photo;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * The photos of a {@link PhotoCollection} as they are shown, grouped by month.
 *
 * @param photos the latest first. The months are contiguous, so photos taken within the same hours in
 *               different time zones can be in another order than their times
 * @param months the latest first, together they contain all photos
 */
public record PhotoTimeline(List<PhotoStore.Position> photos, List<Month> months) {
    private static final long DAY_MILLIS = TimeUnit.DAYS.toMillis(1);

    /**
     * @param month at the place where the photos were taken, see {@link PhotoEntry#month()}
     * @param start the index of its latest photo
     * @param count the number of photos, at least one
     */
    public record Month(YearMonth month, int start, int count) {
    }

    /** Without months, such as in the recycle bin. */
    static PhotoTimeline ungrouped(List<PhotoStore.Position> photos) {
        return new PhotoTimeline(photos, List.of());
    }

    /**
     * The time zone only matters for photos taken close to the end of a month, so only these have
     * to be read.
     *
     * @param photos the latest first
     * @param reader returns the months of these photos. Those which do not exist anymore can be
     *               missing
     */
    static PhotoTimeline group(List<PhotoStore.Position> photos,
            Function<List<PhotoStore.Position>, Map<PhotoHash, YearMonth>> reader) {
        var months = new ArrayList<YearMonth>(photos.size());
        var unclear = new ArrayList<Integer>();
        YearMonth month = null;
        long start = 0;
        long end = 0;
        for (int i = 0; i < photos.size(); i++) {
            long time = photos.get(i).time();
            if (month == null || time < start || time >= end) {
                month = YearMonth.from(Instant.ofEpochMilli(time).atZone(ZoneOffset.UTC));
                start = startMillis(month);
                end = startMillis(month.plusMonths(1));
            }
            months.add(month);
            if (time < start + DAY_MILLIS || time >= end - DAY_MILLIS)
                unclear.add(i);
        }
        var read = reader.apply(unclear.stream().map(photos::get).toList());
        for (int i : unclear)
            months.set(i, read.getOrDefault(photos.get(i).original(), months.get(i)));

        var sorted = photos;
        if (IntStream.range(1, months.size()).anyMatch(i -> months.get(i).isAfter(months.get(i - 1)))) {
            var order = IntStream.range(0, photos.size()).boxed().sorted(Comparator.comparing(months::get,
                    Comparator.reverseOrder())).toList();
            sorted = order.stream().map(photos::get).toList();
            months.sort(Comparator.reverseOrder());
        }
        var groups = new ArrayList<Month>();
        for (int first = 0, i = 1; i <= months.size(); i++) {
            if (i == months.size() || !months.get(i).equals(months.get(first))) {
                groups.add(new Month(months.get(first), first, i - first));
                first = i;
            }
        }
        return new PhotoTimeline(List.copyOf(sorted), List.copyOf(groups));
    }

    private static long startMillis(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
    }
}
