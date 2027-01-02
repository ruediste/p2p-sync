package com.github.ruediste.p2psync.reception;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.proto.Reception.DeviceUnitProto;
import com.github.ruediste.p2psync.proto.Reception.DeviceUnitsOperationProto;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.storage.TypedBlobPartMap;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.google.protobuf.ByteString;

/**
 * Which participant each device of a profile is in its units, in the current state of the
 * {@link ProfileSyncUnit}. A device is a different participant in each unit, so this is the
 * only relation between them. Each device records its own entry, see
 * {@link DeviceUnitsService}, which is removed once it does not take part in the
 * {@link ProfileSyncUnit} anymore.
 */
public final class DeviceUnitsStore {
    private static final BlobPartMap.Config<ParticipantId> CONFIG = new BlobPartMap.Config<>(Area.META,
            ParticipantId.KEY_TYPE);

    /** The slots of a block referencing the entries. */
    public static final class Slots {
        private final RefSlot devices;

        public Slots(SlotBlock<?> block) {
            devices = block.refSlot(CONFIG);
        }
    }

    /**
     * The units of a device.
     *
     * @param units the participant id of the device in each unit, including the PROFILE unit.
     *              Only those this profile takes part in
     */
    public record DeviceUnits(DeviceId deviceId, SortedMap<FullGuid, ParticipantId> units) {
        private static DeviceUnits of(DeviceUnitsOperationProto entry) {
            var units = emptyUnits();
            for (var unit : entry.getUnitsList()) {
                if (units.put(FullGuid.fromProto(unit.getUnitId()),
                        ParticipantId.fromBytes(unit.getParticipantId().toByteArray())) != null)
                    throw new IllegalArgumentException("Duplicate unit");
            }
            return new DeviceUnits(DeviceId.fromBytes(entry.getDeviceId().toByteArray()), units);
        }

        static SortedMap<FullGuid, ParticipantId> emptyUnits() {
            return new TreeMap<>((a, b) -> Arrays.compareUnsigned(a.bytes(), b.bytes()));
        }

        private DeviceUnitsOperationProto toProto() {
            var result = DeviceUnitsOperationProto.newBuilder().setDeviceId(ByteString.copyFrom(deviceId.bytes()));
            units.forEach((unit, participant) -> result.addUnits(DeviceUnitProto.newBuilder()
                    .setUnitId(unit.toProto()).setParticipantId(ByteString.copyFrom(participant.bytes()))));
            return result.build();
        }
    }

    private final ProfileSyncUnit unit;
    private final TypedBlobPartMap<ParticipantId, DeviceUnitsOperationProto> devices;

    public DeviceUnitsStore(DataStorage storage, ProfileSyncUnit unit) {
        this.unit = unit;
        devices = new TypedBlobPartMap<>(storage, CONFIG, DeviceUnitsOperationProto.parser());
    }

    public void load(Slots slots) {
        devices.setRootOffset(slots.devices.blockOffset);
    }

    public void save(Slots slots) {
        slots.devices.blockOffset = devices.rootOffset();
    }

    /** See {@link ProfileSyncUnit#addChecks}. */
    public void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(devices, participant -> unit.isActive(participant) && get(participant) != null));
    }

    /** {@code null} if the device has not recorded its units yet, or does not take part anymore. */
    public DeviceUnits get(ParticipantId participant) {
        var entry = devices.readObject(participant);
        return entry == null ? null : DeviceUnits.of(entry);
    }

    /** All entries, by the participant id in the {@link ProfileSyncUnit}. */
    public Map<ParticipantId, DeviceUnits> all() {
        var result = new LinkedHashMap<ParticipantId, DeviceUnits>();
        for (var key = devices.higherKey(null); key != null; key = devices.higherKey(key))
            result.put(key, get(key));
        return result;
    }

    /** Records the units of the local device. Does nothing if they have been recorded already. */
    void setLocal(DeviceUnits units) {
        if (!units.equals(get(unit.participantId)))
            unit.record(ProfileSyncUnitOperationProto.newBuilder().setDeviceUnits(units.toProto()).build());
    }

    /**
     * See {@link ProfileSyncUnit#apply}.
     *
     * @return false if it is another operation
     * @throws IllegalArgumentException if the operation is malformed
     */
    public boolean apply(ParticipantId author, ProfileSyncUnitOperationProto operation) {
        if (!operation.hasDeviceUnits())
            return false;
        var units = DeviceUnits.of(operation.getDeviceUnits());
        // could be authored while the device was being removed
        if (unit.isActive(author))
            devices.writeObject(author, units.toProto());
        return true;
    }

    /** See {@link ProfileSyncUnit#participantsChanged}. */
    public void participantsChanged() {
        var removed = new ArrayList<ParticipantId>();
        for (var key = devices.higherKey(null); key != null; key = devices.higherKey(key)) {
            if (!unit.isActive(key))
                removed.add(key);
        }
        removed.forEach(devices::remove);
    }
}
