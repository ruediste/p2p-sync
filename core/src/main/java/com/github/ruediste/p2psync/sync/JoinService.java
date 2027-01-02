package com.github.ruediste.p2psync.sync;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.PartTransferHelper;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Join.JoinRequestProto;
import com.github.ruediste.p2psync.proto.Join.JoinResponseProto;
import com.github.ruediste.p2psync.proto.Join.JoinStartProto;
import com.github.ruediste.p2psync.proto.Join.JoinStateProto;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotChunkProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotPositionProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantAddOperationProto;
import com.github.ruediste.p2psync.storage.SerializedTree;
import com.github.ruediste.p2psync.sync.SyncResult.Status;
import com.github.ruediste.p2psync.util.LoggedError;
import com.google.protobuf.ByteString;

/**
 * Lets another device add this one to a sync unit, and retrieves a snapshot from
 * it, see {@code doc/core-concepts.md}. The later operations are retrieved from
 * the same device by the {@link SyncService} afterwards. The counterpart on the
 * other device is the
 * {@link JoinResponseService}.
 *
 * <p>
 * The device lock is only held to access a limited amount of data. It must not be
 * held when calling this service.
 */
public final class JoinService {
    private static final Logger LOG = LoggerFactory.getLogger(JoinService.class);
    /** The received data is written once this amount has been reached. */
    private static final int WRITE_BYTES = 1024 * 1024;
    /** Limits the changes per transaction if the entries are small. */
    private static final int MAX_CHUNKS = 1000;
    /** How many entries are checked while holding the device lock. */
    private static final int CHECK_ENTRIES = 200;

    private final Device device;
    private final ProfileProofProtocol profileProofs;
    private final JoinProtocol protocol;

    public JoinService(Device device, ProfileProofProtocol profileProofs, JoinProtocol protocol) {
        this.device = device;
        this.profileProofs = profileProofs;
        this.protocol = protocol;
    }

    /**
     * Has to be called each time before retrieving operations for a unit which is
     * being joined. If the unit has a snapshot of the other device already, only
     * makes
     * sure that it still knows this one. If the snapshot is of a different device,
     * everything is discarded once the other one starts sending, see
     * {@link OperationBasedSyncUnit#joinSupplier()}.
     *
     * @param written called whenever some of the data has been written, with the
     *                number of bytes received
     * @return {@link Status#COMPLETED} if the unit has a snapshot now
     * @throws RuntimeException if the transfer was interrupted. The data received
     *                          so far is kept, and the next transfer continues
     *                          there if the other device still has the same snapshot.
     */
    SyncResult join(Connection connection, OperationBasedSyncUnit<?> unit, LongConsumer written) {
        if (!unit.startReceiving())
            return new SyncResult(Status.BUSY, 0);
        try {
            var receiver = new Receiver(unit, ByteString.copyFrom(connection.secureSession().getRemoteId().getBytes()),
                    written);
            Status status;
            try {
                status = protocol.request(connection, device.read(unit::supplyingProfiles), receiver.request(),
                        receiver::receive);
                // the other device does not have to wait for this
                if (status == Status.COMPLETED)
                    receiver.complete();
            } catch (InvalidSnapshotException e) {
                LOG.warn("Peer {} sent an invalid snapshot of unit {}: {}",
                        connection.secureSession().getRemoteId(), unit.id, new LoggedError(e));
                receiver.discard();
                status = Status.INVALID;
            }
            if (status == Status.NOT_HOSTED && unit instanceof ProfileSyncUnit profileUnit)
                profileProofs.forgetProof(connection, profileUnit.owner);
            return new SyncResult(status, 0);
        } finally {
            unit.endReceiving();
        }
    }

    /** Allows passing an {@link InvalidDataException} through the protocol. */
    private static final class InvalidSnapshotException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidSnapshotException(InvalidDataException cause) {
            super(cause.getMessage(), cause);
        }
    }

    /** Receives the snapshot sent in response to a request. */
    private final class Receiver {
        private final OperationBasedSyncUnit<?> unit;
        private final ByteString peerId;
        private final LongConsumer written;
        /** What has been received from this peer before. */
        private final JoinStateProto initialState;
        /** Only used to check the format of the chunks. */
        private final List<SerializedTree> trees;
        private JoinProtocol.ResponseReader<JoinResponseProto> responseReader;
        /** The timestamp of the snapshot, {@code null} if none is needed anymore. */
        private TimestampP2P timestamp;
        private Map<ParticipantId, Long> clocks;
        /** Whether the unit contains data of this snapshot. */
        private boolean started;
        /** After the last chunk received, {@code null} at the beginning. */
        private SnapshotPositionProto position;
        /** The chunks which have not been written yet. */
        private final List<SnapshotChunkProto> chunks = new ArrayList<>();
        private int bufferedBytes;
        private long receivedBytes;

        Receiver(OperationBasedSyncUnit<?> unit, ByteString peerId, LongConsumer written) {
            this.unit = unit;
            this.peerId = peerId;
            this.written = written;
            initialState = read(() -> this.unit.joinSupplier().getPeerId().equals(peerId) ? this.unit.joinState()
                    : JoinStateProto.getDefaultInstance());
            trees = read(this.unit::snapshotTrees);
        }

        JoinRequestProto request() {
            return JoinRequestProto.newBuilder().setUnitId(unit.id.toProto())
                    .setParticipant(ParticipantAddOperationProto.newBuilder()
                            .setParticipantId(ByteString.copyFrom(unit.participantId.bytes()))
                            .setDeviceName(device.name()).setSupportedVersion(unit.supportedVersion()))
                    .setStateFormat(unit.type.stateFormat)
                    .setState(initialState).build();
        }

        Status receive(JoinProtocol.ResponseReader<JoinResponseProto> responseReader) {
            this.responseReader = responseReader;
            try {
                JoinResponseProto first = responseReader.next();
                if (first.hasRejected())
                    return Status.of(first.getRejected());
                if (!first.hasStart())
                    throw new InvalidDataException("The start is missing");
                start(first.getStart());
                JoinResponseProto response;
                while ((response = next()).hasChunk())
                    add(response.getChunk());
                if (!response.hasEnd() || position != null && !position.getPartComplete())
                    throw new InvalidDataException("Unexpected response");
                write();
                return Status.COMPLETED;
            } catch (InvalidDataException e) {
                throw new InvalidSnapshotException(e);
            }
        }

        private void start(JoinStartProto start) throws InvalidDataException {
            if (start.hasSnapshot() == initialState.getSnapshotReceived())
                throw new InvalidDataException("The snapshot is missing, or not expected");
            if (!start.hasSnapshot()) {
                continueWithSupplier();
                return;
            }
            try {
                timestamp = TimestampP2P.fromProto(start.getSnapshot().getTimestamp());
                clocks = AuthorClocksHelper.fromProto(start.getClocksList());
                ParticipantId.fromBytes(start.getSnapshot().getParticipantId().toByteArray()); // checks the format
            } catch (IllegalArgumentException e) {
                throw new InvalidDataException("Malformed start");
            }
            if (!OperationBasedSyncUnit.isValidSnapshot(timestamp, clocks))
                throw new InvalidDataException("The timestamp or a clock value is out of range");
            if (!ParticipantStore.isValidName(start.getDeviceName()))
                throw new InvalidDataException("The device name is too long");
            // the other device should have rejected the request
            if (start.getUnitVersion() < 0 || start.getUnitVersion() > unit.supportedVersion()
                    || start.getStateFormat() != unit.type.stateFormat)
                throw new InvalidDataException("The version of the snapshot is not supported");
            if (start.getContinued()) {
                if (!initialState.hasPosition() || !start.getSnapshot().equals(initialState.getSnapshot()))
                    throw new InvalidDataException("There is nothing to be continued");
                position = initialState.getPosition();
                continueWithSupplier();
            } else
                modify(() -> unit.startSnapshot(start.getSnapshot(), start.getUnitVersion(),
                        JoinSupplierProto.newBuilder().setPeerId(peerId).setDeviceName(start.getDeviceName()).build()));
            started = true;
        }

        private void continueWithSupplier() {
            if (read(() -> unit.joinSupplier().getSwitchAllowed()))
                modify(unit::continueWithSupplier);
        }

        /**
         * Waits for the next response. If this fails, the data received so far is kept.
         */
        private JoinResponseProto next() {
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

        private void add(SnapshotChunkProto chunk) throws InvalidDataException {
            if (timestamp == null)
                throw new InvalidDataException("No snapshot was requested");
            if (!isValid(chunk))
                throw new InvalidDataException("Malformed chunk of tree " + chunk.getTree());
            if (!isNext(chunk))
                throw new InvalidDataException("Unexpected position");
            chunks.add(chunk);
            position = SnapshotReader.positionAfter(chunk);
            bufferedBytes += chunk.getData().size();
            receivedBytes += chunk.getData().size();
            if (bufferedBytes >= WRITE_BYTES || chunks.size() >= MAX_CHUNKS)
                write();
        }

        private boolean isValid(SnapshotChunkProto chunk) {
            if (chunk.getTree() < 0 || chunk.getTree() >= trees.size()
                    || chunk.getData().size() > PartTransferHelper.MAX_CHUNK_BYTES)
                return false;
            var tree = trees.get(chunk.getTree());
            byte[] key = chunk.getKey().toByteArray();
            byte[] data = chunk.getData().toByteArray();
            // part 0 is an object, which has to be loaded into memory
            return tree.isValidKey(key)
                    && tree.canWrite(key, chunk.getPart(), chunk.getOffset(), data, chunk.getLastOfPart())
                    && (chunk.getPart() != 0
                            || chunk.getOffset() <= OperationList.MAX_OBJECT_BYTES - data.length)
                    && (chunk.getTree() != 0 || ShortParticipantIdMap.canAdd(key, data));
        }

        /** Whether the chunk is after the previous one, and does not leave a gap. */
        private boolean isNext(SnapshotChunkProto chunk) {
            if (position == null)
                return chunk.getOffset() == 0;
            int order = Integer.compare(chunk.getTree(), position.getTree());
            if (order == 0)
                order = Arrays.compareUnsigned(chunk.getKey().toByteArray(), position.getKey().toByteArray());
            if (order == 0)
                order = Integer.compare(chunk.getPart(), position.getPart());
            return position.getPartComplete() ? order > 0 && chunk.getOffset() == 0
                    : order == 0 && chunk.getOffset() == position.getOffset();
        }

        private void write() {
            if (chunks.isEmpty())
                return;
            modify(() -> unit.receiveSnapshot(chunks));
            chunks.clear();
            bufferedBytes = 0;
            written.accept(receivedBytes);
            responseReader.keepAlive();
        }

        /** Checks the snapshot after all of it has been received, and uses it. */
        void complete() {
            if (timestamp == null)
                return;
            // otherwise, all later operations would be ignored
            if (!timestamp.equals(OperationBasedSyncUnit.INITIAL_SNAPSHOT)
                    && read(() -> unit.participantStore.active().isEmpty()))
                throw new InvalidSnapshotException(new InvalidDataException("There are no active devices"));
            for (var check : read(() -> unit.snapshotChecks(clocks))) {
                while (!check.isComplete()) {
                    if (!read(() -> check.next(CHECK_ENTRIES)))
                        throw new InvalidSnapshotException(new InvalidDataException("The entries are not consistent"));
                }
            }
            modify(() -> unit.completeSnapshot(timestamp, clocks));
        }

        /** Removes an invalid snapshot, so the next transfer starts again. */
        void discard() {
            if (started)
                modify(unit::discardJoining);
        }

        private void modify(Runnable modification) {
            device.modifySilently(() -> {
                checkAvailable();
                modification.run();
                return null;
            });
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
