package com.github.ruediste.p2psync.sync;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.node.NodeNetwork;
import com.github.ruediste.p2psync.proto.Sync.JoinSupplierProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.util.RetryDelayHelper;

/**
 * Decides when operations are retrieved from which node, see
 * {@code doc/core-concepts.md}. A single thread calls the {@link SyncService}
 * for one peer after the other. It cycles through all known peers, with a pause
 * after each cycle. Peers which became available or have changes are preferred.
 */
public final class SyncAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(SyncAppCtrl.class);

    /**
     * Why a peer is not used at the moment.
     *
     * @param invalid whether it sent invalid data, otherwise it could not be
     *                reached or the transfer failed
     * @param until   in terms of {@link System#nanoTime()}
     * @param error   shown to the user of the application
     */
    private record Skip(int attempts, boolean invalid, long until, String error) {
        boolean isActive() {
            return until - System.nanoTime() > 0;
        }
    }

    /**
     * What is known about a peer which was asked for its operations. Only used by
     * {@link #status}.
     */
    private static final class PeerState {
        /** The users of this node which are hosted by the peer as well. */
        final Set<UserId> hosted = new HashSet<>();
        /** Why the peer did not send the operations of a user. */
        final Map<UserId, String> rejections = new HashMap<>();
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
    private final Map<PeerId, PeerState> peerStates = new HashMap<>();
    /** When all operations of another node have last been retrieved. */
    private final Map<UserId, Instant> lastCompleted = new HashMap<>();
    /** The running transfer, {@code null} if nothing has been received yet. */
    private SyncStatus.Transfer transfer;
    private UserId transferUser;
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
     * not be reached before. Peers which sent invalid data are ignored for some
     * time.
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

    /**
     * Retrieves the operations of an imported user from any peer without waiting
     * for the next cycle.
     */
    public synchronized void userImported(UserId user) {
        // the user could have been removed before
        lastCompleted.remove(user);
        requested.addAll(network.peers());
        notifyAll();
    }

    /**
     * Retrieves the operations of all users from all known peers, also from those
     * which have been skipped due to a failure or invalid data. Does not wait for
     * it.
     *
     * @return the number of peers
     */
    public int syncNow() {
        Set<PeerId> peers = network.peers();
        peers.forEach(network.userProofs::forgetNotHosted);
        synchronized (this) {
            skips.clear();
            requested.addAll(peers);
            notifyAll();
        }
        return peers.size();
    }

    /**
     * Joins the unit of a user using any node, instead of waiting for the one which
     * has supplied it so far. What has been received is discarded once another node
     * starts sending.
     */
    public void switchSupplier(UserId user) {
        service.allowOtherSupplier(user);
        Set<PeerId> peers = network.peers();
        synchronized (this) {
            requested.addAll(peers);
            notifyAll();
        }
    }

    /** Processes the notification of another node that it has changes. */
    void unitChanged(PeerId peer, UnitChangedProto notification) {
        service.removeUserAfterLeaving(notification);
        if (service.isMissingOperations(notification))
            peerAvailable(peer);
    }

    // ------------------------------------------------------------------
    // Status
    // ------------------------------------------------------------------

    public SyncStatus status(UserId user) {
        // the node lock must not be requested while holding the one of this class
        return status(user, service.requiredSupplier(user));
    }

    private synchronized SyncStatus status(UserId user, Optional<JoinSupplierProto> supplier) {
        int nodes = 0;
        String problem = null;
        String otherProblem = null;
        for (PeerId peer : network.peers()) {
            PeerState state = peerStates.get(peer);
            Skip skip = skips.get(peer);
            String error = skip != null ? skip.error : state != null ? state.rejections.get(user) : null;
            if (error != null)
                error = "Node " + peer.toBase58() + ": " + error;
            if (state != null && state.hosted.contains(user)) {
                nodes++;
                if (error != null)
                    problem = error;
            } else if (state == null && error != null)
                otherProblem = error;
        }
        // the only node hosting the user could be one which cannot be reached
        if (nodes == 0)
            problem = otherProblem;
        return new SyncStatus(nodes, user.equals(transferUser) ? transfer : null, lastCompleted.get(user), problem,
                supplier.map(value -> lostSupplier(user, value)).orElse(null));
    }

    /**
     * Returns {@code null} if the supplier can be used, or has not been tried yet.
     */
    private SyncStatus.LostSupplier lostSupplier(UserId user, JoinSupplierProto supplier) {
        PeerId supplierId = new PeerId(supplier.getPeerId().toByteArray());
        Set<PeerId> peers = network.peers();
        PeerState state = peerStates.get(supplierId);
        boolean refused = state != null
                && (!state.hosted.contains(user) || state.rejections.containsKey(user));
        if (peers.contains(supplierId) && !skips.containsKey(supplierId) && !refused)
            return null;
        boolean otherAvailable = peers.stream().anyMatch(peer -> !peer.equals(supplierId)
                && !skips.containsKey(peer) && peerStates.containsKey(peer)
                && peerStates.get(peer).hosted.contains(user));
        return new SyncStatus.LostSupplier(
                supplier.getNodeName().isBlank() ? supplierId.toBase58() : supplier.getNodeName(), otherAvailable);
    }

    /** Keeps track of the state of a peer while retrieving its operations. */
    private final class PeerObserver implements RetrievalObserver {
        private final PeerId peer;

        PeerObserver(PeerId peer) {
            this.peer = peer;
        }

        @Override
        public boolean isStopped() {
            return SyncAppCtrl.this.isStopped();
        }

        @Override
        public void hosted(Set<UserId> users) {
            synchronized (SyncAppCtrl.this) {
                var state = new PeerState();
                state.hosted.addAll(users);
                peerStates.put(peer, state);
            }
        }

        @Override
        public void received(UserId user, int operations, long bytes) {
            synchronized (SyncAppCtrl.this) {
                transferUser = user;
                transfer = new SyncStatus.Transfer(operations, bytes);
            }
        }

        @Override
        public void finished(UserId user, SyncResult result) {
            synchronized (SyncAppCtrl.this) {
                endTransfer();
                PeerState state = peerStates.get(peer);
                switch (result.status()) {
                    case COMPLETED -> lastCompleted.put(user, Instant.now());
                    case NOT_HOSTED -> state.hosted.remove(user);
                    case UNIT_UNAVAILABLE -> state.rejections.put(user,
                            "The data of the user is not available there yet either");
                    case NOT_PROVEN -> state.rejections.put(user,
                            "It did not accept the proof that this node hosts the user");
                    case TRUNCATED -> state.rejections.put(user,
                            "It has removed changes which are missing on this node");
                    case PEER_REMOVED -> state.rejections.put(user,
                            "It has been removed from the nodes of the user, and has to join again");
                    case NODE_REMOVED -> state.rejections.put(user,
                            "This node has been removed from the nodes of the user, and joins again");
                    case INVALID, BUSY -> {
                        // the peer is skipped, or the operations are retrieved by someone else
                    }
                }
            }
        }
    }

    private void endTransfer() {
        transfer = null;
        transferUser = null;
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
                peerStates.keySet().retainAll(peers);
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
            if (service.retrieveAll(network.connect(peer), new PeerObserver(peer)))
                succeeded(peer);
            else
                skip(peer, true, "It sent invalid data");
        } catch (RuntimeException e) {
            if (isStopped())
                return;
            LOG.info("Synchronizing with peer {} failed: {}", peer, e.getMessage());
            LOG.debug("Synchronizing with peer {} failed", peer, e);
            skip(peer, false, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private synchronized void succeeded(PeerId peer) {
        skips.remove(peer);
        // not done yet if the user was removed during the transfer
        endTransfer();
    }

    private synchronized void skip(PeerId peer, boolean invalid, String error) {
        endTransfer();
        Skip previous = skips.get(peer);
        int attempts = previous == null ? 1 : previous.attempts + 1;
        skips.put(peer, new Skip(attempts, invalid, System.nanoTime() + RetryDelayHelper.after(attempts).toNanos(),
                error));
    }
}
