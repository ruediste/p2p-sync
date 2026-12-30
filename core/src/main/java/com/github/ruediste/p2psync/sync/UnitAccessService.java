package com.github.ruediste.p2psync.sync;

import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.proto.Common.GuidProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;

/**
 * Decides whether the data of a sync unit can be sent to another node which
 * requested it, and accesses the unit while sending.
 */
final class UnitAccessService {
    private final Node node;

    UnitAccessService(Node node) {
        this.node = node;
    }

    /**
     * The unit requested by another node, or {@code null} after passing the reason
     * to {@code reject}.
     *
     * @param provenUsers see {@link UnitTransferProtocol.Responder#respond}
     * @param userRemoved called instead of {@code reject} if a user of the other
     *                    node does not have access anymore
     */
    OperationBasedSyncUnit<?> requestedUnit(GuidProto id, Function<Set<UserId>, Set<UserId>> provenUsers,
            Consumer<SyncRejectionProto> reject, Consumer<OperationBasedSyncUnit<?>> userRemoved) {
        FullGuid unitId = FullGuid.fromProto(id);
        Set<UserId> users = node.read(() -> {
            var existing = node.findAnyUnit(unitId);
            return existing == null ? null : existing.accessUsers();
        });
        if (users == null) {
            reject.accept(SyncRejectionProto.SYNC_NOT_HOSTED);
            return null;
        }
        // the unit contains private data
        if (provenUsers.apply(users).isEmpty()) {
            OperationBasedSyncUnit<?> unit = node.read(() -> findUnit(unitId));
            Set<UserId> former = unit == null ? Set.of() : node.read(unit::formerUsers);
            if (former.isEmpty() || provenUsers.apply(former).isEmpty())
                reject.accept(SyncRejectionProto.SYNC_NOT_PROVEN);
            else
                userRemoved.accept(unit);
            return null;
        }
        OperationBasedSyncUnit<?> unit = node.read(() -> findUnit(unitId));
        if (unit == null)
            reject.accept(SyncRejectionProto.SYNC_UNIT_UNAVAILABLE);
        return unit;
    }

    /**
     * Also returns a unit which this node has left, as another one has to receive
     * its last operations. A node which was removed or excluded must not supply
     * anything.
     */
    private OperationBasedSyncUnit<?> findUnit(FullGuid id) {
        var unit = node.findAnyUnit(id);
        return unit == null || unit.isJoining() || unit.isRemoved() || unit.isExcluded() ? null : unit;
    }

    /** Reads from a unit, unless it has been removed in the meantime. */
    <T> T read(OperationBasedSyncUnit<?> unit, Supplier<T> reader) {
        return node.read(() -> {
            checkAvailable(unit);
            return reader.get();
        });
    }

    /** See {@link #read}. */
    void modify(OperationBasedSyncUnit<?> unit, Runnable modification) {
        node.modify(() -> {
            checkAvailable(unit);
            modification.run();
        });
    }

    private void checkAvailable(OperationBasedSyncUnit<?> unit) {
        if (findUnit(unit.id) != unit)
            throw new IllegalStateException("The sync unit has been removed");
    }
}
