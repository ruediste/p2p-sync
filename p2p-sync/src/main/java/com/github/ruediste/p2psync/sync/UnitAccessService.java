package com.github.ruediste.p2psync.sync;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.proto.Common.GuidProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.user.UserSyncUnit;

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
     * @param provesUser challenges the requesting node to prove that it hosts a
     *                   user
     */
    UserSyncUnit requestedUnit(GuidProto id, Predicate<UserId> provesUser, Consumer<SyncRejectionProto> reject) {
        FullGuid unitId = FullGuid.fromProto(id);
        UserId owner = UserSyncUnit.owner(unitId);
        if (!unitId.equals(UserSyncUnit.syncUnitId(owner)) || node.hostedUserKeys(List.of(owner)).isEmpty()) {
            reject.accept(SyncRejectionProto.SYNC_NOT_HOSTED);
            return null;
        }
        // the unit contains private data
        if (!provesUser.test(owner)) {
            reject.accept(SyncRejectionProto.SYNC_NOT_PROVEN);
            return null;
        }
        UserSyncUnit unit = node.read(() -> findUnit(owner));
        if (unit == null)
            reject.accept(SyncRejectionProto.SYNC_UNIT_UNAVAILABLE);
        return unit;
    }

    /**
     * Also returns a unit which this node has left, as another one has to receive
     * its last operations. A node which was removed must not supply anything.
     */
    private UserSyncUnit findUnit(UserId owner) {
        UserSyncUnit unit = node.findAnyUserSyncUnit(owner);
        // the method is only accessible in the base class
        OperationBasedSyncUnit<?> base = unit;
        return unit == null || unit.isJoining() || base.isRemoved() ? null : unit;
    }

    /** Reads from a unit, unless the user has been removed in the meantime. */
    <T> T read(UserSyncUnit unit, Supplier<T> reader) {
        return node.read(() -> {
            checkAvailable(unit);
            return reader.get();
        });
    }

    /** See {@link #read}. */
    void modify(UserSyncUnit unit, Runnable modification) {
        node.modify(() -> {
            checkAvailable(unit);
            modification.run();
        });
    }

    private void checkAvailable(UserSyncUnit unit) {
        if (findUnit(unit.owner) != unit)
            throw new IllegalStateException("The user has been removed");
    }
}
