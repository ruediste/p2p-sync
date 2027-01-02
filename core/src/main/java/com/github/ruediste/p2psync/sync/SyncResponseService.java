package com.github.ruediste.p2psync.sync;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.github.ruediste.p2psync.reception.ReceptionService;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.PartTransferHelper;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.proto.Sync.IncompleteOperationProto;
import com.github.ruediste.p2psync.proto.Sync.OperationChunkProto;
import com.github.ruediste.p2psync.proto.Sync.SyncEndProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.proto.Sync.SyncStartProto;
import com.google.protobuf.ByteString;

/**
 * Supplies other devices with the operations they are missing, see
 * {@code doc/core-concepts.md}. Called by the {@link SyncProtocol}, which
 * passes callbacks to exchange data with the other device. The counterpart is the
 * {@link SyncService} of the other device.
 *
 * <p>
 * The device lock is only held to read a limited amount of data. It must not be
 * held when calling this service.
 */
public final class SyncResponseService {
    /** The number of operations examined at once while holding the device lock. */
    static final int PAGE_SIZE = 200;

    /**
     * An operation to be sent.
     *
     * @param parts the data, or {@code null} if it is too large to be read at once
     */
    private record Operation(TimestampP2P timestamp, List<Long> lengths, List<byte[]> parts) {
    }

    /**
     * A section of the operation log, read at once while holding the device lock. The
     * lock is released while sending the page, as this can take any amount of time.
     *
     * <p>
     * A page ends after examining {@link #PAGE_SIZE} operations, or once it
     * contains {@link PartTransfer#READ_BYTES} of data. This limits how long the
     * lock is held, and the memory required. The data of an operation which does
     * not fit is read while sending it.
     *
     * @param operations those the requesting device is missing, can be empty
     * @param next       the start of the next page, {@code null} at the end of the
     *                   log. If this operation is removed in the meantime, because
     *                   it was incomplete and not valid, the page starts at the
     *                   following one.
     */
    private record Page(List<Operation> operations, TimestampP2P next) {
    }

    private final UnitAccessService access;

    private final ReceptionService reception;

    public SyncResponseService(Device device) {
        reception = new ReceptionService(device);
        access = new UnitAccessService(device);
    }

    /**
     * Answers a request.
     *
     * For the parameters see {@link UnitTransferProtocol.Responder#respond}.
     */
    void respond(SyncRequestProto request, Function<Set<ProfileId>, Set<ProfileId>> provenProfiles,
            Consumer<SyncResponseProto> responseSender) {
        var proven = new HashSet<ProfileId>();
        OperationBasedSyncUnit<?> unit = access.requestedUnit(request.getUnitId(), profiles -> {
            var result = provenProfiles.apply(profiles);
            proven.addAll(result);
            return result;
        },
                reason -> responseSender
                        .accept(SyncResponseProto.newBuilder().setRejected(reason).build()),
                // The other device could have removed the author of the removal before, see
                // OperationBasedSyncUnit.isRemovalEffective(). It does not get any operations
                // even then, as this cannot be verified
                removed -> responseSender.accept(new ResponseSender(removed, request, responseSender)
                        .profileRemoved()));
        if (unit == null)
            return;
        var sender = new ResponseSender(unit, request, responseSender);
        SyncResponseProto rejection = sender.start(proven);
        // The access could have been removed since it was checked, as verifying the
        // proof takes time. The other device must not join again and lose its copy then
        if (rejection != null && rejection.getRejected() == SyncRejectionProto.SYNC_PARTICIPANT_REMOVED
                && provenProfiles.apply(access.read(unit, unit::accessProfiles)).isEmpty())
            rejection = sender.profileRemoved();
        if (rejection != null)
            responseSender.accept(rejection);
        else
            sender.send();
    }

    /** Sends the missing operations. */
    private final class ResponseSender {
        private final OperationBasedSyncUnit<?> unit;
        private final Consumer<SyncResponseProto> responseSender;
        private final Map<ParticipantId, Long> requesterClocks = new HashMap<>();
        private final Map<TimestampP2P, IncompleteOperationProto> positions = new HashMap<>();
        /**
         * What is sent. Not extended while sending: operations retrieved in the
         * meantime can be before those already sent, so sending a later one of the same
         * author would leave a gap.
         */
        private Map<ParticipantId, Long> clocks;
        /** {@code null} if the requesting device did not send it. */
        private final ParticipantId requester;
        private final Map<ParticipantId, TimestampP2P> requesterRemovals;
        private SyncStartProto start;

        ResponseSender(OperationBasedSyncUnit<?> unit, SyncRequestProto request,
                Consumer<SyncResponseProto> responseSender) {
            this.unit = unit;
            this.responseSender = responseSender;
            requester = request.getParticipantId().isEmpty() ? null
                    : ParticipantId.fromBytes(request.getParticipantId().toByteArray());
            requesterRemovals = ParticipantStore.fromProto(request.getRemovalsList());
            for (var progress : request.getAuthorsList()) {
                var author = ParticipantId.fromBytes(progress.getParticipantId().toByteArray());
                requesterClocks.put(author, progress.getClock());
                if (progress.hasIncomplete())
                    positions.put(new TimestampP2P(progress.getIncomplete().getClock(), author),
                            progress.getIncomplete());
            }
        }

        /**
         * Has to be called first. Operations missing on the other device are not removed
         * while sending: either this device waits for its acknowledgment, or it does not
         * know the other one yet, which then got all removable operations while
         * joining, see {@link OperationBasedSyncUnit#joinSupplier()}.
         *
         * @return the reason for rejecting the request, or {@code null}. If some of the
         *         missing operations have been removed, sending the others would leave
         *         a
         *         gap.
         * @param proven the profiles the requesting device has proven
         */
        SyncResponseProto start(Set<ProfileId> proven) {
            return read(() -> {
                switch (unit.peerStatus(requester, requesterClocks, requesterRemovals)) {
                    case REMOVED, CONFLICT -> {
                        return rejection(SyncRejectionProto.SYNC_PARTICIPANT_REMOVED).setRejectedBy(state())
                                .setRemovalCompleted(unit.isRemovalCompleted(requester, requesterClocks)).build();
                    }
                    case ACCEPTED -> {
                        // continue below
                    }
                }
                if (unit.isTruncatedAfter(requesterClocks))
                    return rejection(SyncRejectionProto.SYNC_TRUNCATED)
                            .setRejectedBy(SyncStartProto.newBuilder().setRequirement(unit.requirement())).build();
                start = state().toBuilder().addAllReceivedUntil(reception.localRows(unit, proven)).build();
                clocks = AuthorClocksHelper.fromProto(start.getClocksList());
                return null;
            });
        }

        SyncResponseProto profileRemoved() {
            return read(() -> {
                var state = SyncStartProto.newBuilder().setRequirement(unit.requirement())
                        .setParticipantId(ByteString.copyFrom(unit.participantId.bytes()))
                        .addAllRemovals(ParticipantStore.toProto(unit.participantStore.removals()));
                // tells the requesting device which of its changes have not been received
                if (requester != null)
                    state.addAllClocks(AuthorClocksHelper.toProto(Map.of(requester, unit.receivedClock(requester))));
                return rejection(SyncRejectionProto.SYNC_PROFILE_REMOVED).setRejectedBy(state)
                        .setRemovalCompleted(unit.isRemovalCompleted(requester, requesterClocks)).build();
            });
        }

        private static SyncResponseProto.Builder rejection(SyncRejectionProto reason) {
            return SyncResponseProto.newBuilder().setRejected(reason);
        }

        /** The caller holds the device lock. */
        private SyncStartProto state() {
            return SyncStartProto.newBuilder().addAllClocks(AuthorClocksHelper.toProto(unit.receivedClocks()))
                    .setParticipantId(ByteString.copyFrom(unit.participantId.bytes()))
                    .addAllRemovals(ParticipantStore.toProto(unit.participantStore.removals()))
                    .setRequirement(unit.requirement()).build();
        }

        void send() {
            responseSender.accept(SyncResponseProto.newBuilder().setStart(start).build());
            TimestampP2P next = firstMissing();
            while (next != null) {
                TimestampP2P start = next;
                Page page = read(() -> readPage(start));
                page.operations.forEach(this::send);
                next = page.next;
            }
            responseSender.accept(SyncResponseProto.newBuilder().setEnd(SyncEndProto.getDefaultInstance()).build());
        }

        private long requesterClock(ParticipantId author) {
            return requesterClocks.getOrDefault(author, 0L);
        }

        /**
         * A timestamp before which nothing is missing. Only considers authors with
         * missing operations. Otherwise, a device which has not authored anything for a
         * long time would cause the whole log to be examined. Returns {@code null} if
         * nothing is missing.
         */
        private TimestampP2P firstMissing() {
            var first = clocks.entrySet().stream()
                    .filter(entry -> entry.getValue() > requesterClock(entry.getKey()))
                    .mapToLong(entry -> requesterClock(entry.getKey()) + 1).min();
            return first.isEmpty() ? null
                    : new TimestampP2P(first.getAsLong(), ParticipantId.fromBytes(new byte[ParticipantId.LENGTH]));
        }

        private boolean isMissing(TimestampP2P timestamp) {
            return timestamp.counter() > requesterClock(timestamp.participantId())
                    && timestamp.counter() <= clocks.getOrDefault(timestamp.participantId(), 0L);
        }

        /** The caller holds the device lock. */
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
            return access.read(unit, reader);
        }
    }
}
