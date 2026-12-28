package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/** Tests the logic of {@link MessageDeliveryService} which does not require a network. */
class MessageDeliveryServiceTest {
    /**
     * Calculates the delay for increasing numbers of failed attempts. Verifies that
     * it starts at one minute, doubles each time, and never exceeds one hour, even
     * for a huge number of attempts.
     */
    @Test
    void retryDelayIsDoubledUpToOneHour() {
        assertEquals(List.of(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L, 60L),
                Stream.of(1, 2, 3, 4, 5, 6, 7, 100, Integer.MAX_VALUE).map(MessageDeliveryService::retryDelay)
                        .map(Duration::toMinutes).toList());
    }
}
