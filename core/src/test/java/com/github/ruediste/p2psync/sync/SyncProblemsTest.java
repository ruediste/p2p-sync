package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.libp2p.core.PeerId;

/** Tests {@link SyncProblems}, using a simulated time. */
class SyncProblemsTest {
    private long now = Long.MAX_VALUE - 1;
    private final SyncProblems problems = new SyncProblems(false, SyncProblems.RETRY_DELAY, () -> now);
    private final PeerId peer = PeerId.random();

    private void pass(Duration duration) {
        now += duration.toNanos();
    }

    /**
     * Lets a peer fail repeatedly. Verifies that it is due again after a minute each time, and
     * that the delay is only doubled after invalid data, independently of other failures.
     */
    @Test
    void onlyInvalidDataIncreasesDelay() {
        for (int i = 0; i < 10; i++) {
            problems.skip(peer, i % 2 == 0 ? SyncProblem.Kind.UNREACHABLE : SyncProblem.Kind.TRANSFER_FAILED, "");
            assertEquals(Duration.ofMinutes(1).toNanos(), problems.nanosUntilDue(Set.of(peer)));
            pass(Duration.ofSeconds(59));
            assertTrue(problems.isSkipped(peer));
            assertEquals(List.of(), problems.due(Set.of(peer)));
            pass(Duration.ofSeconds(1));
            assertFalse(problems.isSkipped(peer));
            assertEquals(List.of(peer), problems.due(Set.of(peer)));
        }
        for (int minutes : List.of(1, 2, 4, 8, 16, 32, 60, 60)) {
            problems.skip(peer, SyncProblem.Kind.INVALID_DATA, "");
            assertTrue(problems.isInvalid(peer));
            pass(Duration.ofMinutes(minutes).minusNanos(1));
            assertTrue(problems.isSkipped(peer));
            pass(Duration.ofNanos(1));
            assertEquals(List.of(peer), problems.due(Set.of(peer)));
            problems.skip(peer, SyncProblem.Kind.UNREACHABLE, "");
            pass(Duration.ofMinutes(1));
        }
        problems.succeeded(peer);
        assertEquals(List.of(), problems.due(Set.of(peer)));
        assertEquals(Long.MAX_VALUE, problems.nanosUntilDue(Set.of(peer)));
        problems.skip(peer, SyncProblem.Kind.INVALID_DATA, "");
        pass(Duration.ofMinutes(1));
        assertFalse(problems.isSkipped(peer));
    }
}
