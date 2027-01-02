package com.github.ruediste.p2psync.reception;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.reception.ReceptionOverview.AuthorReception;
import com.github.ruediste.p2psync.reception.ReceptionOverview.DeviceReception;
import com.github.ruediste.p2psync.reception.ReceptionOverview.UnitReception;
import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.sync.SyncUnitType;

/**
 * Combines the {@link ReceptionTables} of all units of a profile into one view per device, and
 * warns if a device has been missing the changes of another one for a long time.
 */
public final class ReceptionOverviewService {
    private final Device device;

    public ReceptionOverviewService(Device device) {
        this.device = device;
    }

    /** Empty if the profile is not available on this device yet. */
    public ReceptionOverview overview(ProfileId profile, long nowMillis) {
        return device.read(() -> {
            var unit = device.findProfileSyncUnit(profile);
            if (unit == null)
                return new ReceptionOverview(List.of(), List.of(), 0);
            var participants = unit.participants().stream().filter(other -> !other.removing())
                    .sorted(Comparator.comparing(other -> !other.local())).toList();
            var devices = participants.stream().map(other -> reception(unit, other, participants, nowMillis)).toList();
            int days = unit.settings.missingChangesWarningDays();
            return new ReceptionOverview(devices, warnings(devices, days, nowMillis), days);
        });
    }

    /**
     * When the devices of the user taking part in a unit were last updated. For a PROFILE unit,
     * all units of the profile are combined, like in the {@link #overview}.
     *
     * @return by the participant in the unit, empty if the time is not known. Does not contain
     *         the devices of others, as they do not tell it
     */
    public Map<ParticipantId, Optional<Instant>> lastUpdated(FullGuid unitId, long nowMillis) {
        return device.read(() -> {
            var result = new HashMap<ParticipantId, Optional<Instant>>();
            for (var unit : device.profileSyncUnits().filter(unit -> !unit.isJoining()).toList()) {
                if (unit.id.equals(unitId)) {
                    // those being removed are not part of the overview
                    unit.participants().forEach(other -> result.put(other.id(), Optional.empty()));
                    overview(unit.owner, nowMillis).devices()
                            .forEach(other -> result.put(other.id(), Optional.ofNullable(other.lastUpdated())));
                    return result;
                }
                var own = unit.devices.all().values().stream().map(units -> units.units().get(unitId))
                        .filter(Objects::nonNull).toList();
                for (var receiver : own) {
                    var until = own.stream().filter(author -> !author.equals(receiver))
                            .map(author -> unit.reception.receivedUntil(unitId, receiver, author))
                            .filter(Objects::nonNull).max(Comparator.naturalOrder())
                            .map(millis -> Instant.ofEpochMilli(Math.min(millis, nowMillis)));
                    // several profiles of this device can take part in a folder
                    result.merge(receiver, until, (a, b) -> a.isEmpty() || b.isPresent() && b.get().isAfter(a.get())
                            ? b : a);
                }
            }
            return result;
        });
    }

    /**
     * Changes after how long a warning is shown, on all devices of the profile.
     *
     * @param days 0 to never show one
     * @throws IllegalArgumentException if the value is not valid
     * @throws IllegalStateException    if the profile is not available on this device
     */
    public void setWarningDays(ProfileId profile, int days) {
        device.modify(() -> {
            var unit = device.findWritableProfileSyncUnit(profile);
            if (unit == null)
                throw new IllegalStateException("The profile is not available on this device");
            unit.settings.setMissingChangesWarningDays(days);
        });
    }

    private static DeviceReception reception(ProfileSyncUnit unit, Participant receiver, List<Participant> all,
            long nowMillis) {
        var authors = all.stream().filter(author -> author != receiver)
                .map(author -> reception(unit, receiver.id(), author, nowMillis)).toList();
        // the time at which the device was running is not used: it could have reached nobody
        var lastUpdated = authors.stream().map(AuthorReception::until).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(null);
        return new DeviceReception(receiver.id(), receiver.name(), receiver.local(), lastUpdated, authors);
    }

    private static AuthorReception reception(ProfileSyncUnit unit, ParticipantId receiver, Participant author,
            long nowMillis) {
        var receiverUnits = unit.devices.get(receiver);
        var authorUnits = unit.devices.get(author.id());
        var units = new ArrayList<UnitReception>();
        if (receiverUnits != null && authorUnits != null) {
            receiverUnits.units().forEach((id, participant) -> {
                var other = authorUnits.units().get(id);
                if (other == null)
                    return;
                Long until = unit.reception.receivedUntil(id, participant, other);
                units.add(describe(unit, id,
                        // the clock of the other device could be wrong
                        until == null ? null : Instant.ofEpochMilli(Math.min(until, nowMillis))));
            });
        }
        units.sort(Comparator.comparing(UnitReception::type));
        // the latest one would hide that some of the data is behind
        var until = units.stream().map(UnitReception::until).filter(Objects::nonNull).min(Comparator.naturalOrder())
                .orElse(null);
        return new AuthorReception(author.id(), author.name(), until, List.copyOf(units));
    }

    private static UnitReception describe(ProfileSyncUnit unit, FullGuid id, Instant until) {
        if (id.equals(unit.id))
            return new UnitReception(id, SyncUnitType.PROFILE, null, until);
        if (id.equals(PhotoSyncUnit.libraryId(unit.owner)))
            return new UnitReception(id, SyncUnitType.PHOTO_LIBRARY, null, until);
        var album = unit.albums.get(id);
        if (album != null)
            return new UnitReception(id, SyncUnitType.PHOTO_ALBUM, album.label(), until);
        var folder = unit.folders.get(id);
        return new UnitReception(id, SyncUnitType.SHARED_FOLDER, folder == null ? "" : folder.label(), until);
    }

    private static List<ReceptionWarning> warnings(List<DeviceReception> devices, int days, long nowMillis) {
        var result = new ArrayList<ReceptionWarning>();
        if (days == 0)
            return result;
        var limit = Instant.ofEpochMilli(nowMillis).minus(Duration.ofDays(days));
        // a device which is switched off causes a single warning, and not one at each device
        Set<ParticipantId> outdated = new HashSet<>();
        for (var receiver : devices) {
            if (!receiver.local() && receiver.lastUpdated() != null && receiver.lastUpdated().isBefore(limit)) {
                outdated.add(receiver.id());
                result.add(new ReceptionWarning.OutdatedDevice(receiver.name(), receiver.lastUpdated()));
            }
        }
        for (var receiver : devices) {
            for (var author : receiver.authors()) {
                if (!outdated.contains(receiver.id()) && !outdated.contains(author.id()) && author.until() != null
                        && author.until().isBefore(limit))
                    result.add(new ReceptionWarning.MissingChanges(receiver.name(), receiver.local(), author.name(),
                            author.until()));
            }
        }
        result.sort(Comparator.comparing(ReceptionWarning::since));
        return result;
    }
}
