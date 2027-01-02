package com.github.ruediste.p2psync.sync;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.util.RetryDelayHelper;

/**
 * The problems of the peers, and until when they are skipped because of it. Not thread safe,
 * protected by the controller using it.
 */
public final class SyncProblems {
    /** @param until in terms of {@link System#nanoTime()} */
    private record Skip(int attempts, SyncProblem.Kind kind, long until) {
        boolean isActive() {
            return until - System.nanoTime() > 0;
        }
    }

    private final boolean photoFiles;
    private final Map<PeerId, Skip> skips = new HashMap<>();
    /** Also contains those which are being tried again. */
    private final Map<PeerId, SyncProblem> problems = new HashMap<>();

    public SyncProblems(boolean photoFiles) {
        this.photoFiles = photoFiles;
    }

    /**
     * Does not use the peer for some time, which increases with each failure.
     *
     * @param e its message is used for the details
     * @return for how long, in nanoseconds
     */
    public long skip(PeerId peer, SyncProblem.Kind kind, Exception e) {
        return skip(peer, kind, e.getMessage() == null ? e.toString() : e.getMessage());
    }

    public long skip(PeerId peer, SyncProblem.Kind kind, String details) {
        Skip previous = skips.get(peer);
        int attempts = previous == null ? 1 : previous.attempts + 1;
        var delay = RetryDelayHelper.after(attempts);
        skips.put(peer, new Skip(attempts, kind, System.nanoTime() + delay.toNanos()));
        Instant now = Instant.now();
        problems.put(peer, new SyncProblem(kind, photoFiles, now, now.plus(delay), details)
                .repeatedAfter(problems.get(peer)));
        return delay.toNanos();
    }

    public boolean isSkipped(PeerId peer) {
        Skip skip = skips.get(peer);
        return skip != null && skip.isActive();
    }

    /** Whether the peer has not been used successfully since its last failure. */
    boolean hasFailed(PeerId peer) {
        return skips.containsKey(peer);
    }

    /** Whether the peer is skipped as it sent invalid data. */
    boolean isInvalid(PeerId peer) {
        return isSkipped(peer) && skips.get(peer).kind == SyncProblem.Kind.INVALID_DATA;
    }

    /** Uses the peer again at once. The problem remains until this has succeeded. */
    public void retry(PeerId peer) {
        skips.remove(peer);
    }

    public void retryAll() {
        skips.clear();
    }

    /** Nothing is needed from any peer. */
    public void clear() {
        skips.clear();
        problems.clear();
    }

    public void succeeded(PeerId peer) {
        skips.remove(peer);
        problems.remove(peer);
    }

    /** Forgets the peers which are not known anymore, except for those which are still skipped. */
    public void retain(Set<PeerId> peers) {
        skips.entrySet().removeIf(entry -> !peers.contains(entry.getKey()) && !entry.getValue().isActive());
        problems.keySet().removeIf(peer -> !peers.contains(peer) && !skips.containsKey(peer));
    }

    /** {@code null} if there is none. */
    public SyncProblem problem(PeerId peer) {
        SyncProblem problem = problems.get(peer);
        return problem == null || isSkipped(peer) ? problem
                : new SyncProblem(problem.kind(), problem.photoFiles(), problem.since(), null, problem.details());
    }
}
