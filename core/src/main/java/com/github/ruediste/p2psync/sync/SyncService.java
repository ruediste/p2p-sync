package com.github.ruediste.p2psync.sync;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.PartTransferHelper;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.proto.Sync.AuthorProgressProto;
import com.github.ruediste.p2psync.proto.Sync.IncompleteOperationProto;
import com.github.ruediste.p2psync.proto.Sync.OperationChunkProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.proto.Sync.SyncStartProto;
import com.github.ruediste.p2psync.proto.Reception.ReceivedUntilProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.proto.Unit.OperationReceiveStateProto;
import com.github.ruediste.p2psync.proto.Unit.SignedOperationProto;
import com.github.ruediste.p2psync.proto.Unit.UnitRequirementProto;
import com.github.ruediste.p2psync.reception.ReceptionService;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.sync.SyncResult.Status;
import com.github.ruediste.p2psync.util.Event;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * Retrieves the operations this device is missing from other devices, see
 * {@code doc/core-concepts.md}, and merges them. Units which are not available
 * yet, such as those of imported profiles, are joined before, using the
 * {@link JoinService}. The operations are
 * verified and stored first.
 * {@link SyncAppCtrl} decides when this happens. The counterpart on the other
 * device is the {@link SyncResponseService}.
 *
 * <p>
 * The device lock is only held to write a limited amount of data. It must not be
 * held when calling this service.
 */
public final class SyncService {
    private static final Logger LOG = LoggerFactory.getLogger(SyncService.class);
    /** The received data is written once this amount has been reached. */
    private static final int WRITE_BYTES = 1024 * 1024;
    /** Limits the changes per transaction if the operations are small. */
    private static final int MAX_CHANGES = 1000;
    /** How many operations are merged per transaction. */
    private static final int MERGE_OPERATIONS = 200;
    /** How many operations are examined per transaction when truncating. */
    private static final int TRUNCATE_OPERATIONS = 200;
    /** Between two merges while operations are being received. */
    private static final long MERGE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);
    /**
     * The minimum time until the next merge, relative to the duration of the last
     * one. Each merge can apply many later operations again, so the transfer would
     * otherwise hardly make any progress.
     */
    private static final int MERGE_PAUSE_FACTOR = 5;

    private final Device device;
    private final ProfileProofProtocol profileProofs;
    private final SyncProtocol protocol;
    private final JoinService joinService;
    /**
     * Triggered with the id of a unit after its operations have been merged, or it
     * became available, on the merging thread. The listeners must not block.
     */
    public final Event<FullGuid> merged = new Event<>();
    private final ReceptionService reception;

    public SyncService(Device device, ProfileProofProtocol profileProofs, SyncProtocol protocol,
            JoinService joinService) {
        this.device = device;
        this.profileProofs = profileProofs;
        this.protocol = protocol;
        this.joinService = joinService;
        reception = new ReceptionService(device);
    }

    // ------------------------------------------------------------------
    // All units
    // ------------------------------------------------------------------

    /**
     * Retrieves and merges the missing operations of all units for which the device
     * at the other end of the connection hosts a profile. The units of profiles come
     * first,
     * so messages do not have to wait for large folders.
     *
     * @return false if the other device sent invalid data and should not be used for
     *         some time
     * @throws RuntimeException if the transfer was interrupted. The operations
     *                          received completely have been merged.
     */
    boolean retrieveAll(Connection connection, RetrievalObserver observer) {
        // the order of the types is the one of their priority
        var units = new LinkedHashMap<FullGuid, Set<ProfileId>>();
        device.read(() -> device.allUnits().sorted(Comparator.comparing(unit -> unit.type)).toList())
                .forEach(unit -> units.put(unit.id, device.read(unit::supplyingProfiles)));
        // asks for all profiles at once
        Set<ProfileId> hosted = profileProofs.hostedProfiles(connection,
                units.values().stream().flatMap(Set::stream).collect(Collectors.toSet()));
        units.values().removeIf(profiles -> Collections.disjoint(profiles, hosted));
        observer.hosted(Set.copyOf(units.keySet()));
        for (FullGuid id : units.keySet()) {
            if (observer.isStopped())
                break;
            if (!retrieveAndMerge(connection, id, observer, true))
                return false;
        }
        return true;
    }

    /** Ends a transfer, see {@link RetrievalObserver#hasToYield()}. */
    static final class TransferYieldedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TransferYieldedException() {
            super("The transfer has been interrupted for a more urgent one", null, false, false);
        }
    }

    private static void yieldIfNecessary(OperationBasedSyncUnit<?> unit, RetrievalObserver observer) {
        if (unit.type != SyncUnitType.PROFILE && observer.hasToYield())
            throw new TransferYieldedException();
    }

    /**
     * @param canRejoin whether to join again if this device has been removed. Only
     *                  done once, as a faulty device could reject each request.
     */
    private boolean retrieveAndMerge(Connection connection, FullGuid id, RetrievalObserver observer,
            boolean canRejoin) {
        OperationBasedSyncUnit<?> unit = device.read(() -> device.findAnyUnit(id));
        if (unit == null)
            return true;
        if (device.read(unit::hasLeft)) {
            // Another device could have left concurrently, so this one might have to remain.
            // Devices which know that this one has left reject the request
            var status = retrieve(connection, id).status();
            merge(id);
            // the other device knows that the profile has left, so it has all operations
            if (status == Status.PROFILE_REMOVED && unit.type != SyncUnitType.PROFILE)
                removeLeft(unit);
            return status != Status.INVALID;
        }
        var remote = ByteString.copyFrom(connection.secureSession().getRemoteId().getBytes());
        if (requiredSupplier(id).filter(supplier -> !supplier.getPeerId().equals(remote)).isPresent())
            return true;
        SyncResult result;
        try {
            if (device.read(unit::isJoining)) {
                result = joinService.join(connection, unit, bytes -> {
                    observer.received(id, 0, bytes);
                    yieldIfNecessary(unit, observer);
                });
                if (result.status() == Status.PARTICIPANT_REMOVED && canRejoin)
                    return rejoin(connection, unit, observer);
                if (result.status() != Status.COMPLETED) {
                    observer.finished(id, result);
                    return result.status() != Status.INVALID;
                }
            }
            var nextMerge = new AtomicLong(System.nanoTime() + MERGE_INTERVAL_NANOS);
            WriteListener listener = (operations, bytes, keepAlive) -> {
                observer.received(id, operations, bytes);
                long start = System.nanoTime();
                if (start - nextMerge.get() > 0) {
                    merge(id, keepAlive);
                    long end = System.nanoTime();
                    nextMerge.set(end + Math.max(MERGE_INTERVAL_NANOS, (end - start) * MERGE_PAUSE_FACTOR));
                }
                yieldIfNecessary(unit, observer);
            };
            // each transfer receives at least one operation, unless it is the last one
            while ((result = retrieve(connection, id, listener, participant -> observer.participant(id, participant)))
                    .status() == Status.MERGE_REQUIRED)
                merge(id);
        } catch (RuntimeException e) {
            // not a failure of the other device
            if (device.read(() -> device.findAnyUnit(id)) != unit)
                return true;
            merge(id);
            throw e;
        }
        merge(id);
        SyncResult answer = result;
        boolean removed = result.status() == Status.PARTICIPANT_REMOVED || device.read(unit::isRemoved);
        boolean outdated = removed && device.read(() -> unit.isOutdated(answer));
        // If the device is removed, but not the profile, a profile has access. Folders and
        // photos are excluded even then, so nothing is changed anymore while checking
        // whether the user has to be asked before joining again
        if (result.status() == Status.PROFILE_REMOVED
                || result.status() != Status.PARTICIPANT_REMOVED && device.read(unit::isExcludedByState)
                || (unit.type != SyncUnitType.PROFILE || outdated) && device.read(() -> unit.canRejoin(answer)))
            exclude(unit);
        if (device.read(unit::isExcluded)) {
            updateExclusion(unit, result);
            // the changes to a profile are lost without asking, also if it does not have to wait
            if (canRejoin && !outdated && device.read(() -> unit.canRejoin(answer)
                    && (unit.type == SyncUnitType.PROFILE || !unit.needsReplacementConfirmation())))
                return rejoin(connection, unit, observer);
            removeObsoleteHistory(unit);
            if (device.read(unit::isExcluded)) {
                observer.finished(id, result);
                return result.status() != Status.INVALID;
            }
        }
        if (canRejoin && removed && !outdated)
            return rejoin(connection, unit, observer);
        if (result.status() == Status.COMPLETED)
            completeJoining(unit);
        removePreviousIds(unit);
        observer.finished(id, result);
        LOG.debug("Synchronized unit {} with peer {}: {}", id, connection.secureSession().getRemoteId(), result);
        return result.status() != Status.INVALID;
    }

    /**
     * Makes the sync unit available if it was being joined. Everything the other
     * device had when the transfer started has been merged, so the state is as
     * complete as there. This includes the operation adding this device, which the
     * other device recorded or received before, see {@link JoinService}.
     */
    private void completeJoining(OperationBasedSyncUnit<?> unit) {
        boolean completed = device.read(unit::isJoining) && device.modifySilently(() -> {
            if (device.findAnyUnit(unit.id) != unit)
                return false; // removed in the meantime
            if (!unit.participantStore.isActive(unit.participantId))
                return false;
            unit.completeJoining();
            // the application could have been updated since this device was added
            if (unit.needsVersionAnnouncement())
                unit.announceVersion();
            return true;
        });
        if (!completed)
            return;
        LOG.info("Joined the sync unit {}", unit.id);
        device.changed.trigger(device);
        // the messages have been merged before, but could not be delivered
        merged.trigger(unit.id);
    }

    /** See {@link OperationBasedSyncUnit#isExcluded()}. */
    private void exclude(OperationBasedSyncUnit<?> unit) {
        if (device.read(() -> unit.isJoining() || unit.isExcluded()))
            return;
        LOG.info("This device does not take part in the sync unit {} anymore", unit.id);
        device.modify(unit::exclude);
    }

    /** See {@link OperationBasedSyncUnit#exclusionAfter}. */
    private void updateExclusion(OperationBasedSyncUnit<?> unit, SyncResult result) {
        // usually, nothing changes
        if (device.read(() -> unit.exclusionAfter(result).equals(unit.exclusion())))
            return;
        device.modify(() -> {
            if (device.findAnyUnit(unit.id) == unit)
                unit.setExclusion(unit.exclusionAfter(result));
        });
    }

    /** See {@link OperationBasedSyncUnit#removeObsoleteHistory}. */
    private void removeObsoleteHistory(OperationBasedSyncUnit<?> unit) {
        if (!device.read(unit::hasObsoleteHistory))
            return;
        // ends if the unit is removed
        while (device.modifySilently(
                () -> device.findAnyUnit(unit.id) == unit && unit.removeObsoleteHistory(TRUNCATE_OPERATIONS)))
            // see merge()
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }

    /**
     * Joins a unit again, if possible using the device which knows that this one was
     * removed, see {@link OperationBasedSyncUnit#rejoin}.
     */
    private boolean rejoin(Connection connection, OperationBasedSyncUnit<?> unit, RetrievalObserver observer) {
        LOG.info("This device has been removed from the sync unit {} and joins again", unit.id);
        var hosted = profileProofs.hostedProfiles(connection, device.read(unit::supplyingProfiles));
        device.rejoinUnit(unit, ByteString.copyFrom(connection.secureSession().getRemoteId().getBytes()), hosted);
        return retrieveAndMerge(connection, unit.id, observer, false);
    }

    /**
     * After joining again, removes the previous participant ids of this device, see
     * {@link OperationBasedSyncUnit#activePreviousId()}.
     */
    private void removePreviousIds(OperationBasedSyncUnit<?> unit) {
        while (device.read(() -> unit.activePreviousId().isPresent())) {
            device.modify(() -> {
                if (device.findAnyUnit(unit.id) == unit)
                    unit.activePreviousId().ifPresent(unit::removePreviousId);
            });
        }
    }

    /**
     * Removes a unit from this device after it has left it, if the notification
     * shows that another device has received all operations of this one.
     */
    void removeAfterLeaving(UnitChangedProto notification) {
        FullGuid id = FullGuid.fromProto(notification.getUnitId());
        var clocks = AuthorClocksHelper.fromProto(notification.getClocksList());
        OperationBasedSyncUnit<?> unit = device.read(() -> device.findAnyUnit(id));
        if (unit == null || !device.read(() -> unit.hasLeft()
                && clocks.getOrDefault(unit.participantId, 0L) >= unit.receivedClock(unit.participantId)))
            return;
        removeLeft(unit);
    }

    private void removeLeft(OperationBasedSyncUnit<?> unit) {
        FullGuid id = unit.id;
        try {
            if (unit instanceof ProfileSyncUnit profileUnit)
                device.removeProfile(profileUnit.owner);
            else
                device.removeUnit(id);
        } catch (IllegalArgumentException e) {
            return; // removed in the meantime
        }
        LOG.info("Left the sync unit {}", id);
        device.changed.trigger(device);
    }

    /**
     * The device supplying a unit which is being joined, see
     * {@link OperationBasedSyncUnit#joinSupplier()}. Empty if the unit is
     * available,
     * no device has started yet, or the user has agreed to use another one.
     */
    Optional<JoinSupplierProto> requiredSupplier(FullGuid id) {
        return device.read(() -> {
            OperationBasedSyncUnit<?> unit = device.findAnyUnit(id);
            if (unit == null || !unit.isJoining())
                return Optional.empty();
            var supplier = unit.joinSupplier();
            return supplier.getPeerId().isEmpty() || supplier.getSwitchAllowed() ? Optional.empty()
                    : Optional.of(supplier);
        });
    }

    /** See {@link OperationBasedSyncUnit#allowOtherSupplier()}. */
    void allowOtherSupplier(FullGuid id) {
        device.modify(() -> {
            OperationBasedSyncUnit<?> unit = device.findAnyUnit(id);
            if (unit != null && unit.isJoining())
                unit.allowOtherSupplier();
        });
    }

    /** Merges the operations of all units which have been received before. */
    void mergeAll() {
        device.read(() -> device.allUnits().map(unit -> unit.id).toList()).forEach(this::merge);
    }

    private void merge(FullGuid id) {
        merge(id, () -> {
        });
    }

    /**
     * Merges the operations received, holding the device lock for a short time only.
     *
     * @param keepAlive called regularly, as merging many operations can take longer
     *                  than the other device waits during a transfer
     */
    private void merge(FullGuid id, Runnable keepAlive) {
        OperationBasedSyncUnit<?> unit = device.read(() -> {
            var existing = device.findAnyUnit(id);
            return existing != null && existing.canMerge() ? existing : null;
        });
        if (unit == null)
            return;
        OperationBasedSyncUnit<?>.OperationMerger merger = device.read(() -> unit.startMerge());
        // ends if the unit is removed
        while (device.modifySilently(() -> device.findAnyUnit(id) == unit && merger.next(MERGE_OPERATIONS))) {
            // otherwise, this thread would usually get the lock again before those waiting
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            keepAlive.run();
        }
        device.changed.trigger(device);
        merged.trigger(id);
    }

    /**
     * Records an acknowledgment for each unit of which operations of other devices
     * have been merged since the last one.
     */
    void acknowledgeAll() {
        List<OperationBasedSyncUnit<?>> units = device.read(() -> device.units()
                .filter(OperationBasedSyncUnit::needsAcknowledgment).toList());
        for (OperationBasedSyncUnit<?> unit : units) {
            device.modify(() -> {
                // could have been removed, or received further operations
                if (isAvailable(unit) && unit.needsAcknowledgment())
                    unit.acknowledge(System.currentTimeMillis());
            });
        }
    }

    /**
     * Removes the operations which are not needed anymore from the logs of all
     * units, see {@link OperationBasedSyncUnit#truncate}.
     */
    void truncateAll() {
        List<OperationBasedSyncUnit<?>> units = device.read(() -> device.units()
                .filter(OperationBasedSyncUnit::needsTruncation).toList());
        for (OperationBasedSyncUnit<?> unit : units) {
            // ends if the unit is removed
            while (device.modifySilently(
                    () -> isAvailable(unit) && unit.truncate(TRUNCATE_OPERATIONS)))
                // see merge()
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    /** The caller holds the device lock. */
    private boolean isAvailable(OperationBasedSyncUnit<?> unit) {
        return device.units().anyMatch(other -> other == unit);
    }

    /**
     * The profiles whose devices are told about changes: those which may access the unit,
     * and those which just lost the access, so their devices notice it. Empty if this
     * device does not have the unit.
     */
    Set<ProfileId> notifiedProfiles(FullGuid id) {
        return device.read(() -> {
            var unit = device.findAnyUnit(id);
            if (unit == null)
                return Set.of();
            var result = new HashSet<>(unit.accessProfiles());
            result.addAll(unit.participantStore.profilesOfRemovingAndLeft());
            return result;
        });
    }

    /**
     * What this device has of each unit, see
     * {@link OperationBasedSyncUnit#receivedClocks()}. Does not contain units which
     * are being joined: they are not supplied to other devices. But contains those
     * this device has left, as another one has to receive the last operations.
     */
    Map<FullGuid, Map<ParticipantId, Long>> receivedClocks() {
        return device.read(() -> device.allUnits().filter(unit -> !unit.isJoining())
                .collect(Collectors.toMap(unit -> unit.id, OperationBasedSyncUnit::receivedClocks)));
    }

    /**
     * Whether another device has operations which are missing on this device.
     *
     * @return false if this device does not have the unit
     * @throws IllegalArgumentException if the notification is malformed
     */
    boolean isMissingOperations(UnitChangedProto notification) {
        FullGuid unitId = FullGuid.fromProto(notification.getUnitId());
        var clocks = AuthorClocksHelper.fromProto(notification.getClocksList());
        return device.read(() -> {
            OperationBasedSyncUnit<?> unit = device.findAnyUnit(unitId);
            return unit != null && clocks.entrySet().stream()
                    .anyMatch(entry -> entry.getValue() > unit.receivedClock(entry.getKey()));
        });
    }

    /** Whether a notification concerns the unit of a profile. */
    boolean isProfileUnit(UnitChangedProto notification) {
        FullGuid unitId = FullGuid.fromProto(notification.getUnitId());
        return device.read(() -> device.findAnyUnit(unitId) instanceof ProfileSyncUnit);
    }

    // ------------------------------------------------------------------
    // Single unit
    // ------------------------------------------------------------------

    /**
     * Retrieves all missing operations of a unit from the device at the other end of
     * the connection, without merging them. Blocks until they have been
     * transferred.
     *
     * @throws IllegalArgumentException if this device has no such unit
     * @throws RuntimeException         if the transfer was interrupted. The data
     *                                  received so far is kept, and the next
     *                                  transfer continues there.
     */
    public SyncResult retrieve(Connection connection, FullGuid id) {
        return retrieve(connection, id, (operations, bytes, keepAlive) -> {
        }, participant -> {
        });
    }

    /**
     * Called whenever some of the data has been written, with the amounts since the
     * start of the transfer.
     */
    private interface WriteListener {
        void written(int operations, long bytes, Runnable keepAlive);
    }

    /**
     * Ends receiving operations, as it depends on a unit version which is not supported whether
     * there are more, see {@link OperationBasedSyncUnit#isPaused()}.
     */
    private static final class UnsupportedVersionException extends Exception {
        private static final long serialVersionUID = 1L;

        UnsupportedVersionException() {
            super(null, null, false, false);
        }
    }

    /** @param participantListener is told which participant the other device is */
    private SyncResult retrieve(Connection connection, FullGuid id, WriteListener listener,
            Consumer<ParticipantId> participantListener) {
        OperationBasedSyncUnit<?> unit = device.read(() -> device.findAnyUnit(id));
        if (unit == null)
            throw new IllegalArgumentException("Unknown unit " + id);
        if (!unit.startReceiving())
            return new SyncResult(Status.BUSY, 0);
        try {
            Set<ProfileId> profiles = device.read(unit::supplyingProfiles);
            Set<ProfileId> hosted = profileProofs.hostedProfiles(connection, profiles);
            if (hosted.isEmpty())
                return new SyncResult(Status.NOT_HOSTED, 0);
            var receiver = new Receiver(unit, listener, participantListener);
            var result = protocol.request(connection, profiles, receiver.request(), receiver::receive);
            if (result.status() == Status.NOT_HOSTED && unit instanceof ProfileSyncUnit profileUnit)
                profileProofs.forgetProof(connection, profileUnit.owner);
            // Those who have been removed cannot remove others anymore. Only their
            // operations count, see supplyingProfiles()
            if (result.status() == Status.PROFILE_REMOVED
                    && device.read(() -> !unit.hasLeft() && Collections.disjoint(unit.accessProfiles(), hosted)))
                return new SyncResult(Status.PEER_REMOVED, 0, null, result.requirement());
            if (result.status() == Status.COMPLETED)
                reception.received(unit, receiver.receivedUntil, hosted);
            if (result.status() == Status.INVALID)
                LOG.warn("Peer {} sent invalid operations of unit {}", connection.secureSession().getRemoteId(), id);
            return result;
        } finally {
            unit.endReceiving();
        }
    }

    /**
     * Creates a request.
     *
     * @param received             see
     *                             {@link OperationBasedSyncUnit#receivedClocks()}
     * @param incompleteOperations see
     *                             {@link OperationBasedSyncUnit#incompleteOperations()}
     */
    static SyncRequestProto request(FullGuid unitId, Map<ParticipantId, Long> received,
            Map<TimestampP2P, OperationReceiveStateProto> incompleteOperations) {
        var authors = new HashMap<ParticipantId, AuthorProgressProto.Builder>();
        received.forEach((author, clock) -> progress(authors, author).setClock(clock));
        incompleteOperations.forEach((timestamp, state) -> progress(authors, timestamp.participantId())
                .setIncomplete(IncompleteOperationProto.newBuilder().setClock(timestamp.counter())
                        .setPart(state.getPart()).setOffset(state.getOffset())));
        var request = SyncRequestProto.newBuilder().setUnitId(unitId.toProto());
        authors.values().forEach(request::addAuthors);
        return request.build();
    }

    private static AuthorProgressProto.Builder progress(Map<ParticipantId, AuthorProgressProto.Builder> authors,
            ParticipantId author) {
        return authors.computeIfAbsent(author, key -> AuthorProgressProto.newBuilder()
                .setParticipantId(ByteString.copyFrom(key.bytes())));
    }

    /** Receives the operations sent in response to a request. */
    private final class Receiver {
        private final OperationBasedSyncUnit<?> unit;
        private final WriteListener listener;
        private final Consumer<ParticipantId> participantListener;
        /**
         * The clock value up to which the operations of each author have been received.
         */
        private final Map<ParticipantId, Long> receivedClocks;
        /** Operations of earlier transfers which are not complete. */
        private final Map<TimestampP2P, OperationReceiveStateProto> incompleteOperations;
        /** No operation up to this one can be merged anymore. */
        private final TimestampP2P baseSnapshot;
        /** See {@link OperationBasedSyncUnit#pausedAt()}. No later operation is received. */
        private final TimestampP2P pausedAt;
        private SyncProtocol.ResponseReader<SyncResponseProto> responseReader;
        /** What the other device has. */
        private Map<ParticipantId, Long> available;
        private ParticipantId peer;
        /** The devices which have been removed according to the other device. */
        private Map<ParticipantId, TimestampP2P> removals;
        /** See {@link OperationBasedSyncUnit#requirement()}, of the other device. */
        private UnitRequirementProto requirement;
        /** Up to when the other device had the changes of each own device at the start. */
        private List<ReceivedUntilProto> receivedUntil = List.of();
        private int count;
        private long receivedBytes;

        /**
         * Changes of the unit which have not been made yet, and the operations
         * concerned.
         */
        private final List<Runnable> changes = new ArrayList<>();
        private final Set<TimestampP2P> changedOperations = new HashSet<>();
        private int bufferedBytes;

        /** The operation being received, {@code null} between two operations. */
        private TimestampP2P current;
        private TimestampP2P previous;
        /** The position after the data received. */
        private int part;
        private long offset;
        /** Whether some of the data of the operation has been written already. */
        private boolean currentWritten;
        /** Part 0 of the operation. */
        private final ByteArrayOutputStream object = new ByteArrayOutputStream();
        /** Whether the operation possibly pauses the unit. */
        private boolean unsupportedActivation;
        /** {@code null} until the object is complete and its signature verified. */
        private DataPartsVerifier verifier;
        /** The size of {@link #changes} before the operation was started. */
        private int changesBefore;

        Receiver(OperationBasedSyncUnit<?> unit, WriteListener listener,
                Consumer<ParticipantId> participantListener) {
            this.unit = unit;
            this.listener = listener;
            this.participantListener = participantListener;
            receivedClocks = read(unit::receivedClocks);
            incompleteOperations = read(unit::incompleteOperations);
            baseSnapshot = read(unit::baseSnapshot);
            pausedAt = read(unit::pausedAt);
        }

        SyncRequestProto request() {
            return SyncService.request(unit.id, receivedClocks, incompleteOperations).toBuilder()
                    .setParticipantId(ByteString.copyFrom(unit.participantId.bytes()))
                    .addAllRemovals(ParticipantStore.toProto(read(unit.participantStore::removals))).build();
        }

        SyncResult receive(SyncProtocol.ResponseReader<SyncResponseProto> responseReader) {
            this.responseReader = responseReader;
            try {
                SyncResponseProto first = responseReader.next();
                if (first.hasRejected())
                    return rejection(first);
                if (!first.hasStart())
                    throw new InvalidDataException("The start is missing");
                readState(first.getStart());
                receivedUntil = first.getStart().getReceivedUntilList();
                // nothing can be merged without the log
                if (read(unit::exclusion).getCompleted())
                    return new SyncResult(Status.PEER_REMOVED, 0, null, requirement);
                switch (peerStatus()) {
                    case REMOVED, CONFLICT -> {
                        // joins again when it is rejected by this device
                        return new SyncResult(Status.PEER_REMOVED, 0, null, requirement);
                    }
                    case ACCEPTED -> {
                        // continue below
                    }
                }
                SyncResponseProto response;
                while ((response = next()).hasChunk())
                    add(response.getChunk());
                if (!response.hasEnd() || current != null)
                    throw new InvalidDataException("Unexpected response");
                for (var entry : available.entrySet()) {
                    if (entry.getValue() > receivedClocks.getOrDefault(entry.getKey(), 0L))
                        throw new InvalidDataException("Operations of author " + entry.getKey() + " are missing");
                }
                write();
                if (read(unit::isPaused))
                    return unsupportedVersion();
                return new SyncResult(Status.COMPLETED, count, null, requirement);
            } catch (UnsupportedVersionException e) {
                discardCurrent();
                write();
                return unsupportedVersion();
            } catch (InvalidDataException e) {
                LOG.debug("Received invalid data", e);
                discardCurrent();
                write();
                return new SyncResult(Status.INVALID, count);
            }
        }

        /** Merging could show that no update is required. */
        private SyncResult unsupportedVersion() {
            return new SyncResult(mustMerge() ? Status.MERGE_REQUIRED : Status.UPDATE_REQUIRED, count, null,
                    requirement);
        }

        private boolean mustMerge() {
            return count > 0 || read(unit::canMerge);
        }

        private SyncResult rejection(SyncResponseProto response) throws InvalidDataException {
            Status status = Status.of(response.getRejected());
            boolean profileRemoved = status == Status.PROFILE_REMOVED && response.hasRejectedBy();
            if (!profileRemoved && status != Status.PARTICIPANT_REMOVED)
                return new SyncResult(status, 0, null,
                        response.hasRejectedBy() ? response.getRejectedBy().getRequirement() : null);
            readState(response.getRejectedBy());
            boolean completed = response.getRemovalCompleted();
            boolean effective = read(() -> profileRemoved
                    ? unit.hasLeft() || unit.isRemovalEffective(removals, completed)
                    : unit.hasToRejoin(peer, available, removals, completed));
            if (!effective)
                return new SyncResult(Status.PEER_REMOVED, 0, null, requirement);
            return new SyncResult(status, 0, new SyncResult.Removal(removals.get(unit.participantId),
                    available.getOrDefault(unit.participantId, 0L), completed, removals.keySet()), requirement);
        }

        private void readState(SyncStartProto state) throws InvalidDataException {
            available = clocks(state);
            requirement = state.getRequirement();
            peer = author(state);
            if (peer != null)
                participantListener.accept(peer);
            try {
                removals = ParticipantStore.fromProto(state.getRemovalsList());
            } catch (IllegalArgumentException e) {
                throw new InvalidDataException("Malformed removal");
            }
        }

        /** {@code null} if the other device did not send it. */
        private static ParticipantId author(SyncStartProto state) throws InvalidDataException {
            var id = state.getParticipantId();
            try {
                return id.isEmpty() ? null : ParticipantId.fromBytes(id.toByteArray());
            } catch (IllegalArgumentException e) {
                throw new InvalidDataException("Malformed participant id");
            }
        }

        /** While joining, the devices of the unit are not known yet. */
        private OperationBasedSyncUnit.PeerStatus peerStatus() {
            return read(() -> unit.isJoining() ? OperationBasedSyncUnit.PeerStatus.ACCEPTED
                    : unit.peerStatus(peer, available, removals));
        }

        private static Map<ParticipantId, Long> clocks(SyncStartProto state) throws InvalidDataException {
            try {
                return AuthorClocksHelper.fromProto(state.getClocksList());
            } catch (IllegalArgumentException e) {
                throw new InvalidDataException("Malformed participant id");
            }
        }

        /**
         * Waits for the next response. If this fails, the data received so far is kept.
         */
        private SyncResponseProto next() {
            try {
                return responseReader.next();
            } catch (RuntimeException e) {
                try {
                    write();
                } catch (RuntimeException e2) {
                    e.addSuppressed(e2);
                }
                throw e;
            }
        }

        private void add(OperationChunkProto chunk) throws InvalidDataException, UnsupportedVersionException {
            TimestampP2P timestamp;
            try {
                timestamp = TimestampP2P.fromProto(chunk.getTimestamp());
            } catch (IllegalArgumentException e) {
                throw new InvalidDataException("Malformed timestamp");
            }
            if (current == null)
                start(timestamp, chunk);
            else if (!timestamp.equals(current))
                throw new InvalidDataException("The previous operation is not complete");
            boolean samePart = chunk.getPart() == part && chunk.getOffset() == offset;
            boolean nextPart = chunk.getPart() == part + 1 && chunk.getOffset() == 0
                    && chunk.getPart() <= BlobPartMap.MAX_PART_NUMBER;
            if (!samePart && !nextPart)
                throw new InvalidDataException("Unexpected position");
            byte[] data = chunk.getData().toByteArray();
            if (data.length > PartTransferHelper.MAX_CHUNK_BYTES)
                throw new InvalidDataException("The chunk is too large");
            part = chunk.getPart();
            offset = chunk.getOffset() + data.length;
            if (part == 0) {
                if (offset > OperationList.MAX_OBJECT_BYTES)
                    throw new InvalidDataException("The operation object is too large");
                object.writeBytes(data);
            } else {
                if (verifier == null)
                    verifyObject();
                verify(() -> verifier.add(part, data));
            }

            change(timestamp, () -> unit.receive(timestamp, chunk.getPart(), chunk.getOffset(), data));
            bufferedBytes += data.length;
            receivedBytes += data.length;
            if (chunk.getLastOfOperation())
                complete();
            if (current == null && unsupportedActivation)
                throw new UnsupportedVersionException();
            if (bufferedBytes >= WRITE_BYTES || changes.size() >= MAX_CHANGES)
                write();
        }

        private void start(TimestampP2P timestamp, OperationChunkProto chunk)
                throws InvalidDataException, UnsupportedVersionException {
            long clock = timestamp.counter();
            ParticipantId author = timestamp.participantId();
            if (previous != null && timestamp.compareTo(previous) <= 0)
                throw new InvalidDataException("The operations are not in order");
            if (clock <= receivedClocks.getOrDefault(author, 0L) || clock > available.getOrDefault(author, 0L))
                throw new InvalidDataException("The operation was not requested, or not announced");
            if (timestamp.compareTo(baseSnapshot) <= 0)
                throw new InvalidDataException("The operation is not after the base snapshot");
            if (pausedAt != null && timestamp.compareTo(pausedAt) > 0)
                throw new UnsupportedVersionException();
            var state = incompleteOperations.get(timestamp);
            boolean continued = state != null && chunk.getPart() == state.getPart()
                    && chunk.getOffset() == state.getOffset();
            if (!continued && (chunk.getPart() != 0 || chunk.getOffset() != 0))
                throw new InvalidDataException("The start of the operation is missing");
            part = chunk.getPart();
            offset = chunk.getOffset();
            // The incomplete operation of the author is not used if the other device starts
            // it from the beginning, or does not have it. In both cases it cannot be valid.
            for (var other : List.copyOf(incompleteOperations.keySet())) {
                if (!other.participantId().equals(author))
                    continue;
                incompleteOperations.remove(other);
                if (!continued)
                    change(other, () -> unit.discardReceive(other));
            }
            current = timestamp;
            currentWritten = continued;
            changesBefore = changes.size();
            object.reset();
            verifier = null;
            unsupportedActivation = false;
            if (continued)
                resume();
        }

        /** Reads the data back which is needed to verify the remaining one. */
        private void resume() throws InvalidDataException, UnsupportedVersionException {
            TimestampP2P timestamp = current;
            int objectLength = part == 0 ? (int) offset : OperationList.MAX_OBJECT_BYTES;
            object.writeBytes(read(() -> unit.operations.log.read(timestamp, 0, 0, objectLength)));
            if (part == 0)
                return;
            verifyObject();
            verify(() -> verifier.resume(part, offset, (position, length) -> {
                responseReader.keepAlive();
                return read(() -> unit.operations.log.read(timestamp, part, position, length));
            }));
        }

        /** Verifies the current operation after all of its data has been received. */
        private void complete() throws InvalidDataException, UnsupportedVersionException {
            if (verifier == null)
                verifyObject();
            if (!verifier.isComplete())
                throw new InvalidDataException("Data of operation " + current + " is missing");
            TimestampP2P timestamp = current;
            change(timestamp, () -> unit.completeReceive(timestamp));
            receivedClocks.put(timestamp.participantId(), timestamp.counter());
            previous = timestamp;
            current = null;
            count++;
        }

        /**
         * Verifies the signature of the current operation, once its object is complete.
         * Data parts are only accepted afterwards, and have to match the object.
         */
        private void verifyObject() throws InvalidDataException, UnsupportedVersionException {
            TimestampP2P timestamp = current;
            try {
                var operation = SignedOperationProto.parseFrom(object.toByteArray());
                if (!SignedOperations.verify(timestamp, operation)
                        || !read(() -> unit.acceptsOperationsOf(SignedOperations.profile(operation))))
                    throw new InvalidDataException("The signature of operation " + timestamp + " is not valid");
                unsupportedActivation = unit.isUnsupportedActivation(operation.getData());
                verify(() -> verifier = new DataPartsVerifier(OperationBasedSyncUnit.expectedParts(operation.getData())));
            } catch (InvalidProtocolBufferException e) {
                throw new InvalidDataException("Operation " + timestamp + " is malformed");
            }
        }

        private void verify(Runnable verification) throws InvalidDataException {
            try {
                verification.run();
            } catch (IllegalArgumentException e) {
                throw new InvalidDataException("Operation " + current + " is not valid: " + e.getMessage());
            }
        }

        /** Removes the data of the operation being received. */
        private void discardCurrent() {
            if (current == null)
                return;
            TimestampP2P timestamp = current;
            if (!currentWritten)
                changes.subList(changesBefore, changes.size()).clear();
            else
                change(timestamp, () -> unit.discardReceive(timestamp));
            current = null;
        }

        private void change(TimestampP2P timestamp, Runnable change) {
            changes.add(change);
            changedOperations.add(timestamp);
        }

        /** Makes the changes in a single transaction. */
        private void write() {
            if (changes.isEmpty())
                return;
            device.modifySilently(() -> {
                checkAvailable();
                // could have been removed in the meantime
                if (peerStatus() != OperationBasedSyncUnit.PeerStatus.ACCEPTED)
                    throw new IllegalStateException("The other device has been removed from the sync unit");
                // Has been checked when the data arrived. In the meantime, this device could only
                // have authored an operation itself, which matters if it has forgotten
                // operations of its own, or have advanced the base snapshot by merging.
                for (var timestamp : changedOperations) {
                    if (!unit.canReceive(timestamp))
                        throw new IllegalStateException("The operation " + timestamp + " cannot be received anymore");
                }
                changes.forEach(Runnable::run);
                return null;
            });
            changes.clear();
            changedOperations.clear();
            bufferedBytes = 0;
            if (current != null)
                currentWritten = true;
            listener.written(count, receivedBytes, responseReader::keepAlive);
            responseReader.keepAlive();
        }

        private <T> T read(Supplier<T> reader) {
            return device.read(() -> {
                checkAvailable();
                return reader.get();
            });
        }

        private void checkAvailable() {
            if (device.findAnyUnit(unit.id) != unit)
                throw new IllegalStateException("The sync unit has been removed");
        }
    }
}
