package com.github.ruediste.p2psync.status;

import java.time.Duration;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.sync.Participant;

/** Tells whether the data of a profile is safe and up to date on the devices of the user. */
public final class StatusService {
    static final Duration OUTDATED_AFTER = Duration.ofDays(7);

    private final Device device;

    public StatusService(Device device) {
        this.device = device;
    }

    /**
     * The devices using the profile, this one first. The others might not have the data
     * yet, see {@link #hasData}. Empty if it is not available on this device yet.
     */
    public List<Participant> devices(ProfileId profile) {
        return device.read(() -> !device.hasProfileSyncUnit(profile) ? List.of()
                : device.profileSyncUnit(profile).participants().stream()
                        .filter(participant -> !participant.removing())
                        .sorted(Comparator.comparing(participant -> !participant.local())).toList());
    }

    /** Whether the application has to be updated to use the data of a profile, or to receive changes. */
    public RequiredUpdate requiredUpdate(ProfileId profile) {
        return requiredUpdate(ProfileSyncUnit.syncUnitId(profile));
    }

    /** Like {@link #requiredUpdate(ProfileId)}, for a folder, an album or the photos. */
    public RequiredUpdate requiredUpdate(FullGuid unitId) {
        var network = device.network();
        // the device lock must not be requested while holding another one
        boolean joinOutdated = network != null && network.syncCtrl != null
                && network.syncCtrl.status(unitId).joinOutdated();
        return device.read(() -> {
            var unit = device.findAnyUnit(unitId);
            if (unit == null || unit.hasLeft())
                return RequiredUpdate.NONE;
            if (unit.isJoining())
                return joinOutdated ? RequiredUpdate.TO_JOIN : RequiredUpdate.NONE;
            if (!unit.isUpdateRequired())
                return RequiredUpdate.NONE;
            return unit.isExcluded() ? RequiredUpdate.TO_JOIN : RequiredUpdate.TO_RECEIVE;
        });
    }

    /**
     * Whether a profile can use a function which requires the given unit version. Nothing is
     * known while the unit is not available on this device, or paused.
     */
    public VersionAvailability versionAvailability(FullGuid unitId, int version, ProfileId profile) {
        return device.read(() -> {
            var unit = device.findAnyUnit(unitId);
            if (unit == null || unit.isJoining() || unit.hasLeft() || unit.isUpdateRequired())
                return VersionAvailability.UNKNOWN;
            if (unit.unitVersion() >= version)
                return new VersionAvailability(true, List.of(), false);
            return new VersionAvailability(false,
                    unit.devicesNotSupporting(version).stream().map(Participant::name).sorted().toList(),
                    unit.canActivateVersion(version, profile));
        });
    }

    /**
     * Whether the device has the data of the profile. Another one is already known
     * while it is downloading it, and could be lost before it has finished.
     */
    public static boolean hasData(Participant participant) {
        return participant.local() || participant.acknowledgedMillis() != 0;
    }

    /**
     * The devices of the user this one is connected to, and the other people whose devices
     * it is connected to. Those which are not known are omitted, such as the devices of
     * strangers in the same network. The network does not have to be running.
     */
    public List<String> connected() {
        var network = device.network();
        if (network == null || network.syncCtrl == null)
            return List.of();
        var result = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (Connection connection : network.connections()) {
            var participants = network.syncCtrl.participants(connection.secureSession().getRemoteId());
            // the device lock must not be requested while holding another one
            Set<String> names = device.read(() -> names(connection, participants));
            result.addAll(names);
        }
        return List.copyOf(result);
    }

    private Set<String> names(Connection connection, Map<FullGuid, ParticipantId> participants) {
        var units = device.profileSyncUnits().filter(unit -> !unit.isJoining()).toList();
        for (var unit : units) {
            var own = unit.participants().stream().filter(other -> other.id().equals(participants.get(unit.id)))
                    .findFirst();
            if (own.isPresent())
                return Set.of(own.get().name());
        }
        var proofs = device.network() == null ? null : device.network().profileProofs;
        var names = new HashSet<String>();
        for (var unit : units) {
            for (var contact : unit.contacts.list()) {
                if (proofs != null && contact.profileId() != null && proofs.isProven(connection, contact.profileId()))
                    names.add(contact.displayName());
            }
        }
        return names;
    }

    /**
     * The most important hint, if there is something to know or to do.
     *
     * @param connected whether the device is connected to a network which can be used
     * @param permitted whether messages can arrive while the app is not open
     */
    public Optional<StatusHint> hint(ProfileId profile, boolean connected, boolean permitted, long nowMillis) {
        var update = requiredUpdate(profile);
        if (update != RequiredUpdate.NONE)
            return Optional.of(new StatusHint.UpdateRequired(update));
        if (!connected)
            return Optional.of(new StatusHint.NoNetwork());
        if (!permitted)
            return Optional.of(new StatusHint.MissingPermission());
        var devices = devices(profile);
        if (!devices.isEmpty() && devices.stream().filter(StatusService::hasData).count() == 1)
            return Optional.of(new StatusHint.SingleDevice());
        // without changes, a device does not acknowledge anything, but is still up to date
        return devices.stream()
                .filter(other -> !other.local() && hasData(other) && other.behind()
                        && nowMillis - other.acknowledgedMillis() > OUTDATED_AFTER.toMillis())
                .min(Comparator.comparing(Participant::acknowledgedMillis))
                .map(other -> new StatusHint.OutdatedDevice(other.name(), other.acknowledgedMillis()));
    }
}
