package com.github.ruediste.p2psync.photo;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.MissingPhotos.Reason;

/**
 * Determines the {@link MissingPhotos} of each device of a profile. Everything is derived from
 * the replicated state.
 */
public final class MissingPhotosService {
    private static final int STEP = 200;

    private final Device device;

    public MissingPhotosService(Device device) {
        this.device = device;
    }

    /** A unit, and the devices of the profile taking part in it. */
    private record Unit(PhotoSyncUnit unit, Map<ParticipantId, Member> members, PhotoHoldingStore.Overview holdings) {
    }

    /**
     * @param device     the participant in the PROFILE unit
     * @param keepsSince {@code null} if it does not keep all photos
     * @param asOf       {@code null} if nothing is known yet
     */
    private record Member(ParticipantId device, Long keepsSince, boolean noSpace, Long asOf) {
    }

    /** The result for a device. */
    private static final class Counts {
        int files;
        long bytes;
        int overdue;
        int unavailable;
        long since = Long.MAX_VALUE;
        boolean noSpace;
        int waiting;
        long waitingBytes;
        long asOf = Long.MAX_VALUE;
        boolean unknown;
        /** The full files which have been counted, as they can be in several units. */
        final Set<PhotoHash> counted = new HashSet<>();
    }

    /**
     * Examines all photos, so it takes a moment. The device can be used in the meantime.
     *
     * @return by the participant in the PROFILE unit, without devices whose units are not known
     */
    public Map<ParticipantId, MissingPhotos> missing(ProfileId profile, long nowMillis) {
        var units = device.read(() -> units(profile, nowMillis));
        for (var unit : units) {
            while (device.read(() -> unit.unit.holdings.readNext(unit.holdings))) {
                // the device can be used in between
            }
        }
        int days = device.read(() -> {
            var unit = device.findProfileSyncUnit(profile);
            return unit == null ? 0 : unit.settings.missingChangesWarningDays();
        });
        long limit = days == 0 ? Long.MIN_VALUE : nowMillis - Duration.ofDays(days).toMillis();
        var result = new LinkedHashMap<ParticipantId, Counts>();
        for (var unit : units) {
            for (var member : unit.members.values()) {
                var counts = result.computeIfAbsent(member.device, key -> new Counts());
                counts.noSpace |= member.noSpace;
                counts.unknown |= member.asOf == null;
                counts.asOf = Math.min(counts.asOf, member.asOf == null ? 0 : member.asOf);
            }
            for (boolean bin : List.of(false, true))
                count(unit, units, bin, limit, nowMillis, result);
        }
        var missing = new LinkedHashMap<ParticipantId, MissingPhotos>();
        result.forEach((id, counts) -> missing.put(id, new MissingPhotos(counts.files, counts.bytes, counts.overdue,
                counts.files == 0 ? null : Instant.ofEpochMilli(counts.since),
                counts.files == 0 ? null
                        : counts.noSpace ? Reason.NO_SPACE
                                : counts.unavailable == counts.files ? Reason.NOT_AVAILABLE : Reason.NOT_TRANSFERRED,
                counts.waiting, counts.waitingBytes, counts.unknown ? null : Instant.ofEpochMilli(counts.asOf))));
        return missing;
    }

    private List<Unit> units(ProfileId profile, long nowMillis) {
        var profileUnit = device.findProfileSyncUnit(profile);
        if (profileUnit == null)
            return List.of();
        var devices = profileUnit.devices.all();
        var result = new ArrayList<Unit>();
        for (var unit : device.allPhotoUnits().toList()) {
            boolean own = unit.isLibrary() ? unit.id.equals(PhotoSyncUnit.libraryId(profile))
                    : unit.isParticipating(profile);
            if (!own || !unit.canRecord())
                continue;
            var members = new HashMap<ParticipantId, Member>();
            devices.forEach((id, units) -> {
                var participant = units.units().get(unit.id);
                if (participant == null || !unit.isActive(participant))
                    return;
                var recorded = unit.holdings.device(participant);
                boolean keepsAll = unit.holdings.keep(participant) == PhotoKeep.ALL;
                Long asOf = participant.equals(unit.participantId) ? Long.valueOf(nowMillis)
                        : profileUnit.reception.receivedUntil(unit.id, unit.participantId, participant);
                members.put(participant, new Member(id, keepsAll ? recorded.getKeepsSince() : null,
                        unit.holdings.hasNoSpace(participant), asOf == null ? null : Math.min(asOf, nowMillis)));
            });
            result.add(new Unit(unit, members, new PhotoHoldingStore.Overview()));
        }
        return result;
    }

    private void count(Unit unit, List<Unit> units, boolean bin, long limit, long nowMillis,
            Map<ParticipantId, Counts> result) {
        PhotoStore.Position position = null;
        do {
            var after = position;
            var photos = unit.unit.photos;
            var step = device.read(() -> bin ? photos.bin(after, STEP) : photos.timeline(after, STEP));
            var entries = device.read(() -> step.stream().map(item -> photos.entry(item.original()))
                    .filter(Objects::nonNull).toList());
            for (var entry : entries) {
                var hash = PhotoHash.fromProto(entry.getPhoto().getFullHash());
                long size = entry.getPhoto().getFullSize();
                var holders = unit.holdings.holders(hash);
                var keepers = unit.holdings.keepers(hash);
                unit.members.forEach((participant, member) -> {
                    var counts = result.get(member.device);
                    if (holders.contains(participant)) {
                        if (!keepers.contains(participant) && counts.counted.add(hash)) {
                            counts.waiting++;
                            counts.waitingBytes += size;
                        }
                        return;
                    }
                    // the same file can be stored for the library or another album
                    if (member.keepsSince == null || isStored(units, hash, member.device) || !counts.counted.add(hash))
                        return;
                    long since = Math.min(nowMillis, Math.max(entry.getAddedAt(), member.keepsSince));
                    counts.files++;
                    counts.bytes += size;
                    counts.since = Math.min(counts.since, since);
                    if (since < limit)
                        counts.overdue++;
                    if (units.stream().allMatch(other -> other.holdings.holders(hash).isEmpty()))
                        counts.unavailable++;
                });
            }
            position = step.size() < STEP ? null : step.get(step.size() - 1);
        } while (position != null);
    }

    private static boolean isStored(List<Unit> units, PhotoHash hash, ParticipantId device) {
        return units.stream().anyMatch(unit -> unit.holdings.holders(hash).stream().map(unit.members::get)
                .anyMatch(member -> member != null && member.device.equals(device)));
    }
}
