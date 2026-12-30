package com.github.ruediste.p2psync.status;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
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

    /**
     * Whether the device has the data of the profile. Another one is already known
     * while it is downloading it, and could be lost before it has finished.
     */
    public static boolean hasData(Participant participant) {
        return participant.local() || participant.acknowledgedMillis() != 0;
    }

    /**
     * The most important hint, if there is something to know or to do.
     *
     * @param connected whether the device is connected to a network which can be used
     * @param permitted whether messages can arrive while the app is not open
     */
    public Optional<StatusHint> hint(ProfileId profile, boolean connected, boolean permitted, long nowMillis) {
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
