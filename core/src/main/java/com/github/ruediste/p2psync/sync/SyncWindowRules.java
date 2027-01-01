package com.github.ruediste.p2psync.sync;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * Defines when phones synchronize in the background. All of them use the same
 * times without having to agree on them, so they meet each other.
 */
public final class SyncWindowRules {
    /**
     * The possible intervals. The windows of each one are also windows of all
     * shorter ones.
     */
    public static final List<Duration> INTERVALS = List.of(Duration.ofMinutes(30), Duration.ofHours(1),
            Duration.ofHours(2), Duration.ofHours(4));

    /** Allows for alarms which are late, and for finding the other devices. */
    public static final Duration MIN_DURATION = Duration.ofSeconds(90);
    /** A window ends if no data has been exchanged for this time. */
    public static final Duration IDLE = Duration.ofSeconds(30);
    public static final Duration MAX_DURATION = Duration.ofMinutes(10);
    /** While the device is charging, for example to complete the first backup of the photos. */
    public static final Duration MAX_DURATION_CHARGING = Duration.ofHours(2);
    /** Protects the battery, for example if another device sends something all the time. */
    public static final Duration MAX_PER_DAY = Duration.ofHours(5);

    /** A window in the past. */
    public record Period(Instant start, Instant end) {
    }

    private SyncWindowRules() {
    }

    /**
     * The start of the next window after the given time.
     *
     * @param interval one of {@link #INTERVALS}, counted from midnight UTC
     */
    public static Instant next(Instant after, Duration interval) {
        if (!INTERVALS.contains(interval))
            throw new IllegalArgumentException("Unsupported interval " + interval);
        var midnight = after.atZone(ZoneOffset.UTC).with(LocalTime.MIDNIGHT).toInstant();
        long passed = Duration.between(midnight, after).dividedBy(interval);
        return midnight.plus(interval.multipliedBy(passed + 1));
    }

    /**
     * How much of {@link #MAX_PER_DAY} is left for a window starting now.
     *
     * @param history the previous windows, those older than a day are ignored
     */
    public static Duration remaining(Instant now, List<Period> history) {
        var dayAgo = now.minus(Duration.ofDays(1));
        var used = Duration.ZERO;
        for (var period : history) {
            if (period.end.isAfter(dayAgo) && period.end.isAfter(period.start))
                used = used.plus(Duration.between(period.start.isAfter(dayAgo) ? period.start : dayAgo, period.end));
        }
        var remaining = MAX_PER_DAY.minus(used);
        return remaining.isNegative() ? Duration.ZERO : remaining;
    }

    /**
     * How long a window can last at most.
     *
     * @param remaining see {@link #remaining}, when the window was opened
     * @param charging  whether the device is charging at the moment, and long
     *                  windows are possible
     */
    public static Duration limit(Duration remaining, boolean charging) {
        var max = charging ? MAX_DURATION_CHARGING : MAX_DURATION;
        return remaining.compareTo(max) < 0 ? remaining : max;
    }

    /**
     * Whether a window stays open.
     *
     * @param elapsed since the start
     * @param idle    the time since data was last exchanged
     * @param limit   see {@link #limit}
     */
    public static boolean staysOpen(Duration elapsed, Duration idle, Duration limit) {
        if (elapsed.compareTo(limit) >= 0)
            return false;
        return elapsed.compareTo(MIN_DURATION) < 0 || idle.compareTo(IDLE) < 0;
    }
}
