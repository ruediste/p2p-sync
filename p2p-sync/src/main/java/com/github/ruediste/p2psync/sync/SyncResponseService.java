package com.github.ruediste.p2psync.sync;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.github.ruediste.p2psync.identity.AuthorId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.PartTransferHelper;
import com.github.ruediste.p2psync.proto.Sync.IncompleteOperationProto;
import com.github.ruediste.p2psync.proto.Sync.NodeAddOperationProto;
import com.github.ruediste.p2psync.proto.Sync.OperationChunkProto;
import com.github.ruediste.p2psync.proto.Sync.SyncEndProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.proto.Sync.SyncStartProto;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * Supplies other nodes with the operations they are missing, see
 * {@code doc/core-concepts.md}. Called by the {@link SyncProtocol}, which
 * passes callbacks to exchange data with the other node. The counterpart is the
 * {@link SyncService} of the other node.
 *
 * <p>
 * The node lock is only held to read a limited amount of data. It must not be
 * held when calling this service.
 */
public final class SyncResponseService {
    /** The number of operations examined at once while holding the node lock. */
    static final int PAGE_SIZE = 200;

    /**
     * An operation to be sent.
     *
     * @param parts the data, or {@code null} if it is too large to be read at once
     */
    private record Operation(TimestampP2P timestamp, List<Long> lengths, List<byte[]> parts) {
    }

    /**
     * A section of the operation log, read at once while holding the node lock. The
     * lock is released while sending the page, as this can take any amount of time.
     *
     * <p>
     * A page ends after examining {@link #PAGE_SIZE} operations, or once it
     * contains {@link PartTransfer#READ_BYTES} of data. This limits how long the
     * lock is held, and the memory required. The data of an operation which does
     * not fit is read while sending it.
     *
     * @param operations those the requesting node is missing, can be empty
     * @param next       the start of the next page, {@code null} at the end of the
     *                   log. If this operation is removed in the meantime, because
     *                   it was incomplete and not valid, the page starts at the
     *                   following one.
     */
    private record Page(List<Operation> operations, TimestampP2P next) {
    }

    private final Node node;

    public SyncResponseService(Node node) {
        this.node = node;
    }

    /**
     * Answers a request.
     *
     * @param provesUser     challenges the requesting node to prove that it hosts a
     *                       user
     * @param responseSender sends a response to the requesting node
     */
    void respond(SyncRequestProto request, Predicate<UserId> provesUser, Consumer<SyncResponseProto> responseSender) {
        FullGuid unitId = FullGuid.fromProto(request.getUnitId());
        UserId owner = UserSyncUnit.owner(unitId);
        if (!unitId.equals(UserSyncUnit.syncUnitId(owner)) || node.hostedUserKeys(List.of(owner)).isEmpty()) {
            reject(SyncRejectionProto.SYNC_NOT_HOSTED, responseSender);
            return;
        }
        // the operations contain private data
        if (!provesUser.test(owner)) {
            reject(SyncRejectionProto.SYNC_NOT_PROVEN, responseSender);
            return;
        }
        UserSyncUnit unit = node.read(() -> node.findUserSyncUnit(owner));
        if (unit == null) {
            reject(SyncRejectionProto.SYNC_UNIT_UNAVAILABLE, responseSender);
            return;
        }
        if (request.hasJoining())
            addNode(unit, request.getJoining());
        new ResponseSender(unit, request, responseSender).send();
    }

    /** Has to be done before reading the clocks, so the new node receives this. */
    private void addNode(UserSyncUnit unit, NodeAddOperationProto joining) {
        var author = AuthorId.fromBytes(joining.getAuthorId().toByteArray());
        if (node.read(() -> unit.activeNodes.contains(author)))
            return;
        node.modify(() -> {
            if (node.findUserSyncUnit(unit.owner) != unit)
                throw new IllegalStateException("The user has been removed");
            unit.addNode(author, joining.getNodeName());
        });
    }

    private static void reject(SyncRejectionProto reason, Consumer<SyncResponseProto> responseSender) {
        responseSender.accept(SyncResponseProto.newBuilder().setRejected(reason).build());
    }

    /** Sends the missing operations. */
    private final class ResponseSender {
        private final UserSyncUnit unit;
        private final Consumer<SyncResponseProto> responseSender;
        private final Map<AuthorId, Long> requesterClocks = new HashMap<>();
        private final Map<TimestampP2P, IncompleteOperationProto> positions = new HashMap<>();
        /**
         * What is sent. Not extended while sending: operations retrieved in the
         * meantime can be before those already sent, so sending a later one of the same
         * author would leave a gap.
         */
        private final Map<AuthorId, Long> clocks;

        ResponseSender(UserSyncUnit unit, SyncRequestProto request, Consumer<SyncResponseProto> responseSender) {
            this.unit = unit;
            this.responseSender = responseSender;
            for (var progress : request.getAuthorsList()) {
                var author = AuthorId.fromBytes(progress.getAuthorId().toByteArray());
                requesterClocks.put(author, progress.getClock());
                if (progress.hasIncomplete())
                    positions.put(new TimestampP2P(progress.getIncomplete().getClock(), author),
                            progress.getIncomplete());
            }
            clocks = read(unit::receivedClocks);
        }

        void send() {
            responseSender.accept(SyncResponseProto.newBuilder()
                    .setStart(SyncStartProto.newBuilder().addAllClocks(AuthorClocksHelper.toProto(clocks))).build());
            TimestampP2P next = firstMissing();
            while (next != null) {
                TimestampP2P start = next;
                Page page = read(() -> readPage(start));
                page.operations.forEach(this::send);
                next = page.next;
            }
            responseSender.accept(SyncResponseProto.newBuilder().setEnd(SyncEndProto.getDefaultInstance()).build());
        }

        private long requesterClock(AuthorId author) {
            return requesterClocks.getOrDefault(author, 0L);
        }

        /**
         * A timestamp before which nothing is missing. Only considers authors with
         * missing operations. Otherwise, a node which has not authored anything for a
         * long time would cause the whole log to be examined. Returns {@code null} if
         * nothing is missing.
         */
        private TimestampP2P firstMissing() {
            var first = clocks.entrySet().stream()
                    .filter(entry -> entry.getValue() > requesterClock(entry.getKey()))
                    .mapToLong(entry -> requesterClock(entry.getKey()) + 1).min();
            return first.isEmpty() ? null
                    : new TimestampP2P(first.getAsLong(), AuthorId.fromBytes(new byte[AuthorId.LENGTH]));
        }

        private boolean isMissing(TimestampP2P timestamp) {
            return timestamp.counter() > requesterClock(timestamp.authorId())
                    && timestamp.counter() <= clocks.getOrDefault(timestamp.authorId(), 0L);
        }

        /** The caller holds the node lock. */
        private Page readPage(TimestampP2P start) {
            var log = unit.operations.log;
            var operations = new ArrayList<Operation>();
            long remaining = PartTransferHelper.READ_BYTES;
            TimestampP2P timestamp = log.contains(start, 0) ? start : log.higherKey(start);
            for (int i = 0; timestamp != null && i < PAGE_SIZE && remaining > 0; i++) {
                if (isMissing(timestamp)) {
                    TimestampP2P key = timestamp;
                    var lengths = log.parts(key).stream().map(part -> log.length(key, part)).toList();
                    long size = lengths.stream().mapToLong(length -> length).sum();
                    List<byte[]> parts = null;
                    if (size <= remaining) {
                        parts = new ArrayList<>();
                        for (int part = 0; part < lengths.size(); part++)
                            parts.add(log.read(key, part, 0, PartTransferHelper.READ_BYTES));
                    }
                    operations.add(new Operation(key, lengths, parts));
                    remaining -= size;
                }
                timestamp = log.higherKey(timestamp);
            }
            return new Page(operations, timestamp);
        }

        /**
         * Sends an operation, starting at the position up to which the requester has
         * it.
         */
        private void send(Operation operation) {
            int lastPart = operation.lengths.size() - 1;
            int firstPart = 0;
            long offset = 0;
            var position = positions.get(operation.timestamp);
            // if the position does not exist, the data of the requester cannot be valid
            if (position != null && position.getPart() >= 0 && position.getPart() <= lastPart
                    && position.getOffset() >= 0
                    && position.getOffset() <= operation.lengths.get(position.getPart())) {
                firstPart = position.getPart();
                offset = position.getOffset();
            }
            for (int i = firstPart; i <= lastPart; i++) {
                int part = i;
                PartTransferHelper.send(offset, operation.lengths.get(part),
                        start -> readPart(operation, part, start),
                        (start, data, lastOfPart) -> responseSender.accept(SyncResponseProto.newBuilder()
                                .setChunk(OperationChunkProto.newBuilder()
                                        .setTimestamp(operation.timestamp.toProto())
                                        .setPart(part)
                                        .setOffset(start)
                                        .setData(data)
                                        .setLastOfOperation(lastOfPart && part == lastPart))
                                .build()));
                offset = 0;
            }
        }

        private byte[] readPart(Operation operation, int part, long offset) {
            if (operation.parts == null)
                return read(() -> unit.operations.log.read(operation.timestamp, part, offset,
                        PartTransferHelper.READ_BYTES));
            byte[] data = operation.parts.get(part);
            return offset == 0 ? data : Arrays.copyOfRange(data, (int) offset, data.length);
        }

        private <T> T read(Supplier<T> reader) {
            return node.read(() -> {
                if (node.findUserSyncUnit(unit.owner) != unit)
                    throw new IllegalStateException("The user has been removed");
                return reader.get();
            });
        }
    }
}
