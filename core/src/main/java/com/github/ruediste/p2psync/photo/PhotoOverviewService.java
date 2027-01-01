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
     * @param quality        whether photos are reduced when adding them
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
    public record Overview(PhotoKeep keep, PhotoQuality quality, PhotoSettings settings, List<OtherDevice> others, int count, long bytes,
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
        var holdings = new PhotoHoldingStore.Overview();
        while (device.read(() -> unit.holdings.readNext(holdings))) {
            // the device can be used in between
        }
        PhotoStore.Position position = null;
        do {
            var after = position;
            var step = device.read(() -> unit.photos.timeline(after, STEP));
            count += step.size();
            for (var photo : device.read(() -> step.stream().map(item -> unit.photos.get(item.original()))
                    .filter(Objects::nonNull).toList())) {
                var holders = holdings.holders(photo.fullHash());
                var keepers = holdings.keepers(photo.fullHash());
                bytes += photo.fullSize();
                if (!holders.contains(unit.participantId))
                    missingBytes += photo.fullSize();
                if (holders.size() >= PhotoHoldingStore.REQUIRED_COPIES)
                    continue;
                if (oneOther && keepers.size() == 1 && !keepers.contains(unit.participantId)) {
                    onlyOther.add(photo.id());
                    storing.addAll(keepers);
                } else
                    notBackedUp.add(photo.id());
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
        return new Overview(keep, device.read(unit.photos::quality), settings, List.copyOf(others), count, bytes, missingBytes, notBackedUp, onlyOther,
                names, failures);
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

    private static Remaining plus(Remaining first, Remaining second) {
        return new Remaining(first.lost() + second.lost(), first.single() + second.single());
    }

    /**
     * What happens to the photos in the library and the albums if a profile is removed from
     * this device.
     */
    public Remaining withoutThisDevice(ProfileId profile) {
        return device.read(() -> {
            var library = device.findLibrary(profile);
            var result = library == null || library.isJoining() ? NOTHING
                    : library.remainingWithout(library.participantId);
            for (var unit : device.sharedUnitsOnlyOf(profile).toList()) {
                if (unit instanceof PhotoSyncUnit album && !album.isJoining())
                    result = plus(result, album.remainingWithout(album.participantId, library));
            }
            return result;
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
                var result = NOTHING;
                for (var photos : device.allPhotoUnits().toList()) {
                    if (photos != unit && !(photos.isActive() && !photos.isLibrary()
                            && photos.isParticipating(local.id())))
                        continue;
                    for (var other : photos.participants()) {
                        if (participant.equals(photos.holdings.profileParticipant(other.id())))
                            result = plus(result, photos.remainingWithout(other.id(), photos == unit ? null : unit));
                    }
                }
                return result;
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
