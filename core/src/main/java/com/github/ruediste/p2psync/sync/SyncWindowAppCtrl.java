package com.github.ruediste.p2psync.sync;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.node.NetworkAppCtrl;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.sync.SyncWindowRules.Period;

/**
 * Synchronizes in the background for a short time, see {@link SyncWindowRules}.
 * The platform decides when a window is opened.
 */
public final class SyncWindowAppCtrl {
    /** The time as seen by this class, replaced in tests. */
    interface Clock {
        long nanoTime();

        /** Waits using the monitor of {@code lock}, which is held by the caller. */
        void await(Object lock, long nanos) throws InterruptedException;

        Clock SYSTEM = new Clock() {
            @Override
            public long nanoTime() {
                return System.nanoTime();
            }

            @Override
            public void await(Object lock, long nanos) throws InterruptedException {
                TimeUnit.NANOSECONDS.timedWait(lock, nanos);
            }
        };
    }

    /**
     * @param peers   the number of other nodes met
     * @param problem why nothing could be synchronized, {@code null} if there was
     *                no
     *                problem
     */
    public record Result(Period period, int peers, String problem) {
    }

    private static final long CHECK_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** For passing on the acknowledgments. */
    private static final long GRACE_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Node node;
    private final NetworkAppCtrl networkCtrl;
    private final Clock clock;

    // guarded by this
    private boolean open;
    private boolean cancelled;

    public SyncWindowAppCtrl(Node node, NetworkAppCtrl networkCtrl) {
        this(node, networkCtrl, Clock.SYSTEM);
    }

    SyncWindowAppCtrl(Node node, NetworkAppCtrl networkCtrl, Clock clock) {
        this.node = node;
        this.networkCtrl = networkCtrl;
        this.clock = clock;
    }

    /**
     * Opens a window, and blocks until it is over.
     *
     * @param history the previous windows
     * @return {@code null} if a window is open already, or the time per day has
     *         been
     *         used up
     */
    public Result run(List<Period> history) {
        var start = Instant.now();
        var limit = SyncWindowRules.limit(start, history);
        synchronized (this) {
            if (open || limit.isZero())
                return null;
            open = true;
            cancelled = false;
        }
        long startNanos = clock.nanoTime();
        Set<PeerId> met = new HashSet<>();
        networkCtrl.request(this);
        try {
            var current = node.network();
            // when it was running before, peers could be waiting for the next attempt
            if (current != null && current.syncCtrl != null)
                current.syncCtrl.syncNow();
            awaitIdle(startNanos, limit, met);
            var network = node.network();
            if (network != null && !isCancelled()) {
                network.maintainLogNow();
                pause(GRACE_NANOS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            networkCtrl.release(this);
            synchronized (this) {
                open = false;
            }
        }
        var end = start.plusNanos(clock.nanoTime() - startNanos);
        return new Result(new Period(start, end), met.size(), networkCtrl.problem());
    }

    private void awaitIdle(long start, Duration limit, Set<PeerId> met) throws InterruptedException {
        long lastTransfer = start;
        while (!isCancelled() && node.blockedBy() == null) {
            long now = clock.nanoTime();
            var network = node.network();
            if (network != null) {
                met.addAll(network.peers());
                if (network.isTransferring())
                    lastTransfer = now;
            }
            if (!SyncWindowRules.staysOpen(Duration.ofNanos(now - start), Duration.ofNanos(now - lastTransfer),
                    limit))
                return;
            pause(CHECK_NANOS);
        }
    }

    private synchronized void pause(long nanos) throws InterruptedException {
        if (!cancelled)
            clock.await(this, nanos);
    }

    private synchronized boolean isCancelled() {
        return cancelled;
    }

    public synchronized boolean isOpen() {
        return open;
    }

    /** Ends the open window immediately. Its data is synchronized next time. */
    public synchronized void cancel() {
        cancelled = true;
        notifyAll();
    }
}
