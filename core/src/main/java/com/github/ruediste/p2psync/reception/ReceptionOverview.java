package com.github.ruediste.p2psync.reception;

import java.time.Instant;
import java.util.List;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.sync.SyncUnitType;

/**
 * How current the devices of a profile are, combined over all units. Shown to the user.
 *
 * @param devices     this one first
 * @param warnings    the earliest one first
 * @param warningDays after how many days a warning is shown, 0 for never
 */
public record ReceptionOverview(List<DeviceReception> devices, List<ReceptionWarning> warnings, int warningDays) {
    /**
     * What a device has received from the others.
     *
     * @param id          in the PROFILE unit
     * @param lastUpdated when the device last had all changes of any other one, {@code null} if
     *                    it is not known
     */
    public record DeviceReception(ParticipantId id, String name, boolean local, Instant lastUpdated,
            List<AuthorReception> authors) {
    }

    /**
     * What a device has received from another one.
     *
     * @param until up to when it has the changes in all units with a time. {@code null} if there
     *              are none
     * @param units those both devices take part in
     */
    public record AuthorReception(ParticipantId id, String name, Instant until, List<UnitReception> units) {
        /** The units of which nothing has been received yet. */
        public List<UnitReception> notReceived() {
            return units.stream().filter(unit -> unit.until == null).toList();
        }
    }

    /**
     * @param label of a folder or an album, {@code null} for others
     * @param until {@code null} if nothing has been received yet
     */
    public record UnitReception(FullGuid id, SyncUnitType type, String label, Instant until) {
    }

    /** {@code null} if it is not known. */
    public DeviceReception device(ParticipantId id) {
        return devices.stream().filter(device -> device.id.equals(id)).findFirst().orElse(null);
    }
}
