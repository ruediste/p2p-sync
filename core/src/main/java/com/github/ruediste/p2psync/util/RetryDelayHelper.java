package com.github.ruediste.p2psync.util;

import java.time.Duration;

/** Determines how long to wait before trying again to reach another device. */
public final class RetryDelayHelper {
    private static final Duration MIN = Duration.ofMinutes(1);
    private static final Duration MAX = Duration.ofHours(1);

    private RetryDelayHelper() {
    }

    /** The delay after the given number of failed attempts. */
    public static Duration after(int attempts) {
        // limits the exponent to avoid an overflow
        Duration delay = MIN.multipliedBy(1L << Math.min(attempts - 1, 10));
        return delay.compareTo(MAX) < 0 ? delay : MAX;
    }
}
