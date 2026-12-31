package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState.LocalProfile;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;
import com.github.ruediste.p2psync.photo.PhotoTransferService.TransferObserver;
import com.github.ruediste.p2psync.proto.Photo.PhotoBinEntryProto;
import com.github.ruediste.p2psync.sync.DataPart;

/** The photo libraries of the profiles of this device, see {@code doc/photos.md}. */
public final class PhotoService {
    private static final long WAIT_MILLIS = 500;
    private static final long RETENTION_MILLIS = Duration.ofDays(30).toMillis();

    /** The state of a library on this device. */
    public enum State {
        AVAILABLE,
        /** The data is retrieved from another device. */
        JOINING,
        /** This device does not take part anymore, and removes the library. */
        LEAVING,
        /**
         * Removed from the devices of the profile. The user has to be asked before joining
         * again, see {@link PhotoService#replaceLibrary}
         */
        REPLACEABLE,
        /** Removed from the devices of the profile. Joins again by itself */
        EXCLUDED
    }

    /**
     * @param onlyHere the number of photos no other device stores
     */
    public record LibraryInfo(State state, int onlyHere) {
    }

    private final Device device;
    private final PhotoContentService contents;
    private final PhotoImportService imports;
    private volatile PhotoKeep defaultKeep = PhotoKeep.ALL;

    public PhotoService(Device device, PhotoContentService contents) {
        this.device = device;
        this.contents = contents;
        imports = new PhotoImportService(device, contents);
    }

    /**
     * What this device keeps until the user changes it. Has to be set before starting the
     * device. All photos by default, as is suitable for a computer.
     */
    public void setDefaultKeep(PhotoKeep keep) {
        defaultKeep = keep;
    }

    // ------------------------------------------------------------------
    // Library
    // ------------------------------------------------------------------

    /** Counts the photos if necessary, so it can take a moment. */
    public LibraryInfo info(ProfileId profile) {
        return device.read(() -> {
            var unit = device.findAnyLibrary(profile);
            if (unit == null || unit.isJoining())
                return new LibraryInfo(State.JOINING, 0);
            if (unit.hasLeft())
                return new LibraryInfo(State.LEAVING, 0);
            if (!unit.isExcluded())
                return new LibraryInfo(State.AVAILABLE, 0);
            boolean replaceable = unit.isAccessRestored() && unit.needsReplacementConfirmation();
            return new LibraryInfo(replaceable ? State.REPLACEABLE : State.EXCLUDED, unit.countOnlyCopies());
        });
    }

    /** Whether {@link #info} is {@link State#AVAILABLE}. */
    public boolean isAvailable(ProfileId profile) {
        return device.read(() -> {
            var unit = device.findLibrary(profile);
            return unit != null && unit.canRecord();
        });
    }

    /**
     * Lets an excluded device join the library again. The photos which are only on this
     * device are lost.
     */
    public void replaceLibrary(ProfileId profile) {
        device.modify(() -> {
            var unit = device.findLibrary(profile);
            if (unit != null)
                unit.confirmReplacement();
        });
    }

    /** The number of photos which are lost if the profile is removed from this device. */
    public int countOnlyCopies(ProfileId profile) {
        return device.read(() -> {
            var unit = device.findLibrary(profile);
            return unit == null ? 0 : unit.countOnlyCopies();
        });
    }

    /** The settings of this device, see also {@link #setKeep}. */
    public PhotoSettings settings(ProfileId profile) {
        return device.read(() -> device.photoSources().settings(PhotoSyncUnit.libraryId(profile)));
    }

    /** Changes the settings of this device. */
    public void setSettings(ProfileId profile, UnaryOperator<PhotoSettings> change) {
        device.modify(() -> {
            var unit = requireLibrary(profile);
            var previous = device.photoSources().settings(unit.id);
            var next = change.apply(previous);
            if (!next.equals(previous))
                device.photoSources().setSettings(unit.id, next);
        });
    }

    /** Changes what this device stores permanently. */
    public void setKeep(ProfileId profile, PhotoKeep keep) {
        device.modify(() -> {
            var unit = requireLibrary(profile);
            // the default could not have been recorded yet
            if (unit.keep() != keep || unit.holdings.device(unit.participantId) == null)
                unit.setDevice(keep, unit.holdings.hasNoSpace(unit.participantId));
        });
    }

    /**
     * Records what this device keeps, and leaves the libraries of the profiles being
     * removed. Called whenever something has changed.
     */
    public void update() {
        if (device.blockedBy() != null || device.isClosed())
            return;
        while (true) {
            var change = device.read(() -> device.localProfiles().stream().map(this::nextChange)
                    .filter(java.util.Objects::nonNull).findFirst().isPresent());
            if (!change)
                return;
            device.modify(() -> device.localProfiles().stream().map(this::nextChange)
                    .filter(java.util.Objects::nonNull).toList().forEach(Runnable::run));
        }
    }

    /** {@code null} if there is nothing to be done. */
    private Runnable nextChange(LocalProfile profile) {
        var unit = device.findAnyLibrary(profile.id());
        if (profile.config().getRemoving())
            return unit == null ? null : removal(unit, profile);
        if (unit == null) {
            // removing the profile has been canceled
            var profileUnit = device.findProfileSyncUnit(profile.id());
            return profileUnit == null ? null
                    : () -> device.addLibrary(profile.id(), profileUnit.hasOtherParticipants());
        }
        if (!unit.canRecord())
            return null;
        var profileUnit = device.findProfileSyncUnit(profile.id());
        boolean profileAvailable = profileUnit != null && !profileUnit.isJoining() && !profileUnit.isExcluded()
                && !profileUnit.hasLeft();
        var profileParticipant = profileAvailable ? profileUnit.participantId : null;
        var recorded = unit.holdings.device(unit.participantId);
        if (recorded == null)
            return () -> unit.setDevice(defaultKeep, false, profileParticipant);
        if (!profileAvailable)
            return null;
        if (!profileParticipant.equals(unit.holdings.profileParticipant(unit.participantId)))
            return () -> unit.setDevice(unit.keep(), recorded.getNoSpace(), profileParticipant);
        // the user only removes a lost device from the profile
        for (var participant : unit.participants()) {
            var other = unit.holdings.profileParticipant(participant.id());
            if (!participant.local() && !participant.removing() && other != null && profileUnit.isRemoved(other)
                    && unit.canChangeParticipant(participant.id(), profile.id()))
                return () -> unit.removeParticipant(participant.id(), profile.id());
        }
        return null;
    }

    private Runnable removal(PhotoSyncUnit unit, LocalProfile profile) {
        if (unit.isJoining() || unit.isExcluded())
            return () -> device.removeUnitData(unit.id);
        // removed once another device has received this
        if (!unit.canRecord())
            return null;
        if (profile.config().getOnlyCopy())
            return unit.hasOtherParticipants() ? unit::leave : () -> device.removeUnitData(unit.id);
        // otherwise, removing the profile is canceled, or the library is still being joined
        // by the others
        var profileUnit = device.findProfileSyncUnit(profile.id());
        return profileUnit != null && profileUnit.hasOtherParticipants() && unit.hasOtherParticipants() ? unit::leave
                : null;
    }

    private PhotoSyncUnit requireLibrary(ProfileId profile) {
        var unit = device.findLibrary(profile);
        if (unit == null || !unit.canRecord())
            throw new IllegalStateException("The photo library is not available");
        return unit;
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /** Reads from the library of a profile, also while it is excluded. */
    private <T> T read(ProfileId profile, T missing, Function<PhotoSyncUnit, T> reader) {
        return device.read(() -> {
            var unit = device.findLibrary(profile);
            return unit == null ? missing : reader.apply(unit);
        });
    }

    /** All photos which are not in the recycle bin, the latest first. */
    public List<PhotoStore.Position> timeline(ProfileId profile) {
        return read(profile, List.of(), unit -> unit.photos.timeline(null, Integer.MAX_VALUE));
    }

    /** {@code null} if the photo has been purged. */
    public PhotoEntry get(ProfileId profile, PhotoHash original) {
        return read(profile, null, unit -> unit.photos.get(original));
    }

    /** A JPEG file, {@code null} if the photo has been purged. */
    public byte[] thumbnail(ProfileId profile, PhotoHash original) {
        return read(profile, null, unit -> unit.photos.get(original) == null ? null : unit.photos.thumbnail(original));
    }

    /**
     * The display preview of a photo as JPEG file. Requests it from another device if
     * necessary, so this can take long. {@code null} if no reachable device can supply it.
     */
    public byte[] displayPreview(ProfileId profile, PhotoEntry photo) {
        var network = device.network();
        return network == null || network.photos == null
                ? contents.displayPreview(photo.format(), photo.fullHash(), null)
                : network.photos.displayPreview(profile, photo);
    }

    /**
     * The full file of a photo. Requests it from another device if necessary, so this can
     * take long. {@code null} if no reachable device can supply it, or if stopped.
     *
     * @throws IOException if there is not enough space for it
     */
    public PhotoFullFile fullFile(ProfileId profile, PhotoEntry photo, TransferObserver observer)
            throws IOException {
        var local = contents.fullFile(photo.fullHash());
        if (local != null)
            return new PhotoFullFile(local, () -> {
            });
        var unit = device.read(() -> device.findLibrary(profile));
        var network = device.network();
        if (unit == null || network == null || network.photos == null)
            return null;
        if (!contents.hasSpaceFor(photo.fullSize()))
            throw new IOException("There is not enough space on this device");
        return network.photos.retrieveFullFile(unit, photo, observer);
    }

    /**
     * The image in full resolution, or a still image of a video. See {@link #fullFile}.
     *
     * @return a JPEG file with the orientation applied, {@code null} if the full file is not
     *         available
     * @throws UnreadablePhotoException if this device cannot decode it
     */
    public byte[] fullImage(ProfileId profile, PhotoEntry photo, TransferObserver observer)
            throws IOException, UnreadablePhotoException {
        try (var file = fullFile(profile, photo, observer)) {
            return file == null ? null
                    : contents.source().createPreview(photo.format(), file.data, PhotoSource.ALL_PIXELS);
        }
    }

    /** Whether the full file is on this device. */
    public boolean isStoredHere(PhotoEntry photo) {
        return contents.fullFile(photo.fullHash()) != null;
    }

    /**
     * Copies the full file of a photo. See {@link #fullFile}.
     *
     * @return whether it was available and not damaged. Otherwise, what has been written has
     *         to be discarded
     */
    public boolean export(ProfileId profile, PhotoEntry photo, OutputStream target, TransferObserver observer)
            throws IOException {
        try (var file = fullFile(profile, photo, observer)) {
            if (file == null)
                return false;
            // the content could be damaged, or removed from the cache meanwhile
            var out = new DigestOutputStream(target, DataPart.newDigest());
            try (var in = file.data.open()) {
                in.transferTo(out);
            }
            boolean intact = PhotoHash.fromBytes(out.getMessageDigest().digest()).equals(photo.fullHash());
            if (!intact)
                contents.removeDamaged(photo.fullHash());
            return intact;
        }
    }

    /** The photos of {@link LibraryInfo#onlyHere}. */
    public List<PhotoHash> onlyHere(ProfileId profile) {
        return read(profile, List.of(), PhotoSyncUnit::onlyCopies);
    }

    /** Whether two devices store the photo. */
    public boolean isBackedUp(ProfileId profile, PhotoEntry photo) {
        return read(profile, false, unit -> unit.isBackedUp(photo));
    }

    // ------------------------------------------------------------------
    // Adding
    // ------------------------------------------------------------------

    /** A file to be added. */
    public interface PhotoFile {
        String name();

        /** In bytes, can be different when reading it. */
        long size();

        /** In milliseconds since 1970-01-01. Used if the file does not contain the time. */
        long modifiedAt();

        InputStream open() throws IOException;
    }

    public enum AddResult {
        ADDED,
        /** Already in the library. */
        PRESENT,
        /** The format is not supported. */
        UNSUPPORTED,
        /** The file is damaged, or this device cannot decode the format. */
        UNREADABLE,
        /** The file cannot be read anymore. */
        FAILED, NO_SPACE,
        /** Converting takes long, and has to wait until the battery is being charged. */
        POSTPONED,
        /** See {@link AddObserver#missingLibraries}. */
        MISSING_LIBRARY
    }

    /** Follows adding several files, and decides whether to continue. */
    public interface AddObserver {
        /**
         * Called before each file.
         *
         * @param waiting whether the previous ones have to be passed on first. Called
         *                regularly in this case
         */
        void progress(int added, boolean waiting);

        boolean isCancelled();

        /** What the user has to install to add the files with {@link AddResult#MISSING_LIBRARY}. */
        default void missingLibraries(Set<String> libraries) {
        }
    }

    private static final AddObserver NO_OBSERVER = new AddObserver() {
        @Override
        public void progress(int added, boolean waiting) {
            // not shown
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    };

    /**
     * Copies files into the library. Blocks until this has been completed. Photos in the
     * recycle bin are restored.
     *
     * @return the results in the order of the files
     */
    public List<AddResult> add(ProfileId profile, List<? extends PhotoFile> files) {
        return add(profile, files, false, NO_OBSERVER);
    }

    /**
     * Like {@link #add(ProfileId, List)}.
     *
     * @param limited whether to wait until there is space if this device passes on the
     *                photos, so only a small part of them is on it at the same time
     * @return the results of the files before adding them was cancelled
     */
    public List<AddResult> add(ProfileId profile, List<? extends PhotoFile> files, boolean limited,
            AddObserver observer) {
        var results = new ArrayList<AddResult>();
        try (var batch = imports.start(profile, false, true)) {
            for (var file : files) {
                while (limited && !observer.isCancelled() && !batch.fits(file.size())) {
                    batch.flush();
                    observer.progress(results.size(), true);
                    Thread.sleep(WAIT_MILLIS);
                }
                if (observer.isCancelled())
                    break;
                observer.progress(results.size(), false);
                results.add(batch.add(file));
            }
            batch.flush();
            if (!batch.missingLibraries.isEmpty())
                observer.missingLibraries(batch.missingLibraries);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return results;
    }

    // ------------------------------------------------------------------
    // Deleting
    // ------------------------------------------------------------------

    /** Moves photos to the recycle bin. */
    public void delete(ProfileId profile, List<PhotoHash> originals) {
        inParts(originals, part -> requireLibrary(profile).delete(part, contents.now()));
    }

    public void restore(ProfileId profile, List<PhotoHash> originals) {
        inParts(originals, part -> requireLibrary(profile).restore(part));
    }

    /**
     * Removes photos from the recycle bin for good. The files are removed once all devices
     * know it.
     */
    public void purge(ProfileId profile, List<PhotoHash> originals) {
        inParts(originals, part -> requireLibrary(profile).purge(part));
        var unit = device.read(() -> device.findLibrary(profile));
        if (unit != null)
            contents.compare(unit);
    }

    /**
     * A photo in the recycle bin.
     *
     * @param purgeAt when it is removed for good, in milliseconds since 1970-01-01
     */
    public record DeletedPhoto(PhotoHash original, long deletedAt, long purgeAt) {
    }

    /** The recycle bin, the last ones deleted first. */
    public List<DeletedPhoto> bin(ProfileId profile) {
        long now = contents.now();
        return read(profile, List.of(), unit -> unit.photos.bin(null, Integer.MAX_VALUE).stream().map(position -> {
            Long seenAt = seenAt(unit, position.original());
            return new DeletedPhoto(position.original(), position.time(),
                    (seenAt == null ? now : seenAt) + RETENTION_MILLIS);
        }).toList());
    }

    /** {@code null} if this device has not noticed it before. */
    private Long seenAt(PhotoSyncUnit unit, PhotoHash original) {
        var known = device.photoSources().binEntry(unit.id, original);
        return known == null || !known.getDeletedBy().equals(unit.photos.entry(original).getDeletion().getOperation())
                || known.getSeenAt() > contents.now() ? null : known.getSeenAt();
    }

    /**
     * Removes the photos which have been in the recycle bins for 30 days. The time is
     * measured by this device and starts when it has received the operation, so another
     * device with a wrong clock cannot cause photos to be removed too early.
     */
    void maintainBin() {
        for (var profile : device.read(() -> device.localProfiles().stream().map(LocalProfile::id).toList())) {
            var unit = device.read(() -> {
                var library = device.findLibrary(profile);
                return library != null && library.canRecord() ? library : null;
            });
            if (unit == null)
                continue;
            var originals = device.read(() -> unit.photos.bin(null, Integer.MAX_VALUE).stream()
                    .map(PhotoStore.Position::original).toList());
            var present = Set.copyOf(originals);
            var unseen = device.read(() -> originals.stream().filter(photo -> seenAt(unit, photo) == null).toList());
            if (!unseen.isEmpty() || device.read(() -> device.photoSources().hasOtherBinEntries(unit.id,
                    present::contains)))
                device.modifySilently(() -> {
                    device.photoSources().retainBin(unit.id, present::contains);
                    for (var original : unseen) {
                        var entry = unit.photos.entry(original);
                        if (entry != null && entry.hasDeletion())
                            device.photoSources().setBinEntry(unit.id, original, PhotoBinEntryProto.newBuilder()
                                    .setDeletedBy(entry.getDeletion().getOperation()).setSeenAt(contents.now())
                                    .build());
                    }
                    return null;
                });
            long limit = contents.now() - RETENTION_MILLIS;
            var expired = device.read(() -> originals.stream().filter(original -> {
                var entry = unit.photos.entry(original);
                Long seenAt = entry == null || !entry.hasDeletion() ? null : seenAt(unit, original);
                return seenAt != null && seenAt <= limit;
            }).toList());
            if (!expired.isEmpty())
                purge(profile, expired);
        }
    }

    private void inParts(List<PhotoHash> originals, java.util.function.Consumer<List<PhotoHash>> action) {
        for (int i = 0; i < originals.size(); i += PhotoSyncUnit.MAX_HASHES) {
            var part = originals.subList(i, Math.min(originals.size(), i + PhotoSyncUnit.MAX_HASHES));
            device.modify(() -> action.accept(part));
        }
    }
}
