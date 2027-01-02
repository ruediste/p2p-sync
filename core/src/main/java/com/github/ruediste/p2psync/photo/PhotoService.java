package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.time.Duration;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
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

/**
 * The photo libraries of the profiles of this device, and the photos of the
 * {@link PhotoAlbumService albums}, see {@code doc/photos.md}. The methods with a profile
 * concern its library.
 */
public final class PhotoService {
    private static final long WAIT_MILLIS = 500;
    /** The number of photos read while holding the device lock. */
    private static final int MONTHS_STEP = 200;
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
    final PhotoImportService imports;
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

    /** Whether photos are reduced when adding them. The same on all devices of the user. */
    public PhotoQuality quality(ProfileId profile) {
        return device.read(() -> {
            var unit = device.findLibrary(profile);
            return unit == null ? PhotoQuality.BEST : unit.photos.quality();
        });
    }

    /** Only affects the photos added afterwards. */
    public void setQuality(ProfileId profile, PhotoQuality quality) {
        device.modify(() -> {
            var unit = requireLibrary(profile);
            if (!unit.photos.quality().equals(quality))
                unit.setQuality(quality);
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
        if (device.haltedBy() != null || device.isClosed())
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
            throw new IllegalStateException("Your photos are not available");
        return unit;
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /**
     * The device lock has to be held. {@code null} if it is not available on this device. It
     * can be excluded.
     */
    private PhotoSyncUnit findUnit(PhotoCollection collection) {
        if (collection.isLibrary())
            return device.findLibrary(collection.profile());
        var unit = device.findAlbum(collection.album());
        return unit != null && unit.canRead(collection.profile())
                && device.albumLocalProfiles(unit.id).contains(collection.profile()) ? unit : null;
    }

    /**
     * For making changes. The device lock has to be held.
     *
     * @param write whether photos have to be added
     * @throws IllegalStateException if this is not possible
     */
    PhotoSyncUnit requireUnit(PhotoCollection collection, boolean write) {
        var unit = findUnit(collection);
        if (unit == null || !unit.canRecord())
            throw new IllegalStateException(collection.isLibrary() ? "Your photos are not available"
                    : "The album is not available");
        if (!collection.isLibrary() && !(write ? unit.canWrite(collection.profile())
                : unit.isParticipating(collection.profile())))
            throw new IllegalStateException("You can only view this album");
        return unit;
    }

    /** Reads from a library or an album, also while it is excluded. */
    private <T> T read(PhotoCollection collection, T missing, Function<PhotoSyncUnit, T> reader) {
        return device.read(() -> {
            var unit = findUnit(collection);
            return unit == null ? missing : reader.apply(unit);
        });
    }

    /** All photos which are not in the recycle bin, the latest first. */
    public List<PhotoStore.Position> timeline(PhotoCollection photos) {
        return read(photos, List.of(), unit -> unit.photos.timeline(null, Integer.MAX_VALUE));
    }

    public List<PhotoStore.Position> timeline(ProfileId profile) {
        return timeline(PhotoCollection.library(profile));
    }

    /** The same photos as {@link #timeline}, grouped by month. */
    public PhotoTimeline months(PhotoCollection photos) {
        return PhotoTimeline.group(timeline(photos), unclear -> {
            var result = new HashMap<PhotoHash, YearMonth>();
            for (int i = 0; i < unclear.size(); i += MONTHS_STEP) {
                var step = unclear.subList(i, Math.min(unclear.size(), i + MONTHS_STEP));
                read(photos, null, unit -> {
                    for (var position : step) {
                        var photo = unit.photos.get(position.original());
                        if (photo != null)
                            result.put(position.original(), photo.month());
                    }
                    return null;
                });
            }
            return result;
        });
    }

    /** {@code null} if the photo has been purged. */
    public PhotoEntry get(PhotoCollection photos, PhotoHash original) {
        return read(photos, null, unit -> unit.photos.get(original));
    }

    public PhotoEntry get(ProfileId profile, PhotoHash original) {
        return get(PhotoCollection.library(profile), original);
    }

    /** A JPEG file, {@code null} if the photo has been purged. */
    public byte[] thumbnail(PhotoCollection photos, PhotoHash original) {
        return read(photos, null, unit -> unit.photos.get(original) == null ? null : unit.photos.thumbnail(original));
    }

    public byte[] thumbnail(ProfileId profile, PhotoHash original) {
        return thumbnail(PhotoCollection.library(profile), original);
    }

    /**
     * The display preview of a photo as JPEG file. Requests it from another device if
     * necessary, so this can take long. {@code null} if no reachable device can supply it.
     */
    public byte[] displayPreview(PhotoCollection photos, PhotoEntry photo) {
        var network = device.network();
        var unit = device.read(() -> findUnit(photos));
        return unit == null || network == null || network.photos == null
                ? contents.displayPreview(photo.format(), photo.fullHash(), null)
                : network.photos.displayPreview(unit, photo);
    }

    public byte[] displayPreview(ProfileId profile, PhotoEntry photo) {
        return displayPreview(PhotoCollection.library(profile), photo);
    }

    /**
     * The full file of a photo. Requests it from another device if necessary, so this can
     * take long. {@code null} if no reachable device can supply it, or if stopped.
     *
     * @throws IOException if there is not enough space for it
     */
    public PhotoFullFile fullFile(PhotoCollection photos, PhotoEntry photo, TransferObserver observer)
            throws IOException {
        var local = contents.fullFile(photo.fullHash());
        if (local != null)
            return new PhotoFullFile(local, () -> {
            });
        var unit = device.read(() -> findUnit(photos));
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
    public byte[] fullImage(PhotoCollection photos, PhotoEntry photo, TransferObserver observer)
            throws IOException, UnreadablePhotoException {
        try (var file = fullFile(photos, photo, observer)) {
            return file == null ? null
                    : contents.source().createPreview(photo.format(), file.data, PhotoSource.ALL_PIXELS);
        }
    }

    public byte[] fullImage(ProfileId profile, PhotoEntry photo, TransferObserver observer)
            throws IOException, UnreadablePhotoException {
        return fullImage(PhotoCollection.library(profile), photo, observer);
    }

    /**
     * Whether trying again to retrieve the full file can succeed once another device is
     * reached. Not the case if the member who has added the photo is not in the album
     * anymore, and no other device stores it.
     */
    public boolean canBeSupplied(PhotoCollection photos, PhotoHash original) {
        return read(photos, false, unit -> {
            var entry = unit.photos.entry(original);
            return entry != null && unit.canBeSupplied(entry);
        });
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
    public boolean export(PhotoCollection photos, PhotoEntry photo, OutputStream target, TransferObserver observer)
            throws IOException {
        try (var file = fullFile(photos, photo, observer)) {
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

    public boolean export(ProfileId profile, PhotoEntry photo, OutputStream target, TransferObserver observer) throws IOException {
        return export(PhotoCollection.library(profile), photo, target, observer);
    }

    /** The photos of {@link LibraryInfo#onlyHere}. */
    public List<PhotoHash> onlyHere(ProfileId profile) {
        return read(PhotoCollection.library(profile), List.of(), PhotoSyncUnit::onlyCopies);
    }

    /** Whether two devices store the photo. */
    public boolean isBackedUp(PhotoCollection photos, PhotoEntry photo) {
        return read(photos, false, unit -> unit.isBackedUp(photo));
    }

    public boolean isBackedUp(ProfileId profile, PhotoEntry photo) {
        return isBackedUp(PhotoCollection.library(profile), photo);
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
        FAILED,
        /**
         * Only when saving a photo of an album: no device can supply it anymore, see
         * {@link PhotoService#canBeSupplied}.
         */
        UNAVAILABLE, NO_SPACE,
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

        /** Also ends reducing a photo. */
        boolean isCancelled();

        /**
         * Called regularly while a photo is being reduced, on any thread.
         *
         * @param part how much has been done for this photo, from 0 to 1
         */
        default void reducing(int added, String name, double part) {
        }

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
     * Copies files into the library or the album. Blocks until this has been completed. Photos in the
     * recycle bin are restored.
     *
     * @return the results in the order of the files
     */
    public List<AddResult> add(PhotoCollection photos, List<? extends PhotoFile> files) {
        return add(photos, files, false, NO_OBSERVER);
    }

    public List<AddResult> add(ProfileId profile, List<? extends PhotoFile> files) {
        return add(PhotoCollection.library(profile), files);
    }

    /**
     * Like {@link #add(ProfileId, List)}.
     *
     * @param limited whether to wait until there is space if this device passes on the
     *                photos, so only a small part of them is on it at the same time
     * @return the results of the files before adding them was cancelled
     */
    public List<AddResult> add(PhotoCollection photos, List<? extends PhotoFile> files, boolean limited,
            AddObserver observer) {
        var results = new ArrayList<AddResult>();
        try (var batch = imports.start(photos, false, true, true)) {
            for (var file : files) {
                while (limited && !observer.isCancelled() && !batch.fits(file.size())) {
                    batch.flush();
                    observer.progress(results.size(), true);
                    Thread.sleep(WAIT_MILLIS);
                }
                if (observer.isCancelled())
                    break;
                observer.progress(results.size(), false);
                var result = batch.add(file, new PhotoReducer.Observer() {
                    @Override
                    public void progress(double part) {
                        observer.reducing(results.size(), file.name(), part);
                    }

                    @Override
                    public boolean isCancelled() {
                        return observer.isCancelled();
                    }
                });
                if (result == AddResult.FAILED && observer.isCancelled())
                    break;
                results.add(result);
            }
            batch.flush();
            if (!batch.missingLibraries.isEmpty())
                observer.missingLibraries(batch.missingLibraries);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return results;
    }

    public List<AddResult> add(ProfileId profile, List<? extends PhotoFile> files, boolean limited,
            AddObserver observer) {
        return add(PhotoCollection.library(profile), files, limited, observer);
    }

    // ------------------------------------------------------------------
    // Deleting
    // ------------------------------------------------------------------

    /** Moves photos to the recycle bin. */
    public void delete(PhotoCollection photos, List<PhotoHash> originals) {
        inParts(originals, part -> requireUnit(photos, false).delete(photos.profile(), part, contents.now()));
    }

    public void delete(ProfileId profile, List<PhotoHash> originals) {
        delete(PhotoCollection.library(profile), originals);
    }

    public void restore(PhotoCollection photos, List<PhotoHash> originals) {
        inParts(originals, part -> requireUnit(photos, false).restore(photos.profile(), part));
    }

    public void restore(ProfileId profile, List<PhotoHash> originals) {
        restore(PhotoCollection.library(profile), originals);
    }

    /**
     * Removes photos from the recycle bin for good. The files are removed once all devices
     * know it.
     *
     * @throws IllegalStateException if the photos are paused. Another device can have restored
     *                               them
     */
    public void purge(PhotoCollection photos, List<PhotoHash> originals) {
        if (isPaused(photos))
            throw new IllegalStateException("Update the app to remove photos for good");
        inParts(originals, part -> requireUnit(photos, false).purge(photos.profile(), part));
        var unit = device.read(() -> findUnit(photos));
        if (unit != null)
            contents.compare(unit);
    }

    public void purge(ProfileId profile, List<PhotoHash> originals) {
        purge(PhotoCollection.library(profile), originals);
    }

    /**
     * A photo in the recycle bin.
     *
     * @param purgeAt when it is removed for good, in milliseconds since 1970-01-01
     */
    public record DeletedPhoto(PhotoHash original, long deletedAt, long purgeAt) {
    }

    /**
     * Whether changes of other devices are only received after an update of the application, see
     * {@link PhotoSyncUnit#isPaused()}.
     */
    public boolean isPaused(PhotoCollection photos) {
        return read(photos, false, PhotoSyncUnit::isPaused);
    }

    /** Whether the profile can add photos. */
    public boolean canAdd(PhotoCollection photos) {
        return read(photos, false, unit -> unit.canRecord() && (unit.isLibrary() || unit.canWrite(photos.profile())));
    }

    /** Whether the profile may delete and restore a photo. Otherwise, somebody else has added it. */
    public boolean mayModify(PhotoCollection photos, PhotoHash original) {
        return read(photos, false, unit -> {
            var entry = unit.photos.entry(original);
            return unit.canRecord() && entry != null && unit.mayModify(entry, photos.profile());
        });
    }

    /** The recycle bin, the last ones deleted first. Only contains what the profile may restore. */
    public List<DeletedPhoto> bin(PhotoCollection photos) {
        long now = contents.now();
        return read(photos, List.of(), unit -> unit.photos.bin(null, Integer.MAX_VALUE).stream()
                .filter(position -> unit.mayModify(unit.photos.entry(position.original()), photos.profile()))
                .map(position -> {
            Long seenAt = seenAt(unit, position.original());
            return new DeletedPhoto(position.original(), position.time(),
                    (seenAt == null ? now : seenAt) + RETENTION_MILLIS);
        }).toList());
    }

    public List<DeletedPhoto> bin(ProfileId profile) {
        return bin(PhotoCollection.library(profile));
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
        for (var unit : device.read(() -> device.allPhotoUnits()
                .filter(unit -> unit.canRecord() && !unit.isPaused()).toList())) {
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
            // in an album, the devices of the others remove the remaining ones
            for (var profile : device.read(unit::participatingProfiles)) {
                var permitted = device.read(() -> expired.stream().filter(original -> {
                    var entry = unit.photos.entry(original);
                    return entry != null && entry.hasDeletion() && unit.mayModify(entry, profile);
                }).toList());
                if (!permitted.isEmpty())
                    purge(unit.isLibrary() ? PhotoCollection.library(profile)
                            : PhotoCollection.album(profile, unit.id), permitted);
            }
        }
    }

    private void inParts(List<PhotoHash> originals, java.util.function.Consumer<List<PhotoHash>> action) {
        for (int i = 0; i < originals.size(); i += PhotoSyncUnit.MAX_HASHES) {
            var part = originals.subList(i, Math.min(originals.size(), i + PhotoSyncUnit.MAX_HASHES));
            device.modify(() -> action.accept(part));
        }
    }
}
