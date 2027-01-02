package com.github.ruediste.p2psync.reception;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.reception.DeviceUnitsStore.DeviceUnits;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;

/** Records which participant this device is in its units, see {@link DeviceUnitsStore}. */
public final class DeviceUnitsService {
    private final Device device;

    public DeviceUnitsService(Device device) {
        this.device = device;
    }

    /** Called whenever something has changed. */
    public void update() {
        if (device.haltedBy() != null || device.isClosed())
            return;
        if (device.read(() -> device.profileSyncUnits().anyMatch(this::isOutdated)))
            device.modify(this::record);
    }

    /** Like {@link #update()}, but has to be called within {@link Device#modify}. */
    public void record() {
        device.profileSyncUnits().filter(this::isOutdated).toList()
                .forEach(unit -> unit.devices.setLocal(localUnits(unit)));
    }

    private boolean isOutdated(ProfileSyncUnit unit) {
        return !unit.isExcluded() && unit.isActive(unit.participantId)
                && !localUnits(unit).equals(unit.devices.get(unit.participantId));
    }

    /**
     * The units this profile takes part in. Those of the other profiles of this device must
     * not be listed, as they can belong to somebody else.
     */
    private DeviceUnits localUnits(ProfileSyncUnit profileUnit) {
        var units = DeviceUnits.emptyUnits();
        FullGuid library = PhotoSyncUnit.libraryId(profileUnit.owner);
        device.units().filter(unit -> unit.id.equals(profileUnit.id) || unit.id.equals(library)
                || takesPart(unit, profileUnit)).filter(unit -> unit.isActive(unit.participantId))
                .forEach(unit -> units.put(unit.id, unit.participantId));
        return new DeviceUnits(device.deviceId(), units);
    }

    private static boolean takesPart(OperationBasedSyncUnit<?> unit, ProfileSyncUnit profileUnit) {
        return unit.participantProfiles(unit.participantId).contains(profileUnit.owner);
    }
}
