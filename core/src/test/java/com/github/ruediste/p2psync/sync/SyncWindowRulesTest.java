package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.sync.SyncWindowRules.Period;

/** Tests the times and the duration of the sync windows, using fixed times. */
class SyncWindowRulesTest {
    private static final Instant NOW = Instant.parse("2026-12-30T12:00:00Z");

    private static Instant next(String after, Duration interval) {
        return SyncWindowRules.next(Instant.parse(after), interval);
    }

    /**
     * Verifies that the next window is strictly later, on the grid of the interval,
     * and that the day changes in UTC.
     */
    @Test
    void windowsAreOnCommonGrid() {
        var half = Duration.ofMinutes(30);
        assertEquals(Instant.parse("2026-12-30T10:30:00Z"), next("2026-12-30T10:00:00Z", half));
        assertEquals(Instant.parse("2026-12-30T10:30:00Z"), next("2026-12-30T10:29:59.999Z", half));
        assertEquals(Instant.parse("2026-12-31T00:00:00Z"), next("2026-12-30T23:30:00Z", half));
        assertEquals(Instant.parse("2026-12-30T12:00:00Z"), next("2026-12-30T10:29:00Z", Duration.ofHours(4)));
        assertThrows(IllegalArgumentException.class, () -> next("2026-12-30T10:29:00Z", Duration.ofMinutes(45)));
    }

    /**
     * Phones with different intervals have to meet: verifies that each window of a
     * longer interval is a window of the shorter ones.
     */
    @Test
    void longerIntervalsUseSubsetOfWindows() {
        for (var longer : SyncWindowRules.INTERVALS) {
            for (var shorter : SyncWindowRules.INTERVALS.subList(0, SyncWindowRules.INTERVALS.indexOf(longer) + 1)) {
                var window = NOW;
                for (int i = 0; i < 30; i++) {
                    window = SyncWindowRules.next(window, longer);
                    assertEquals(window, SyncWindowRules.next(window.minusMillis(1), shorter));
                }
            }
        }
    }

    /**
     * Uses up the time per day. Verifies that only the part of the windows within
     * the last 24 hours counts.
     */
    @Test
    void timePerDayIsLimited() {
        assertEquals(SyncWindowRules.MAX_PER_DAY, SyncWindowRules.remaining(NOW, List.of()));
        var long1 = new Period(NOW.minus(Duration.ofHours(10)), NOW.minus(Duration.ofHours(10)).plusSeconds(17_880));
        assertEquals(Duration.ofMinutes(2), SyncWindowRules.remaining(NOW, List.of(long1)));
        var rest = new Period(NOW.minusSeconds(300), NOW);
        assertEquals(Duration.ZERO, SyncWindowRules.remaining(NOW, List.of(long1, rest)));
        var overlapping = new Period(NOW.minus(Duration.ofHours(30)), NOW.minus(Duration.ofHours(23)));
        assertEquals(SyncWindowRules.MAX_PER_DAY.minusHours(1), SyncWindowRules.remaining(NOW, List.of(overlapping)));
        var old = new Period(NOW.minus(Duration.ofHours(40)), NOW.minus(Duration.ofHours(24)));
        assertEquals(Duration.ZERO, SyncWindowRules.remaining(NOW, List.of(old, long1, rest)));
    }

    /**
     * Verifies that a window can be longer while charging, and that the rest of the time per
     * day limits it in both cases.
     */
    @Test
    void limitDependsOnCharging() {
        assertEquals(Duration.ofMinutes(10), SyncWindowRules.limit(SyncWindowRules.MAX_PER_DAY, false));
        assertEquals(Duration.ofHours(2), SyncWindowRules.limit(SyncWindowRules.MAX_PER_DAY, true));
        var hour = Duration.ofHours(1);
        assertEquals(Duration.ofMinutes(10), SyncWindowRules.limit(hour, false));
        assertEquals(hour, SyncWindowRules.limit(hour, true));
        var minute = Duration.ofMinutes(1);
        assertEquals(minute, SyncWindowRules.limit(minute, false));
        assertEquals(minute, SyncWindowRules.limit(minute, true));
    }

    /** Verifies the minimum duration, the extension by transfers, and the limit. */
    @Test
    void windowStaysOpenWhileTransferring() {
        var limit = SyncWindowRules.MAX_DURATION;
        assertTrue(SyncWindowRules.staysOpen(Duration.ofSeconds(89), Duration.ofSeconds(89), limit));
        assertFalse(SyncWindowRules.staysOpen(Duration.ofSeconds(90), Duration.ofSeconds(30), limit));
        assertTrue(SyncWindowRules.staysOpen(Duration.ofSeconds(300), Duration.ofSeconds(29), limit));
        assertFalse(SyncWindowRules.staysOpen(limit, Duration.ZERO, limit));
        assertFalse(SyncWindowRules.staysOpen(Duration.ofSeconds(20), Duration.ZERO, Duration.ofSeconds(20)));
    }
}
