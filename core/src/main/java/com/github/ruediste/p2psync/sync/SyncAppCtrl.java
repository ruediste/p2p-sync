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

import com.github.ruediste.p2psync.device.DeviceNetwork;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.util.AppThreads;
import com.github.ruediste.p2psync.util.RetryDelayHelper;

/**
 * Decides when operations are retrieved from which device, see
 * {@code doc/core-concepts.md}. A single thread calls the {@link SyncService}
 * for one peer after the other. It cycles through all known peers, with a pause
 * after each cycle. Peers which became available or have changes are preferred.
 */
public final class SyncAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(SyncAppCtrl.class);
    /**
     * After this time, the transfer of units other than those of profiles is
     * interrupted, so the other peers are used as well.
     */
    private static final long MAX_TRANSFER_NANOS = TimeUnit.MINUTES.toNanos(1);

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
        /** The units of this device which are hosted by the peer as well. */
        final Set<FullGuid> hosted = new HashSet<>();
        /** Why the peer did not send the operations of a unit. */
        final Map<FullGuid, String> rejections = new HashMap<>();
        /** The units this device cannot join using the peer before it is updated. */
        final Set<FullGuid> joinOutdated = new HashSet<>();
        /** Which participants of the units the peer is, as far as it has told so. */
        final Map<FullGuid, ParticipantId> participants = new HashMap<>();
    }

    private final DeviceNetwork network;
    private final SyncService service;
    private final long intervalNanos;
    private final Thread thread;

    // guarded by this
    /** The peers to be used next, in this order. */
    private final Set<PeerId> requested = new LinkedHashSet<>();
    /** The remaining peers of the current cycle. */
    private final Queue<PeerId> cycle = new ArrayDeque<>();
    /**
     * The peers with changes of a profile. Transfers of other units are interrupted
     * for
     * them.
     */
    private final Set<PeerId> urgent = new HashSet<>();
    private boolean lastWasRequested;
    private long nextCycleAt = System.nanoTime();
    private final Map<PeerId, Skip> skips = new HashMap<>();
    private final Map<PeerId, PeerState> peerStates = new HashMap<>();
    /** When all operations of another device have last been retrieved. */
    private final Map<FullGuid, Instant> lastCompleted = new HashMap<>();
    /** The running transfer, {@code null} if nothing has been received yet. */
    private SyncStatus.Transfer transfer;
    private FullGuid transferUnit;
    private boolean stopped;

    /** @param interval the pause between two cycles */
    public SyncAppCtrl(DeviceNetwork network, SyncService service, Duration interval) {
        this.network = network;
        this.service = service;
        intervalNanos = interval.toNanos();
        thread = AppThreads.unstarted("sync", this::run);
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
     * Waits a moment for the thread to end. It does not access the device after the
     * device was closed.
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
     * Has to be called when a peer was discovered, or connected to this device.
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
     * Retrieves the operations of an imported profile from any peer without waiting
     * for the next cycle.
     */
    public synchronized void profileImported(ProfileId profile) {
        // the profile could have been removed before
        lastCompleted.remove(ProfileSyncUnit.syncUnitId(profile));
        requested.addAll(network.peers());
        notifyAll();
    }

    /**
     * Has to be called when this device joins further units. Retrieves them without
     * waiting for the next cycle.
     */
    public synchronized void unitsAdded() {
        requested.addAll(network.peers());
        notifyAll();
    }

    /**
     * Retrieves the operations of all units from all known peers, also from those
     * which have been skipped due to a failure or invalid data. Does not wait for
     * it.
     *
     * @return the number of peers
     */
    public int syncNow() {
        Set<PeerId> peers = network.peers();
        peers.forEach(network.profileProofs::forgetNotHosted);
        synchronized (this) {
            skips.clear();
            requested.addAll(peers);
            notifyAll();
        }
        return peers.size();
    }

    /**
     * Joins a unit using any device, instead of waiting for the one which
     * has supplied it so far. What has been received is discarded once another device
     * starts sending.
     */
    public void switchSupplier(FullGuid unit) {
        service.allowOtherSupplier(unit);
        Set<PeerId> peers = network.peers();
        synchronized (this) {
            requested.addAll(peers);
            notifyAll();
        }
    }

    /** Processes the notification of another device that it has changes. */
    void unitChanged(PeerId peer, UnitChangedProto notification) {
        service.removeAfterLeaving(notification);
        if (!service.isMissingOperations(notification))
            return;
        peerAvailable(peer);
        if (service.isProfileUnit(notification))
            synchronized (this) {
                if (requested.contains(peer))
                    urgent.add(peer);
            }
    }

    // ------------------------------------------------------------------
    // Status
    // ------------------------------------------------------------------

    /** The status of the sync unit of a profile. */
    public SyncStatus status(ProfileId profile) {
        return status(ProfileSyncUnit.syncUnitId(profile));
    }

    public SyncStatus status(FullGuid unit) {
        // the device lock must not be requested while holding the one of this class
        return status(unit, service.requiredSupplier(unit));
    }

    private synchronized SyncStatus status(FullGuid unit, Optional<JoinSupplierProto> supplier) {
        int devices = 0;
        String problem = null;
        String otherProblem = null;
        boolean joinOutdated = false;
        for (PeerId peer : network.peers()) {
            PeerState state = peerStates.get(peer);
            Skip skip = skips.get(peer);
            String error = skip != null ? skip.error : state != null ? state.rejections.get(unit) : null;
            if (error != null)
                error = "Device " + peer.toBase58() + ": " + error;
            joinOutdated |= state != null && state.joinOutdated.contains(unit);
            if (state != null && state.hosted.contains(unit)) {
                devices++;
                if (error != null)
                    problem = error;
            } else if (state == null && error != null)
                otherProblem = error;
        }
        // the only device hosting the unit could be one which cannot be reached
        if (devices == 0)
            problem = otherProblem;
        return new SyncStatus(devices, unit.equals(transferUnit) ? transfer : null, lastCompleted.get(unit), problem,
                supplier.map(value -> lostSupplier(unit, value)).orElse(null), joinOutdated);
    }

    /** Which participants of the units a peer is. Empty if it is not known (yet). */
    public synchronized Map<FullGuid, ParticipantId> participants(PeerId peer) {
        PeerState state = peerStates.get(peer);
        return state == null ? Map.of() : Map.copyOf(state.participants);
    }

    /**
     * Returns {@code null} if the supplier can be used, or has not been tried yet.
     */
    private SyncStatus.LostSupplier lostSupplier(FullGuid unit, JoinSupplierProto supplier) {
        PeerId supplierId = new PeerId(supplier.getPeerId().toByteArray());
        Set<PeerId> peers = network.peers();
        PeerState state = peerStates.get(supplierId);
        boolean refused = state != null
                && (!state.hosted.contains(unit) || state.rejections.containsKey(unit));
        if (peers.contains(supplierId) && !skips.containsKey(supplierId) && !refused)
            return null;
        boolean otherAvailable = peers.stream().anyMatch(peer -> !peer.equals(supplierId)
                && !skips.containsKey(peer) && peerStates.containsKey(peer)
                && peerStates.get(peer).hosted.contains(unit));
        return new SyncStatus.LostSupplier(
                supplier.getDeviceName().isBlank() ? supplierId.toBase58() : supplier.getDeviceName(), otherAvailable);
    }

    /** Keeps track of the state of a peer while retrieving its operations. */
    private final class PeerObserver implements RetrievalObserver {
        private final PeerId peer;
        private final long start = System.nanoTime();

        PeerObserver(PeerId peer) {
            this.peer = peer;
        }

        @Override
        public boolean isStopped() {
            return SyncAppCtrl.this.isStopped();
        }

        @Override
        public boolean hasToYield() {
            synchronized (SyncAppCtrl.this) {
                return stopped || !urgent.isEmpty() || System.nanoTime() - start > MAX_TRANSFER_NANOS;
            }
        }

        @Override
        public void hosted(Set<FullGuid> units) {
            synchronized (SyncAppCtrl.this) {
                var state = new PeerState();
                state.hosted.addAll(units);
                PeerState previous = peerStates.put(peer, state);
                if (previous != null)
                    state.participants.putAll(previous.participants);
                state.participants.keySet().retainAll(units);
            }
        }

        @Override
        public void participant(FullGuid unit, ParticipantId participant) {
            synchronized (SyncAppCtrl.this) {
                PeerState state = peerStates.get(peer);
                if (state != null)
                    state.participants.put(unit, participant);
            }
        }

        @Override
        public void received(FullGuid unit, int operations, long bytes) {
            synchronized (SyncAppCtrl.this) {
                transferUnit = unit;
                transfer = new SyncStatus.Transfer(operations, bytes);
            }
        }

        @Override
        public void finished(FullGuid unit, SyncResult result) {
            synchronized (SyncAppCtrl.this) {
                endTransfer();
                PeerState state = peerStates.get(peer);
                switch (result.status()) {
                    case COMPLETED -> lastCompleted.put(unit, Instant.now());
                    case NOT_HOSTED -> state.hosted.remove(unit);
                    case UNIT_UNAVAILABLE -> state.rejections.put(unit,
                            "The data is not available there yet either");
                    case NOT_PROVEN -> state.rejections.put(unit,
                            "It did not accept the proof that this device hosts the profile");
                    case TRUNCATED -> state.rejections.put(unit,
                            "It has removed changes which are missing on this device");
                    case PEER_REMOVED -> state.rejections.put(unit,
                            "It has been removed from the devices, and has to join again");
                    case PARTICIPANT_REMOVED -> state.rejections.put(unit,
                            "This device has been removed from the devices, and joins again");
                    case PROFILE_REMOVED -> state.rejections.put(unit,
                            "The profile does not have access anymore");
                    case UPDATE_REQUIRED -> state.joinOutdated.add(unit);
                    case INVALID, BUSY, MERGE_REQUIRED -> {
                        // the peer is skipped, the operations are retrieved by someone else, or later
                    }
                }
            }
        }
    }

    private void endTransfer() {
        transfer = null;
        transferUnit = null;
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
                urgent.remove(peer);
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
        } catch (SyncService.TransferYieldedException e) {
            yielded(peer);
        } catch (RuntimeException e) {
            if (isStopped())
                return;
            LOG.info("Synchronizing with peer {} failed: {}", peer, e.getMessage());
            LOG.debug("Synchronizing with peer {} failed", peer, e);
            skip(peer, false, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** The rest is transferred after the more urgent ones. */
    private synchronized void yielded(PeerId peer) {
        succeeded(peer);
        // at the end, also if it was requested in the meantime for another reason
        if (!urgent.contains(peer)) {
            requested.remove(peer);
            requested.add(peer);
        }
    }

    private synchronized void succeeded(PeerId peer) {
        skips.remove(peer);
        // not done yet if the unit was removed during the transfer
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
