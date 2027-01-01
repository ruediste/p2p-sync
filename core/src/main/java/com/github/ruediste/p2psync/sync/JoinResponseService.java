package com.github.ruediste.p2psync.sync;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.PartTransferHelper;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Join.JoinRequestProto;
import com.github.ruediste.p2psync.proto.Join.JoinResponseProto;
import com.github.ruediste.p2psync.proto.Join.JoinStartProto;
import com.github.ruediste.p2psync.proto.Join.JoinStateProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotChunkProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotPositionProto;
import com.github.ruediste.p2psync.proto.Sync.SyncEndProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantAddOperationProto;

/**
 * Adds other devices to a sync unit and supplies them with a snapshot, see
 * {@code doc/core-concepts.md}. Called by the {@link JoinProtocol}. The
 * counterpart is the {@link JoinService} of the other device.
 *
 * <p>
 * The device lock is only held to read a limited amount of data. It must not be
 * held when calling this service.
 */
public final class JoinResponseService {
    /** The number of chunks read at once while holding the device lock. */
    private static final int PAGE_SIZE = 200;

    private final Device device;
    private final UnitAccessService access;

    public JoinResponseService(Device device) {
        this.device = device;
        access = new UnitAccessService(device);
    }

    /**
     * Answers a request. For the parameters see
     * {@link UnitTransferProtocol.Responder#respond}.
     */
    void respond(JoinRequestProto request, Function<Set<ProfileId>, Set<ProfileId>> provenProfiles,
            Consumer<JoinResponseProto> responseSender) {
        OperationBasedSyncUnit<?> unit = access.requestedUnit(request.getUnitId(), provenProfiles,
                reason -> responseSender
                        .accept(JoinResponseProto.newBuilder().setRejected(reason).build()),
                removed -> responseSender.accept(JoinResponseProto.newBuilder()
                        .setRejected(SyncRejectionProto.SYNC_PROFILE_REMOVED).build()));
        if (unit == null)
            return;
        if (access.read(unit, unit::hasLeft)) {
            responseSender.accept(
                    JoinResponseProto.newBuilder().setRejected(SyncRejectionProto.SYNC_UNIT_UNAVAILABLE).build());
            return;
        }
        // Otherwise, all devices would wait for the acknowledgments of a device which cannot join
        if (!access.read(unit, () -> OperationBasedSyncUnit.isMet(unit.requirement(),
                request.getParticipant().getSupportedVersion(), request.getStateFormat()))) {
            responseSender.accept(
                    JoinResponseProto.newBuilder().setRejected(SyncRejectionProto.SYNC_UPDATE_REQUIRED).build());
            return;
        }
        // has to be done before sending anything else
        addParticipant(unit, request.getParticipant(), provenProfiles.apply(access.read(unit, unit::accessProfiles)));
        // removed while joining
        if (!access.read(unit, () -> unit.participantStore
                .isActive(ParticipantId.fromBytes(request.getParticipant().getParticipantId().toByteArray())))) {
            responseSender.accept(
                    JoinResponseProto.newBuilder().setRejected(SyncRejectionProto.SYNC_PARTICIPANT_REMOVED).build());
            return;
        }
        if (request.getState().getSnapshotReceived())
            responseSender.accept(
                    JoinResponseProto.newBuilder().setStart(JoinStartProto.getDefaultInstance()).build());
        else
            sendSnapshot(unit, request.getState(), responseSender);
        responseSender.accept(JoinResponseProto.newBuilder().setEnd(SyncEndProto.getDefaultInstance()).build());
    }

    private void addParticipant(
            OperationBasedSyncUnit<?> unit, ParticipantAddOperationProto added, Set<ProfileId> profiles) {
        var author = ParticipantId.fromBytes(added.getParticipantId().toByteArray());
        if (!access.read(unit, () -> unit.participantStore.contains(author)))
            access.modify(unit, () -> profiles.stream().filter(unit.accessProfiles()::contains).sorted().findFirst()
                    .ifPresent(profile -> unit.addParticipant(author, added.getDeviceName(), profile,
                            added.getSupportedVersion())));
    }

    private void sendSnapshot(OperationBasedSyncUnit<?> unit, JoinStateProto state,
            Consumer<JoinResponseProto> responseSender) {
        try (SnapshotReader reader = access.read(unit, unit::openBaseSnapshot)) {
            boolean continued = state.hasPosition() && state.getSnapshot().equals(reader.id)
                    && access.read(unit, () -> reader.contains(state.getPosition()));
            responseSender.accept(JoinResponseProto.newBuilder().setStart(JoinStartProto.newBuilder()
                    .setSnapshot(reader.id).setContinued(continued).setDeviceName(device.name())
                    .setUnitVersion(reader.unitVersion).setStateFormat(unit.type.stateFormat)
                    .addAllClocks(AuthorClocksHelper.toProto(reader.clocks))).build());
            SnapshotPositionProto position = continued ? state.getPosition() : null;
            while (true) {
                SnapshotPositionProto start = position;
                List<SnapshotChunkProto> page = access.read(unit, () -> readPage(reader, start));
                if (page.isEmpty())
                    return;
                for (var chunk : page)
                    responseSender.accept(JoinResponseProto.newBuilder().setChunk(chunk).build());
                position = SnapshotReader.positionAfter(page.get(page.size() - 1));
            }
        }
    }

    /** Empty at the end of the snapshot. The caller holds the device lock. */
    private static List<SnapshotChunkProto> readPage(SnapshotReader reader, SnapshotPositionProto position) {
        var result = new ArrayList<SnapshotChunkProto>();
        int bytes = 0;
        while (result.size() < PAGE_SIZE && bytes < PartTransferHelper.READ_BYTES) {
            SnapshotChunkProto chunk = reader.next(position);
            if (chunk == null)
                break;
            result.add(chunk);
            bytes += chunk.getData().size();
            position = SnapshotReader.positionAfter(chunk);
        }
        return result;
    }
}
