package com.github.ruediste.p2psync.sync;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.github.ruediste.p2psync.identity.AuthorId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.PartTransferHelper;
import com.github.ruediste.p2psync.proto.Join.JoinRequestProto;
import com.github.ruediste.p2psync.proto.Join.JoinResponseProto;
import com.github.ruediste.p2psync.proto.Join.JoinStartProto;
import com.github.ruediste.p2psync.proto.Join.JoinStateProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotChunkProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotPositionProto;
import com.github.ruediste.p2psync.proto.Sync.SyncEndProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Unit.NodeAddOperationProto;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * Adds other nodes to a sync unit and supplies them with a snapshot, see
 * {@code doc/core-concepts.md}. Called by the {@link JoinProtocol}. The
 * counterpart is the {@link JoinService} of the other node.
 *
 * <p>
 * The node lock is only held to read a limited amount of data. It must not be
 * held when calling this service.
 */
public final class JoinResponseService {
    /** The number of chunks read at once while holding the node lock. */
    private static final int PAGE_SIZE = 200;

    private final Node node;
    private final UnitAccessService access;

    public JoinResponseService(Node node) {
        this.node = node;
        access = new UnitAccessService(node);
    }

    /**
     * Answers a request. For the parameters see
     * {@link UnitTransferProtocol.Responder#respond}.
     */
    void respond(JoinRequestProto request, Predicate<UserId> provesUser, Consumer<JoinResponseProto> responseSender) {
        UserSyncUnit unit = access.requestedUnit(request.getUnitId(), provesUser, reason -> responseSender
                .accept(JoinResponseProto.newBuilder().setRejected(reason).build()));
        if (unit == null)
            return;
        if (access.read(unit, unit::hasLeft)) {
            responseSender.accept(
                    JoinResponseProto.newBuilder().setRejected(SyncRejectionProto.SYNC_UNIT_UNAVAILABLE).build());
            return;
        }
        // has to be done before sending anything else
        addNode(unit, request.getNode());
        // removed while joining
        if (!access.read(unit, () -> unit.activeNodes
                .isActive(AuthorId.fromBytes(request.getNode().getAuthorId().toByteArray())))) {
            responseSender.accept(
                    JoinResponseProto.newBuilder().setRejected(SyncRejectionProto.SYNC_NODE_REMOVED).build());
            return;
        }
        if (request.getState().getSnapshotReceived())
            responseSender.accept(
                    JoinResponseProto.newBuilder().setStart(JoinStartProto.getDefaultInstance()).build());
        else
            sendSnapshot(unit, request.getState(), responseSender);
        responseSender.accept(JoinResponseProto.newBuilder().setEnd(SyncEndProto.getDefaultInstance()).build());
    }

    private void addNode(UserSyncUnit unit, NodeAddOperationProto added) {
        var author = AuthorId.fromBytes(added.getAuthorId().toByteArray());
        if (!access.read(unit, () -> unit.activeNodes.contains(author)))
            access.modify(unit, () -> unit.addNode(author, added.getNodeName()));
    }

    private void sendSnapshot(UserSyncUnit unit, JoinStateProto state, Consumer<JoinResponseProto> responseSender) {
        // the method is only accessible in the base class
        OperationBasedSyncUnit<?> base = unit;
        try (SnapshotReader reader = access.read(unit, base::openBaseSnapshot)) {
            boolean continued = state.hasPosition() && state.getSnapshot().equals(reader.id)
                    && access.read(unit, () -> reader.contains(state.getPosition()));
            responseSender.accept(JoinResponseProto.newBuilder().setStart(JoinStartProto.newBuilder()
                    .setSnapshot(reader.id).setContinued(continued).setNodeName(node.name())
                    .addAllClocks(AuthorClocksHelper.toProto(reader.clocks))).build());
            SnapshotPositionProto position = continued ? state.getPosition() : null;
            while (true) {
                SnapshotPositionProto start = position;
                List<SnapshotChunkProto> page = access.read(unit, () -> readPage(reader, start));
                if (page.isEmpty())
                    return;
                for (var chunk : page)
                    responseSender.accept(JoinResponseProto.newBuilder().setChunk(chunk).build());
                position = SnapshotReader.positionAfter(page.getLast());
            }
        }
    }

    /** Empty at the end of the snapshot. The caller holds the node lock. */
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
