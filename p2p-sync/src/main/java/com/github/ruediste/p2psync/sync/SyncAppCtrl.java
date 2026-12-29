package com.github.ruediste.p2psync.sync;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.node.NodeNetwork;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.util.RetryDelayHelper;

/**
 * Decides when operations are retrieved from which node, see
 * {@code doc/core-concepts.md}. A single thread calls the {@link SyncService}
 * for one
 * peer after the other. It cycles through all known peers, with a pause after
 * each
 * cycle. Peers which became available or have changes are preferred.
 */
public final class SyncAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(SyncAppCtrl.class);

    /**
     * Why a peer is not used at the moment.
     *
     * @param invalid whether it sent invalid data, otherwise it could not be
     *                reached or
     *                the transfer failed
     * @param until   in terms of {@link System#nanoTime()}
     */
    private record Skip(int attempts, boolean invalid, long until) {
        boolean isActive() {
            return until - System.nanoTime() > 0;
        }
    }

    private final NodeNetwork network;
    private final SyncService service;
    private final long intervalNanos;
    private final Thread thread;

    // guarded by this
    /** The peers to be used next, in this order. */
    private final Set<PeerId> requested = new LinkedHashSet<>();
    /** The remaining peers of the current cycle. */
    private final Queue<PeerId> cycle = new ArrayDeque<>();
    private boolean lastWasRequested;
    private long nextCycleAt = System.nanoTime();
    private final Map<PeerId, Skip> skips = new HashMap<>();
    private boolean stopped;

    /** @param interval the pause between two cycles */
    public SyncAppCtrl(NodeNetwork network, SyncService service, Duration interval) {
        this.network = network;
        this.service = service;
        intervalNanos = interval.toNanos();
        thread = Thread.ofVirtual().name("sync").unstarted(this::run);
    }

    public void start() {
        thread.start();
    }

    /** A running transfer ends when the network is stopped. */
    public synchronized void stop() {
        stopped = true;
        notifyAll();
    }

    /**
     * Waits a moment for the thread to end. It does not access the node after the
     * node was closed.
     */
    public void awaitStopped() {
        try {
            thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    // ------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------

    /**
     * Has to be called when a peer was discovered, or connected to this node.
     * Retrieves its operations without waiting for the next cycle, also if it could
     * not
     * be reached before. Peers which sent invalid data are ignored for some time.
     */
    public synchronized void peerAvailable(PeerId peer) {
        Skip skip = skips.get(peer);
        if (skip != null && skip.invalid) {
            if (skip.isActive())
                return;
        } else
            skips.remove(peer);
        requested.add(peer);
        notifyAll();
    }

    /** Retrieves the operations of an imported user from any peer without waiting for the next cycle. */
    public synchronized void userImported() {
        requested.addAll(network.peers());
        notifyAll();
    }

    /** Processes the notification of another node that it has changes. */
    void unitChanged(PeerId peer, UnitChangedProto notification) {
        if (service.isMissingOperations(notification))
            peerAvailable(peer);
    }

    // ------------------------------------------------------------------
    // Thread
    // ------------------------------------------------------------------

    private void run() {
        try {
            // the application could have been closed before merging them
            service.mergeAll();
        } catch (RuntimeException e) {
            if (!isStopped())
                LOG.warn("Merging failed", e);
        }
        PeerId peer;
        while ((peer = nextPeer()) != null)
            retrieve(peer);
    }

    /**
     * Waits until operations should be retrieved. Returns {@code null} if stopped.
     */
    private synchronized PeerId nextPeer() {
        while (!stopped) {
            long now = System.nanoTime();
            if (cycle.isEmpty() && nextCycleAt - now <= 0) {
                var peers = network.peers();
                cycle.addAll(peers);
                nextCycleAt = now + intervalNanos;
                skips.entrySet().removeIf(entry -> !peers.contains(entry.getKey()) && !entry.getValue().isActive());
            }
            // alternates, so peers with many changes do not prevent using the others
            var queue = requested.isEmpty() || lastWasRequested && !cycle.isEmpty() ? cycle : requested;
            var iterator = queue.iterator();
            if (iterator.hasNext()) {
                PeerId peer = iterator.next();
                iterator.remove();
                lastWasRequested = queue == requested;
                // the pause starts at the end of the cycle
                if (queue == cycle)
                    nextCycleAt = now + intervalNanos;
                Skip skip = skips.get(peer);
                if (skip == null || !skip.isActive())
                    return peer;
                continue;
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, nextCycleAt - now);
            } catch (InterruptedException e) {
                return null;
            }
        }
        return null;
    }

    private void retrieve(PeerId peer) {
        try {
            if (service.retrieveAll(network.connect(peer), this::isStopped))
                succeeded(peer);
            else
                skip(peer, true);
        } catch (RuntimeException e) {
            if (isStopped())
                return;
            LOG.info("Synchronizing with peer {} failed: {}", peer, e.getMessage());
            LOG.debug("Synchronizing with peer {} failed", peer, e);
            skip(peer, false);
        }
    }

    private synchronized void succeeded(PeerId peer) {
        skips.remove(peer);
    }

    private synchronized void skip(PeerId peer, boolean invalid) {
        Skip previous = skips.get(peer);
        int attempts = previous == null ? 1 : previous.attempts + 1;
        skips.put(peer, new Skip(attempts, invalid, System.nanoTime() + RetryDelayHelper.after(attempts).toNanos()));
    }
}
