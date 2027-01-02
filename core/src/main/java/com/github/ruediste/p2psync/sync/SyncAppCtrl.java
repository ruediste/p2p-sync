package com.github.ruediste.p2psync.sync;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.function.Predicate;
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
import com.github.ruediste.p2psync.util.LoggedError;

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

    /** How often the times up to which the devices have received changes are written. */
    private static final long WRITE_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(10);

    /**
     * Why a peer did not send the operations of a unit.
     *
     * @param kind {@code null} if this is not a problem, but only a question of time
     */
    private record Rejection(SyncProblem.Kind kind, Instant at, String text) {
    }

    /**
     * What is known about a peer which was asked for its operations. Only used by
     * {@link #status}.
     */
    private static final class PeerState {
        /** The units of this device which are hosted by the peer as well. */
        final Set<FullGuid> hosted = new HashSet<>();
        /** Why the peer did not send the operations of a unit. */
        final Map<FullGuid, Rejection> rejections = new HashMap<>();
        /** Those of an earlier cycle whose units have not been requested again yet. */
        final Set<FullGuid> earlierRejections = new HashSet<>();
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
    private final SyncProblems problems;
    private final Map<PeerId, PeerState> peerStates = new HashMap<>();
    /** When all operations of another device have last been retrieved. */
    private final Map<FullGuid, Instant> lastCompleted = new HashMap<>();
    /** The running transfer, {@code null} if nothing has been received yet. */
    private SyncStatus.Transfer transfer;
    private FullGuid transferUnit;
    private PeerId transferPeer;
    private boolean stopped;

    /** @param interval the pause between two cycles. Peers which failed are not skipped for longer */
    public SyncAppCtrl(DeviceNetwork network, SyncService service, Duration interval) {
        this.network = network;
        this.service = service;
        intervalNanos = interval.toNanos();
        problems = new SyncProblems(false,
                interval.compareTo(SyncProblems.RETRY_DELAY) < 0 ? interval : SyncProblems.RETRY_DELAY);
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
        if (problems.isInvalid(peer))
            return;
        problems.retry(peer);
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
            problems.retryAll();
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
            SyncProblem failure = problems.problem(peer);
            Rejection rejection = state != null ? state.rejections.get(unit) : null;
            String error = failure != null ? failure.details() : rejection != null ? rejection.text : null;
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

    /** The status of each known peer. */
    public Map<PeerId, PeerSyncStatus> peerStatus() {
        return peerStatus(unit -> true);
    }

    /** Like {@link #peerStatus()}, without the problems which only concern other units. */
    public Map<PeerId, PeerSyncStatus> peerStatus(FullGuid unit) {
        return peerStatus(unit::equals);
    }

    private synchronized Map<PeerId, PeerSyncStatus> peerStatus(Predicate<FullGuid> units) {
        var result = new HashMap<PeerId, PeerSyncStatus>();
        for (PeerId peer : network.peers()) {
            PeerState state = peerStates.get(peer);
            SyncProblem problem = problems.problem(peer);
            if (problem == null && state != null)
                problem = state.rejections.entrySet().stream().filter(entry -> units.test(entry.getKey()))
                        .map(Map.Entry::getValue).filter(rejection -> rejection.kind != null)
                        .min(Comparator.comparing(Rejection::at))
                        .map(rejection -> new SyncProblem(rejection.kind, false, rejection.at, null, rejection.text))
                        .orElse(null);
            boolean transferring = peer.equals(transferPeer);
            result.put(peer, new PeerSyncStatus(state == null ? Map.of() : Map.copyOf(state.participants),
                    transferring ? transferUnit : null, transferring ? transfer : null, problem));
        }
        return result;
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
        if (peers.contains(supplierId) && !problems.hasFailed(supplierId) && !refused)
            return null;
        boolean otherAvailable = peers.stream().anyMatch(peer -> !peer.equals(supplierId)
                && !problems.hasFailed(peer) && peerStates.containsKey(peer)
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
                if (previous != null) {
                    state.participants.putAll(previous.participants);
                    // until the units have been requested again
                    state.rejections.putAll(previous.rejections);
                    state.rejections.keySet().retainAll(units);
                    state.earlierRejections.addAll(state.rejections.keySet());
                }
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
                transferPeer = peer;
                transfer = new SyncStatus.Transfer(operations, bytes);
            }
        }

        @Override
        public void finished(FullGuid unit, SyncResult result) {
            synchronized (SyncAppCtrl.this) {
                endTransfer();
                PeerState state = peerStates.get(peer);
                Rejection previous = state.rejections.remove(unit);
                state.earlierRejections.remove(unit);
                switch (result.status()) {
                    case COMPLETED -> lastCompleted.put(unit, Instant.now());
                    case NOT_HOSTED -> state.hosted.remove(unit);
                    case UNIT_UNAVAILABLE -> reject(state, unit, previous, null,
                            "The data is not available there yet either");
                    case NOT_PROVEN -> reject(state, unit, previous, SyncProblem.Kind.NOT_ACCEPTED,
                            "It did not accept the proof that this device hosts the profile");
                    case TRUNCATED -> reject(state, unit, previous, SyncProblem.Kind.MISSING_CHANGES,
                            "It has removed changes which are missing on this device");
                    case PEER_REMOVED -> reject(state, unit, previous, SyncProblem.Kind.OTHER_DEVICE_REMOVED,
                            "It has been removed from the devices, and has to join again");
                    case PARTICIPANT_REMOVED -> reject(state, unit, previous, SyncProblem.Kind.THIS_DEVICE_REMOVED,
                            "This device has been removed from the devices, and joins again");
                    case PROFILE_REMOVED -> reject(state, unit, previous, SyncProblem.Kind.NO_ACCESS,
                            "The profile does not have access anymore");
                    case UPDATE_REQUIRED -> state.joinOutdated.add(unit);
                    case INVALID, BUSY, MERGE_REQUIRED -> {
                        // the peer is skipped, the operations are retrieved by someone else, or later
                    }
                }
            }
        }
    }

    private static void reject(PeerState state, FullGuid unit, Rejection previous, SyncProblem.Kind kind, String text) {
        boolean repeated = previous != null && previous.kind == kind;
        state.rejections.put(unit, new Rejection(kind, repeated ? previous.at : Instant.now(), text));
    }

    private void endTransfer() {
        transfer = null;
        transferUnit = null;
        transferPeer = null;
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
        long writtenAt = System.nanoTime();
        while ((peer = nextPeer()) != null) {
            retrieve(peer);
            if (System.nanoTime() - writtenAt > WRITE_INTERVAL_NANOS) {
                writtenAt = System.nanoTime();
                writeReception();
            }
        }
    }

    /**
     * Waits until operations should be retrieved. Returns {@code null} if stopped.
     */
    private synchronized PeerId nextPeer() {
        while (!stopped) {
            long now = System.nanoTime();
            var peers = network.peers();
            if (cycle.isEmpty() && nextCycleAt - now <= 0) {
                cycle.addAll(peers);
                nextCycleAt = now + intervalNanos;
                problems.retain(peers);
                peerStates.keySet().retainAll(peers);
            }
            // the cycle could have passed just before
            requested.addAll(problems.due(peers));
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
                if (!problems.isSkipped(peer))
                    return peer;
                continue;
            }
            try {
                TimeUnit.NANOSECONDS.timedWait(this, Math.min(nextCycleAt - now, problems.nanosUntilDue(peers)));
            } catch (InterruptedException e) {
                return null;
            }
        }
        return null;
    }

    private void writeReception() {
        try {
            network.writeReception();
        } catch (RuntimeException e) {
            if (!isStopped())
                LOG.warn("Writing the reception tables failed", e);
        }
    }

    private void retrieve(PeerId peer) {
        // the other device could have left the network, or have been started again
        if (!retrieve(peer, true))
            retrieve(peer, false);
    }

    /**
     * @param reconnect whether to return if the connection was lost, instead of reporting a
     *                  failure
     * @return {@code false} if the connection was lost
     */
    private boolean retrieve(PeerId peer, boolean reconnect) {
        // until connected
        var kind = SyncProblem.Kind.UNREACHABLE;
        try {
            var connection = network.connect(peer);
            kind = SyncProblem.Kind.TRANSFER_FAILED;
            if (wasUnreachable(peer))
                network.reachableAgain(peer);
            boolean valid;
            try {
                valid = service.retrieveAll(connection, new PeerObserver(peer));
            } finally {
                // also after retrieving some of the units only
                if (!isStopped() && !connection.muxerSession().isClosed())
                    network.exchangeReception(connection);
            }
            if (valid)
                succeeded(peer);
            else
                invalid(peer);
        } catch (SyncService.TransferYieldedException e) {
            yielded(peer);
        } catch (RuntimeException e) {
            if (isStopped())
                return true;
            if (reconnect && kind == SyncProblem.Kind.TRANSFER_FAILED && !network.checkConnections(peer)) {
                LOG.info("Lost the connection to peer {}: {}", peer, new LoggedError(e));
                connectionLost();
                return false;
            }
            LOG.info("Synchronizing with peer {} failed: {}", peer, new LoggedError(e));
            LOG.debug("Synchronizing with peer {} failed", peer, e);
            failed(peer, kind, e);
        }
        return true;
    }

    private synchronized boolean wasUnreachable(PeerId peer) {
        var problem = problems.problem(peer);
        return problem != null && problem.kind() == SyncProblem.Kind.UNREACHABLE;
    }

    private synchronized void connectionLost() {
        endTransfer();
    }

    /** The rest is transferred after the more urgent ones. */
    private synchronized void yielded(PeerId peer) {
        problems.succeeded(peer);
        endTransfer();
        // at the end, also if it was requested in the meantime for another reason
        if (!urgent.contains(peer)) {
            requested.remove(peer);
            requested.add(peer);
        }
    }

    private synchronized void succeeded(PeerId peer) {
        problems.succeeded(peer);
        PeerState state = peerStates.get(peer);
        if (state != null)
            state.rejections.keySet().removeAll(state.earlierRejections);
        // not done yet if the unit was removed during the transfer
        endTransfer();
    }

    private synchronized void invalid(PeerId peer) {
        endTransfer();
        problems.skip(peer, SyncProblem.Kind.INVALID_DATA, "It sent invalid data");
    }

    private synchronized void failed(PeerId peer, SyncProblem.Kind kind, RuntimeException e) {
        endTransfer();
        if (network.peers().contains(peer))
            problems.skip(peer, kind, e);
        else
            problems.forget(peer);
    }
}
