package com.github.ruediste.p2psync.sync;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.identity.AuthorId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.PartTransferHelper;
import com.github.ruediste.p2psync.proto.Sync.AuthorProgressProto;
import com.github.ruediste.p2psync.proto.Sync.IncompleteOperationProto;
import com.github.ruediste.p2psync.proto.Sync.JoinSupplierProto;
import com.github.ruediste.p2psync.proto.Sync.OperationChunkProto;
import com.github.ruediste.p2psync.proto.Sync.OperationReceiveStateProto;
import com.github.ruediste.p2psync.proto.Sync.SignedOperationProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.proto.Sync.SyncStartProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.sync.SyncResult.Status;
import com.github.ruediste.p2psync.user.UserProofProtocol;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.github.ruediste.p2psync.util.Event;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * Retrieves the operations this node is missing from other nodes, see
 * {@code doc/core-concepts.md}, and merges them. The sync units of imported
 * users are joined before, using the {@link JoinService}. The operations are
 * verified and stored first.
 * {@link SyncAppCtrl} decides when this happens. The counterpart on the other
 * node is the {@link SyncResponseService}.
 *
 * <p>
 * The node lock is only held to write a limited amount of data. It must not be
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

    private final Node node;
    private final UserProofProtocol userProofs;
    private final SyncProtocol protocol;
    private final JoinService joinService;
    /**
     * Triggered after operations of a user have been merged, or its sync unit
     * became available, on the merging thread. The listeners must not block.
     */
    public final Event<UserId> merged = new Event<>();

    public SyncService(Node node, UserProofProtocol userProofs, SyncProtocol protocol, JoinService joinService) {
        this.node = node;
        this.userProofs = userProofs;
        this.protocol = protocol;
        this.joinService = joinService;
    }

    // ------------------------------------------------------------------
    // All users
    // ------------------------------------------------------------------

    /**
     * Retrieves and merges the missing operations of all users hosted by both this
     * node and the one at the other end of the connection.
     *
     * @return false if the other node sent invalid data and should not be used for
     *         some time
     * @throws RuntimeException if the transfer was interrupted. The operations
     *                          received completely have been merged.
     */
    boolean retrieveAll(Connection connection, RetrievalObserver observer) {
        List<UserId> users = node.read(() -> node.allUserSyncUnits().map(unit -> unit.owner).toList());
        // asks for all users at once
        Set<UserId> hosted = userProofs.hostedUsers(connection, users);
        observer.hosted(hosted);
        for (UserId user : users) {
            if (observer.isStopped())
                break;
            if (hosted.contains(user) && !retrieveAndMerge(connection, user, observer, true))
                return false;
        }
        return true;
    }

    /**
     * @param canRejoin whether to join again if this node has been removed. Only
     *                  done once, as a faulty node could reject each request.
     */
    private boolean retrieveAndMerge(Connection connection, UserId user, RetrievalObserver observer,
            boolean canRejoin) {
        UserSyncUnit unit = node.read(() -> node.findAnyUserSyncUnit(user));
        if (unit == null || node.read(unit::hasLeft))
            return true;
        // the methods are only accessible in the base class
        OperationBasedSyncUnit<?> base = unit;
        var remote = ByteString.copyFrom(connection.secureSession().getRemoteId().getBytes());
        if (requiredSupplier(user).filter(supplier -> !supplier.getPeerId().equals(remote)).isPresent())
            return true;
        SyncResult result;
        try {
            if (node.read(unit::isJoining)) {
                result = joinService.join(connection, unit, bytes -> observer.received(user, 0, bytes));
                if (result.status() == Status.NODE_REMOVED && canRejoin)
                    return rejoin(connection, unit, observer);
                if (result.status() != Status.COMPLETED) {
                    observer.finished(user, result);
                    return result.status() != Status.INVALID;
                }
            }
            var lastMerge = new AtomicLong(System.nanoTime());
            result = retrieve(connection, user, (operations, bytes) -> {
                observer.received(user, operations, bytes);
                if (System.nanoTime() - lastMerge.get() > MERGE_INTERVAL_NANOS) {
                    merge(user);
                    lastMerge.set(System.nanoTime());
                }
            });
        } catch (RuntimeException e) {
            // not a failure of the other node
            if (node.read(() -> node.findAnyUserSyncUnit(user)) != unit)
                return true;
            merge(user);
            throw e;
        }
        merge(user);
        if (canRejoin && (result.status() == Status.NODE_REMOVED || node.read(base::isRemoved)))
            return rejoin(connection, unit, observer);
        if (result.status() == Status.COMPLETED)
            completeJoining(unit);
        publish(unit);
        observer.finished(user, result);
        LOG.debug("Synchronized user {} with peer {}: {}", user, connection.secureSession().getRemoteId(), result);
        return result.status() != Status.INVALID;
    }

    /**
     * Makes the sync unit available if it was being joined. Everything the other
     * node had when the transfer started has been merged, so the state is as
     * complete as there. This includes the operation adding this node, which the
     * other node recorded or received before, see {@link JoinService}.
     */
    private void completeJoining(UserSyncUnit unit) {
        boolean completed = node.read(unit::isJoining) && node.modifySilently(() -> {
            if (node.findAnyUserSyncUnit(unit.owner) != unit)
                return false; // removed in the meantime
            if (!unit.activeNodes.isActive(unit.authorId))
                return false;
            unit.completeJoining();
            return true;
        });
        if (!completed)
            return;
        LOG.info("Joined the sync unit of user {}", unit.owner);
        node.changed.trigger(node);
        // the messages have been merged before, but could not be delivered
        merged.trigger(unit.owner);
    }

    /** Joins a unit again using the node which knows that this one was removed. */
    private boolean rejoin(Connection connection, UserSyncUnit unit, RetrievalObserver observer) {
        LOG.info("This node has been removed from the sync unit of user {} and joins again", unit.owner);
        node.rejoinUser(unit, ByteString.copyFrom(connection.secureSession().getRemoteId().getBytes()));
        return retrieveAndMerge(connection, unit.owner, observer, false);
    }

    /**
     * After joining again, removes the previous author id of this node and authors
     * the changes made before again, see
     * {@link OperationBasedSyncUnit#publishNext()}.
     */
    private void publish(UserSyncUnit unit) {
        OperationBasedSyncUnit<?> base = unit;
        while (node.read(() -> base.activePreviousId().isPresent())) {
            node.modify(() -> {
                if (node.findAnyUserSyncUnit(unit.owner) == unit)
                    base.activePreviousId().ifPresent(base::removeNode);
            });
        }
        while (node.read(base::canPublish)) {
            // one per transaction, as files have to be read to sign them
            node.modify(() -> {
                if (node.findAnyUserSyncUnit(unit.owner) == unit && base.canPublish())
                    base.publishNext();
            });
        }
    }

    /**
     * Removes a user from this node after it has left its unit, if the notification
     * shows that another node has received all operations of this one.
     */
    void removeUserAfterLeaving(UnitChangedProto notification) {
        UserId owner = UserSyncUnit.owner(FullGuid.fromProto(notification.getUnitId()));
        var clocks = AuthorClocksHelper.fromProto(notification.getClocksList());
        UserSyncUnit unit = node.read(() -> node.findAnyUserSyncUnit(owner));
        if (unit == null || !node.read(() -> unit.hasLeft()
                && clocks.getOrDefault(unit.authorId, 0L) >= unit.receivedClock(unit.authorId)))
            return;
        try {
            node.removeUser(owner);
        } catch (IllegalArgumentException e) {
            return; // removed in the meantime
        }
        LOG.info("Left the sync unit of user {}", owner);
        node.changed.trigger(node);
    }

    /**
     * The node supplying a unit which is being joined, see
     * {@link OperationBasedSyncUnit#joinSupplier()}. Empty if the unit is
     * available,
     * no node has started yet, or the user has agreed to use another one.
     */
    Optional<JoinSupplierProto> requiredSupplier(UserId user) {
        return node.read(() -> {
            UserSyncUnit unit = node.findAnyUserSyncUnit(user);
            if (unit == null || !unit.isJoining())
                return Optional.empty();
            var supplier = unit.joinSupplier();
            return supplier.getPeerId().isEmpty() || supplier.getSwitchAllowed() ? Optional.empty()
                    : Optional.of(supplier);
        });
    }

    /** See {@link OperationBasedSyncUnit#allowOtherSupplier()}. */
    void allowOtherSupplier(UserId user) {
        node.modify(() -> {
            UserSyncUnit unit = node.findAnyUserSyncUnit(user);
            if (unit != null && unit.isJoining())
                unit.allowOtherSupplier();
        });
    }

    /** Merges the operations of all users which have been received before. */
    void mergeAll() {
        node.read(() -> node.allUserSyncUnits().map(unit -> unit.owner).toList()).forEach(this::merge);
    }

    /**
     * Merges the operations received, holding the node lock for a short time only.
     */
    private void merge(UserId user) {
        UserSyncUnit unit = node.read(() -> {
            UserSyncUnit existing = node.findAnyUserSyncUnit(user);
            return existing != null && existing.canMerge() ? existing : null;
        });
        if (unit == null)
            return;
        // the type of the state is not accessible here
        OperationBasedSyncUnit<?> base = unit;
        OperationBasedSyncUnit<?>.OperationMerger merger = node.read(() -> base.startMerge());
        // ends if the user is removed
        while (node.modifySilently(() -> node.findAnyUserSyncUnit(user) == unit && merger.next(MERGE_OPERATIONS)))
            // otherwise, this thread would usually get the lock again before those waiting
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        node.changed.trigger(node);
        merged.trigger(user);
    }

    /**
     * Records an acknowledgment for each user of which operations of other nodes
     * have been merged since the last one.
     */
    void acknowledgeAll() {
        List<UserId> users = node.read(() -> node.userSyncUnits()
                .filter(UserSyncUnit::needsAcknowledgment).map(unit -> unit.owner).toList());
        for (UserId user : users) {
            node.modify(() -> {
                UserSyncUnit unit = node.findUserSyncUnit(user);
                // could have been removed, or received further operations
                if (unit != null && unit.needsAcknowledgment())
                    unit.acknowledge(System.currentTimeMillis());
            });
        }
    }

    /**
     * Removes the operations which are not needed anymore from the logs of all
     * users, see {@link OperationBasedSyncUnit#truncate}.
     */
    void truncateAll() {
        List<UserSyncUnit> units = node.read(() -> node.userSyncUnits()
                .filter(UserSyncUnit::needsTruncation).toList());
        for (UserSyncUnit unit : units) {
            // ends if the user is removed
            while (node.modifySilently(
                    () -> node.findUserSyncUnit(unit.owner) == unit && unit.truncate(TRUNCATE_OPERATIONS)))
                // see merge()
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    /**
     * What this node has of each user, see
     * {@link OperationBasedSyncUnit#receivedClocks()}. Does not contain units which
     * are being joined: they are not supplied to other nodes. But contains those
     * this node has left, as another one has to receive the last operations.
     */
    Map<UserId, Map<AuthorId, Long>> receivedClocks() {
        return node.read(() -> node.allUserSyncUnits().filter(unit -> !unit.isJoining())
                .collect(Collectors.toMap(unit -> unit.owner, UserSyncUnit::receivedClocks)));
    }

    /**
     * Whether another node has operations which are missing on this node.
     *
     * @return false if this node does not host the user
     * @throws IllegalArgumentException if the notification is malformed
     */
    boolean isMissingOperations(UnitChangedProto notification) {
        FullGuid unitId = FullGuid.fromProto(notification.getUnitId());
        UserId owner = UserSyncUnit.owner(unitId);
        if (!unitId.equals(UserSyncUnit.syncUnitId(owner)))
            return false;
        var clocks = AuthorClocksHelper.fromProto(notification.getClocksList());
        return node.read(() -> {
            UserSyncUnit unit = node.findAnyUserSyncUnit(owner);
            return unit != null && clocks.entrySet().stream()
                    .anyMatch(entry -> entry.getValue() > unit.receivedClock(entry.getKey()));
        });
    }

    // ------------------------------------------------------------------
    // Single user
    // ------------------------------------------------------------------

    /**
     * Retrieves all missing operations of a user from the node at the other end of
     * the connection, without merging them. Blocks until they have been
     * transferred.
     *
     * @throws IllegalArgumentException if this node has no such user
     * @throws RuntimeException         if the transfer was interrupted. The data
     *                                  received so far is kept, and the next
     *                                  transfer continues there.
     */
    public SyncResult retrieve(Connection connection, UserId owner) {
        return retrieve(connection, owner, (operations, bytes) -> {
        });
    }

    /**
     * Called whenever some of the data has been written, with the amounts since the
     * start of the transfer.
     */
    private interface WriteListener {
        void written(int operations, long bytes);
    }

    private SyncResult retrieve(Connection connection, UserId owner, WriteListener listener) {
        UserSyncUnit unit = node.read(() -> node.findAnyUserSyncUnit(owner));
        if (unit == null)
            throw new IllegalArgumentException("Unknown user " + owner);
        if (!unit.startReceiving())
            return new SyncResult(Status.BUSY, 0);
        try {
            if (!userProofs.hostedUsers(connection, List.of(owner)).contains(owner))
                return new SyncResult(Status.NOT_HOSTED, 0);
            var receiver = new Receiver(unit, listener);
            var result = protocol.request(connection, owner, receiver.request(), receiver::receive);
            if (result.status() == Status.NOT_HOSTED)
                userProofs.forgetProof(connection, owner);
            if (result.status() == Status.INVALID)
                LOG.warn("Peer {} sent invalid operations of user {}", connection.secureSession().getRemoteId(),
                        owner);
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
    static SyncRequestProto request(UserId owner, Map<AuthorId, Long> received,
            Map<TimestampP2P, OperationReceiveStateProto> incompleteOperations) {
        var authors = new HashMap<AuthorId, AuthorProgressProto.Builder>();
        received.forEach((author, clock) -> progress(authors, author).setClock(clock));
        incompleteOperations.forEach((timestamp, state) -> progress(authors, timestamp.authorId())
                .setIncomplete(IncompleteOperationProto.newBuilder().setClock(timestamp.counter())
                        .setPart(state.getPart()).setOffset(state.getOffset())));
        var request = SyncRequestProto.newBuilder().setUnitId(UserSyncUnit.syncUnitId(owner).toProto());
        authors.values().forEach(request::addAuthors);
        return request.build();
    }

    private static AuthorProgressProto.Builder progress(Map<AuthorId, AuthorProgressProto.Builder> authors,
            AuthorId author) {
        return authors.computeIfAbsent(author, key -> AuthorProgressProto.newBuilder()
                .setAuthorId(ByteString.copyFrom(key.bytes())));
    }

    /** Receives the operations sent in response to a request. */
    private final class Receiver {
        private final UserSyncUnit unit;
        private final WriteListener listener;
        /**
         * The clock value up to which the operations of each author have been received.
         */
        private final Map<AuthorId, Long> receivedClocks;
        /** Operations of earlier transfers which are not complete. */
        private final Map<TimestampP2P, OperationReceiveStateProto> incompleteOperations;
        /** No operation up to this one can be merged anymore. */
        private final TimestampP2P baseSnapshot;
        private SyncProtocol.ResponseReader<SyncResponseProto> responseReader;
        /** What the other node has. */
        private Map<AuthorId, Long> available;
        private AuthorId peer;
        /** The nodes which have been removed according to the other node. */
        private Map<AuthorId, TimestampP2P> removals;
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
        /**
         * The parts of the operation, or {@code null} if some of the data has been
         * written already.
         */
        private List<ByteArrayOutputStream> currentParts;
        /** The size of {@link #changes} before the operation was started. */
        private int changesBefore;

        Receiver(UserSyncUnit unit, WriteListener listener) {
            this.unit = unit;
            this.listener = listener;
            receivedClocks = read(unit::receivedClocks);
            incompleteOperations = read(unit::incompleteOperations);
            baseSnapshot = read(unit::baseSnapshot);
        }

        SyncRequestProto request() {
            return SyncService.request(unit.owner, receivedClocks, incompleteOperations).toBuilder()
                    .setAuthorId(ByteString.copyFrom(unit.authorId.bytes()))
                    .addAllRemovals(ActiveNodeStore.toProto(read(unit.activeNodes::removals))).build();
        }

        SyncResult receive(SyncProtocol.ResponseReader<SyncResponseProto> responseReader) {
            this.responseReader = responseReader;
            try {
                SyncResponseProto first = responseReader.next();
                if (first.hasRejected())
                    return new SyncResult(rejection(first), 0);
                if (!first.hasStart())
                    throw new InvalidDataException("The start is missing");
                readState(first.getStart());
                switch (peerStatus()) {
                    case REMOVED, CONFLICT -> {
                        // joins again when it is rejected by this node
                        return new SyncResult(Status.PEER_REMOVED, 0);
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
                return new SyncResult(Status.COMPLETED, count);
            } catch (InvalidDataException e) {
                LOG.debug("Received invalid data", e);
                discardCurrent();
                write();
                return new SyncResult(Status.INVALID, count);
            }
        }

        private Status rejection(SyncResponseProto response) throws InvalidDataException {
            Status status = Status.of(response.getRejected());
            if (status != Status.NODE_REMOVED)
                return status;
            readState(response.getRejectedBy());
            OperationBasedSyncUnit<?> base = unit;
            return read(() -> base.hasToRejoin(peer, available, removals, response.getRemovalCompleted()))
                    ? Status.NODE_REMOVED
                    : Status.PEER_REMOVED;
        }

        private void readState(SyncStartProto state) throws InvalidDataException {
            available = clocks(state);
            peer = author(state);
            try {
                removals = ActiveNodeStore.fromProto(state.getRemovalsList());
            } catch (IllegalArgumentException e) {
                throw new InvalidDataException("Malformed removal");
            }
        }

        /** {@code null} if the other node did not send it. */
        private static AuthorId author(SyncStartProto state) throws InvalidDataException {
            var id = state.getAuthorId();
            try {
                return id.isEmpty() ? null : AuthorId.fromBytes(id.toByteArray());
            } catch (IllegalArgumentException e) {
                throw new InvalidDataException("Malformed author id");
            }
        }

        /** While joining, the nodes of the unit are not known yet. */
        private OperationBasedSyncUnit.PeerStatus peerStatus() {
            OperationBasedSyncUnit<?> base = unit;
            return read(() -> unit.isJoining() ? OperationBasedSyncUnit.PeerStatus.ACCEPTED
                    : base.peerStatus(peer, available, removals));
        }

        private static Map<AuthorId, Long> clocks(SyncStartProto state) throws InvalidDataException {
            try {
                return AuthorClocksHelper.fromProto(state.getClocksList());
            } catch (IllegalArgumentException e) {
                throw new InvalidDataException("Malformed author id");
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

        private void add(OperationChunkProto chunk) throws InvalidDataException {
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
            if (part == 0 && offset > OperationList.MAX_OBJECT_BYTES)
                throw new InvalidDataException("The operation object is too large");

            if (currentParts != null) {
                if (currentParts.size() <= part)
                    currentParts.add(new ByteArrayOutputStream());
                currentParts.get(part).writeBytes(data);
            }
            change(timestamp, () -> unit.receive(timestamp, chunk.getPart(), chunk.getOffset(), data));
            bufferedBytes += data.length;
            receivedBytes += data.length;
            if (chunk.getLastOfOperation())
                complete();
            if (bufferedBytes >= WRITE_BYTES || changes.size() >= MAX_CHANGES)
                write();
        }

        private void start(TimestampP2P timestamp, OperationChunkProto chunk) throws InvalidDataException {
            long clock = timestamp.counter();
            AuthorId author = timestamp.authorId();
            if (previous != null && timestamp.compareTo(previous) <= 0)
                throw new InvalidDataException("The operations are not in order");
            if (clock <= receivedClocks.getOrDefault(author, 0L) || clock > available.getOrDefault(author, 0L))
                throw new InvalidDataException("The operation was not requested, or not announced");
            if (timestamp.compareTo(baseSnapshot) <= 0)
                throw new InvalidDataException("The operation is not after the base snapshot");
            var state = incompleteOperations.get(timestamp);
            boolean continued = state != null && chunk.getPart() == state.getPart()
                    && chunk.getOffset() == state.getOffset();
            if (!continued && (chunk.getPart() != 0 || chunk.getOffset() != 0))
                throw new InvalidDataException("The start of the operation is missing");
            part = chunk.getPart();
            offset = chunk.getOffset();
            // The incomplete operation of the author is not used if the other node starts
            // it from the beginning, or does not have it. In both cases it cannot be valid.
            for (var other : List.copyOf(incompleteOperations.keySet())) {
                if (!other.authorId().equals(author))
                    continue;
                incompleteOperations.remove(other);
                if (!continued)
                    change(other, () -> unit.discardReceive(other));
            }
            current = timestamp;
            currentParts = continued ? null : new ArrayList<>();
            changesBefore = changes.size();
        }

        /** Verifies the current operation after all of its data has been received. */
        private void complete() throws InvalidDataException {
            if (currentParts == null)
                write();
            if (!isValid())
                throw new InvalidDataException("The signature of operation " + current + " is not valid");
            TimestampP2P timestamp = current;
            change(timestamp, () -> unit.completeReceive(timestamp));
            receivedClocks.put(timestamp.authorId(), timestamp.counter());
            previous = timestamp;
            current = null;
            currentParts = null;
            count++;
        }

        private boolean isValid() {
            TimestampP2P timestamp = current;
            byte[] object = currentParts != null ? currentParts.get(0).toByteArray()
                    : read(() -> unit.operations.log.read(timestamp, 0, 0, OperationList.MAX_OBJECT_BYTES));
            SignedOperationProto operation;
            try {
                operation = SignedOperationProto.parseFrom(object);
            } catch (InvalidProtocolBufferException e) {
                return false;
            }
            var hasher = new PartsHasher().addPart(operation.getData().toByteArray());
            for (int i = 1; i <= part; i++) {
                int hashed = i;
                if (currentParts != null)
                    hasher.addPart(currentParts.get(i).toByteArray());
                else
                    hasher.addPart(read(() -> unit.operations.log.length(timestamp, hashed)), position -> {
                        responseReader.keepAlive();
                        return read(() -> unit.operations.log.read(timestamp, hashed, position,
                                PartsHasher.CHUNK_SIZE));
                    });
            }
            // the method is only accessible in the base class
            OperationBasedSyncUnit<?> base = unit;
            var key = read(() -> base.signingKey(timestamp));
            return SignedOperations.verify(timestamp, hasher.finish(), operation.getSignature(), key);
        }

        /** Removes the data of the operation being received. */
        private void discardCurrent() {
            if (current == null)
                return;
            TimestampP2P timestamp = current;
            if (currentParts != null)
                // nothing has been written yet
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
            node.modifySilently(() -> {
                checkAvailable();
                // could have been removed in the meantime
                if (peerStatus() != OperationBasedSyncUnit.PeerStatus.ACCEPTED)
                    throw new IllegalStateException("The other node has been removed from the sync unit");
                // Has been checked when the data arrived. In the meantime, this node could only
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
                currentParts = null;
            listener.written(count, receivedBytes);
            responseReader.keepAlive();
        }

        private <T> T read(Supplier<T> reader) {
            return node.read(() -> {
                checkAvailable();
                return reader.get();
            });
        }

        private void checkAvailable() {
            if (node.findAnyUserSyncUnit(unit.owner) != unit)
                throw new IllegalStateException("The user has been removed");
        }
    }
}
