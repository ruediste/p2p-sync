package com.github.ruediste.p2psync.sync;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.util.RetryDelayHelper;

/**
 * The problems of the peers, and until when they are skipped because of it. Not thread safe,
 * protected by the controller using it.
 */
public final class SyncProblems {
    /** After this time, a peer is used again, unless it sent invalid data. */
    public static final Duration RETRY_DELAY = Duration.ofMinutes(1);

    /**
     * @param invalidAttempts how many times it sent invalid data since it was last used
     *                        successfully
     * @param until           in terms of {@link #nanoTime}
     */
    private record Skip(int invalidAttempts, SyncProblem.Kind kind, long until) {
    }

    private final boolean photoFiles;
    private final long retryDelayNanos;
    private final LongSupplier nanoTime;
    private final Map<PeerId, Skip> skips = new HashMap<>();
    /** Also contains those which are being tried again. */
    private final Map<PeerId, SyncProblem> problems = new HashMap<>();

    /** @param retryDelay see {@link #RETRY_DELAY} */
    public SyncProblems(boolean photoFiles, Duration retryDelay) {
        this(photoFiles, retryDelay, System::nanoTime);
    }

    SyncProblems(boolean photoFiles, Duration retryDelay, LongSupplier nanoTime) {
        this.photoFiles = photoFiles;
        retryDelayNanos = retryDelay.toNanos();
        this.nanoTime = nanoTime;
    }

    private boolean isActive(Skip skip) {
        return skip.until - nanoTime.getAsLong() > 0;
    }

    /**
     * Does not use the peer for some time, which only increases if it sends invalid data
     * repeatedly. Peers which have left the network are not known anymore, so it is worth trying
     * the others again soon.
     *
     * @param e its message is used for the details
     */
    public void skip(PeerId peer, SyncProblem.Kind kind, Exception e) {
        skip(peer, kind, e.getMessage() == null ? e.toString() : e.getMessage());
    }

    public void skip(PeerId peer, SyncProblem.Kind kind, String details) {
        Skip previous = skips.get(peer);
        int invalidAttempts = previous == null ? 0 : previous.invalidAttempts;
        long delay = retryDelayNanos;
        if (kind == SyncProblem.Kind.INVALID_DATA)
            delay = RetryDelayHelper.after(++invalidAttempts).toNanos();
        skips.put(peer, new Skip(invalidAttempts, kind, nanoTime.getAsLong() + delay));
        Instant now = Instant.now();
        problems.put(peer, new SyncProblem(kind, photoFiles, now, now.plusNanos(delay), details)
                .repeatedAfter(problems.get(peer)));
    }

    public boolean isSkipped(PeerId peer) {
        Skip skip = skips.get(peer);
        return skip != null && isActive(skip);
    }

    /** Those of the peers which have been skipped long enough, and not been used again yet. */
    public List<PeerId> due(Set<PeerId> peers) {
        return peers.stream().filter(peer -> skips.containsKey(peer) && !isSkipped(peer)).toList();
    }

    /**
     * How long to wait until one of the peers is {@link #due}.
     *
     * @return in nanoseconds, {@link Long#MAX_VALUE} if none of them is skipped
     */
    public long nanosUntilDue(Set<PeerId> peers) {
        long now = nanoTime.getAsLong();
        return peers.stream().filter(skips::containsKey).mapToLong(peer -> Math.max(0, skips.get(peer).until - now))
                .min().orElse(Long.MAX_VALUE);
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
        forget(peer);
    }

    /** Has to be called if the peer has left the network, which is not a problem. */
    public void forget(PeerId peer) {
        skips.remove(peer);
        problems.remove(peer);
    }

    /** Forgets the peers which are not known anymore, except for those which are still skipped. */
    public void retain(Set<PeerId> peers) {
        skips.entrySet().removeIf(entry -> !peers.contains(entry.getKey()) && !isActive(entry.getValue()));
        problems.keySet().removeIf(peer -> !peers.contains(peer) && !skips.containsKey(peer));
    }

    /** {@code null} if there is none. */
    public SyncProblem problem(PeerId peer) {
        SyncProblem problem = problems.get(peer);
        return problem == null || isSkipped(peer) ? problem
                : new SyncProblem(problem.kind(), problem.photoFiles(), problem.since(), null, problem.details());
    }
}
