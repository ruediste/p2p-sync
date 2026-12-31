package com.github.ruediste.p2psync.photo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Remaining;

/**
 * Tells the user which photos are backed up, what the backup waits for, and what
 * happens when changing the devices. Everything is derived from the state, so it also
 * works without connection.
 */
public final class PhotoOverviewService {
    private static final int STEP = 200;
    private static final long NOT_REACHED_MILLIS = Duration.ofDays(7).toMillis();

    /**
     * Another device of the user.
     *
     * @param lastSeen in milliseconds since 1970-01-01, 0 if it has never confirmed anything
     * @param behind   whether it has not received all changes yet
     */
    public record OtherDevice(String name, PhotoKeep keep, boolean noSpace, long lastSeen, boolean behind) {
    }

    /**
     * The state of the library.
     *
     * @param count          the number of photos which are not deleted
     * @param bytes          the size of all full files
     * @param missingBytes   of the full files this device does not store
     * @param notBackedUp    the photos which are not stored by two devices, except for
     *                       {@code onlyOther}
     * @param onlyOther      the photos which have been passed on to a single device, as the
     *                       user has chosen that this is enough
     * @param onlyOtherNames the names of the devices storing these
     * @param failures       the number of files of the gallery which cannot be backed up
     */
    public record Overview(PhotoKeep keep, PhotoSettings settings, List<OtherDevice> others, int count, long bytes,
            long missingBytes, Set<PhotoHash> notBackedUp, Set<PhotoHash> onlyOther, Set<String> onlyOtherNames,
            int failures) {
        /** The devices photos can be passed on to. */
        public List<OtherDevice> destinations() {
            return others.stream().filter(device -> device.keep == PhotoKeep.ALL).toList();
        }

        /** How many of them have to store a photo until this device removes it. */
        public int requiredDestinations() {
            return settings.oneOtherDevice() ? 1 : PhotoHoldingStore.REQUIRED_COPIES;
        }

        /** Why photos remain on this device although it passes them on. */
        public boolean lacksDestinations() {
            return keep == PhotoKeep.NONE && destinations().size() < requiredDestinations();
        }
    }

    private final Device device;

    public PhotoOverviewService(Device device) {
        this.device = device;
    }

    /**
     * Examines all photos, so it takes a moment.
     *
     * @return {@code null} if the library is not available
     */
    public Overview overview(ProfileId profile) {
        var unit = device.read(() -> device.findLibrary(profile));
        if (unit == null || device.read(() -> !unit.canRecord()))
            return null;
        var settings = device.read(() -> device.photoSources().settings(unit.id));
        var keep = device.read(unit::keep);
        boolean oneOther = settings.oneOtherDevice() && keep == PhotoKeep.NONE;
        int count = 0;
        long bytes = 0;
        long missingBytes = 0;
        var notBackedUp = new HashSet<PhotoHash>();
        var onlyOther = new HashSet<PhotoHash>();
        var storing = new HashSet<ParticipantId>();
        PhotoStore.Position position = null;
        do {
            var after = position;
            var step = device.read(() -> unit.photos.timeline(after, STEP));
            count += step.size();
            for (var photo : device.read(() -> step.stream().map(item -> photo(unit, item.original()))
                    .filter(Objects::nonNull).toList())) {
                bytes += photo.size;
                if (!photo.stored)
                    missingBytes += photo.size;
                if (photo.holders.size() >= PhotoHoldingStore.REQUIRED_COPIES)
                    continue;
                if (oneOther && photo.keepers.size() == 1 && !photo.keepers.contains(unit.participantId)) {
                    onlyOther.add(photo.original);
                    storing.addAll(photo.keepers);
                } else
                    notBackedUp.add(photo.original);
            }
            position = step.size() < STEP ? null : step.get(step.size() - 1);
        } while (position != null);
        var names = new HashSet<String>();
        var others = new ArrayList<OtherDevice>();
        int failures = device.read(() -> {
            for (var participant : unit.participants()) {
                if (storing.contains(participant.id()))
                    names.add(participant.name());
                if (!participant.local() && !participant.removing())
                    others.add(new OtherDevice(participant.name(), unit.holdings.keep(participant.id()),
                            unit.holdings.hasNoSpace(participant.id()), participant.acknowledgedMillis(),
                            participant.behind()));
            }
            return settings.backup() ? device.photoSources().failures(unit.id).size() : 0;
        });
        return new Overview(keep, settings, List.copyOf(others), count, bytes, missingBytes, notBackedUp, onlyOther,
                names, failures);
    }

    private record Photo(PhotoHash original, long size, boolean stored, Set<ParticipantId> holders,
            Set<ParticipantId> keepers) {
    }

    private Photo photo(PhotoSyncUnit unit, PhotoHash original) {
        var entry = unit.photos.get(original);
        if (entry == null)
            return null;
        var holders = unit.holdings.holders(entry.fullHash(), false);
        return new Photo(original, entry.fullSize(),
                device.photoContentStore().isHeld(unit.id, entry.fullHash(), Kind.FULL), holders,
                holders.size() >= PhotoHoldingStore.REQUIRED_COPIES ? Set.of()
                        : unit.holdings.holders(entry.fullHash(), true));
    }

    /** The devices the backup waits for, but which have not been reached for a week. */
    public List<OtherDevice> notReached(Overview overview) {
        long limit = device.photoContents.now() - NOT_REACHED_MILLIS;
        return overview.destinations().stream().filter(other -> other.behind && other.lastSeen < limit).toList();
    }

    /**
     * A file of the gallery which could not be backed up.
     *
     * @param damaged otherwise, the format is not supported
     */
    public record Failure(String name, boolean damaged) {
    }

    public List<Failure> failures(ProfileId profile) {
        return device.read(() -> device.photoSources().failures(PhotoSyncUnit.libraryId(profile)).stream()
                .map(failure -> new Failure(failure.getName(), failure.getDamaged()))
                .sorted(java.util.Comparator.comparing(Failure::name)).toList());
    }

    // ------------------------------------------------------------------
    // Consequences
    // ------------------------------------------------------------------

    private static final Remaining NOTHING = new Remaining(0, 0);

    /** What happens to the photos if a profile is removed from this device. */
    public Remaining withoutThisDevice(ProfileId profile) {
        return device.read(() -> {
            var unit = device.findLibrary(profile);
            return unit == null || unit.isJoining() ? NOTHING : unit.remainingWithout(unit.participantId);
        });
    }

    /**
     * What happens to the photos if another device is removed.
     *
     * @param unitId      the PROFILE unit
     * @param participant the device in this unit
     */
    public Remaining withoutDevice(FullGuid unitId, ParticipantId participant) {
        return device.read(() -> {
            for (var local : device.localProfiles()) {
                var profileUnit = device.findProfileSyncUnit(local.id());
                var unit = device.findLibrary(local.id());
                if (profileUnit == null || unit == null || !profileUnit.id.equals(unitId))
                    continue;
                for (var other : unit.participants()) {
                    if (participant.equals(unit.holdings.profileParticipant(other.id())))
                        return unit.remainingWithout(other.id());
                }
            }
            return NOTHING;
        });
    }

    /**
     * How many photos would have less than two copies which are kept, if this device does
     * not keep them anymore. {@code null} if another device keeps all photos.
     */
    public Integer withoutKeeping(ProfileId profile) {
        var unit = device.read(() -> device.findLibrary(profile));
        if (unit == null || device.read(() -> unit.participants().stream().anyMatch(other -> !other.local()
                && !other.removing() && unit.holdings.keep(other.id()) == PhotoKeep.ALL)))
            return null;
        int result = 0;
        PhotoStore.Position position = null;
        do {
            var after = position;
            var step = device.read(() -> unit.photos.timeline(after, STEP));
            result += device.read(() -> (int) step.stream().map(item -> unit.photos.get(item.original()))
                    .filter(Objects::nonNull)
                    .filter(entry -> unit.holdings.holders(entry.fullHash(), true).stream()
                            .filter(holder -> !holder.equals(unit.participantId))
                            .count() < PhotoHoldingStore.REQUIRED_COPIES)
                    .count());
            position = step.size() < STEP ? null : step.get(step.size() - 1);
        } while (position != null);
        return result;
    }
}
