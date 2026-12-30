package com.github.ruediste.p2psync.sync;

import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Common.GuidProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;

/**
 * Decides whether the data of a sync unit can be sent to another device which
 * requested it, and accesses the unit while sending.
 */
final class UnitAccessService {
    private final Device device;

    UnitAccessService(Device device) {
        this.device = device;
    }

    /**
     * The unit requested by another device, or {@code null} after passing the reason
     * to {@code reject}.
     *
     * @param provenProfiles see {@link UnitTransferProtocol.Responder#respond}
     * @param profileRemoved called instead of {@code reject} if a profile of the other
     *                    device does not have access anymore
     */
    OperationBasedSyncUnit<?> requestedUnit(GuidProto id, Function<Set<ProfileId>, Set<ProfileId>> provenProfiles,
            Consumer<SyncRejectionProto> reject, Consumer<OperationBasedSyncUnit<?>> profileRemoved) {
        FullGuid unitId = FullGuid.fromProto(id);
        Set<ProfileId> profiles = device.read(() -> {
            var existing = device.findAnyUnit(unitId);
            return existing == null ? null : existing.accessProfiles();
        });
        if (profiles == null) {
            reject.accept(SyncRejectionProto.SYNC_NOT_HOSTED);
            return null;
        }
        // the unit contains private data
        if (provenProfiles.apply(profiles).isEmpty()) {
            OperationBasedSyncUnit<?> unit = device.read(() -> findUnit(unitId));
            Set<ProfileId> former = unit == null ? Set.of() : device.read(unit::formerProfiles);
            if (former.isEmpty() || provenProfiles.apply(former).isEmpty())
                reject.accept(SyncRejectionProto.SYNC_NOT_PROVEN);
            else
                profileRemoved.accept(unit);
            return null;
        }
        OperationBasedSyncUnit<?> unit = device.read(() -> findUnit(unitId));
        if (unit == null)
            reject.accept(SyncRejectionProto.SYNC_UNIT_UNAVAILABLE);
        return unit;
    }

    /**
     * Also returns a unit which this device has left, as another one has to receive
     * its last operations. A device which was removed or excluded must not supply
     * anything.
     */
    private OperationBasedSyncUnit<?> findUnit(FullGuid id) {
        var unit = device.findAnyUnit(id);
        return unit == null || unit.isJoining() || unit.isRemoved() || unit.isExcluded() ? null : unit;
    }

    /** Reads from a unit, unless it has been removed in the meantime. */
    <T> T read(OperationBasedSyncUnit<?> unit, Supplier<T> reader) {
        return device.read(() -> {
            checkAvailable(unit);
            return reader.get();
        });
    }

    /** See {@link #read}. */
    void modify(OperationBasedSyncUnit<?> unit, Runnable modification) {
        device.modify(() -> {
            checkAvailable(unit);
            modification.run();
        });
    }

    private void checkAvailable(OperationBasedSyncUnit<?> unit) {
        if (findUnit(unit.id) != unit)
            throw new IllegalStateException("The sync unit has been removed");
    }
}
