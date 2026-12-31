package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState.LocalProfile;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoContentService.Writer;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Addition;
import com.github.ruediste.p2psync.proto.Photo.PhotoProto;

/** The photo libraries of the profiles of this device, see {@code doc/photos.md}. */
public final class PhotoService {
    private static final Logger LOG = LoggerFactory.getLogger(PhotoService.class);
    private static final int COPY_BYTES = 1024 * 1024;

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
    private volatile PhotoKeep defaultKeep = PhotoKeep.ALL;

    public PhotoService(Device device, PhotoContentService contents) {
        this.device = device;
        this.contents = contents;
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

    /** Changes what this device stores permanently. */
    public void setKeep(ProfileId profile, PhotoKeep keep) {
        device.modify(() -> {
            var unit = requireLibrary(profile);
            if (unit.keep() != keep)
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
        return unit.canRecord() && unit.holdings.device(unit.participantId) == null
                ? () -> unit.setDevice(defaultKeep, false)
                : null;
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
        FAILED,
        NO_SPACE
    }

    private record Prepared(Writer writer, PhotoProto photo, byte[] thumbnail) {
    }

    /**
     * Copies files into the library. Blocks until this has been completed. Photos in the
     * recycle bin are restored.
     *
     * @return the results in the order of the files
     */
    public List<AddResult> add(ProfileId profile, List<PhotoFile> files) {
        var results = new ArrayList<AddResult>();
        var prepared = new ArrayList<Prepared>();
        var hashes = new HashSet<PhotoHash>();
        try {
            for (var file : files) {
                results.add(add(profile, file, prepared, hashes));
                if (prepared.size() == PhotoSyncUnit.MAX_ADDED_PHOTOS)
                    addPrepared(profile, prepared);
            }
            addPrepared(profile, prepared);
        } finally {
            if (device.blockedBy() == null && !device.isClosed())
                prepared.forEach(photo -> photo.writer.discard());
        }
        return results;
    }

    private AddResult add(ProfileId profile, PhotoFile file, List<Prepared> prepared,
            HashSet<PhotoHash> hashes) {
        if (!contents.hasSpaceFor(file.size()))
            return AddResult.NO_SPACE;
        var unit = device.read(() -> requireLibrary(profile));
        Writer writer = contents.startImport(unit, file.size());
        boolean used = false;
        try {
            try (InputStream in = file.open()) {
                for (byte[] data = in.readNBytes(COPY_BYTES); data.length > 0; data = in.readNBytes(COPY_BYTES)) {
                    if (writer.size() + data.length > file.size() && !contents.hasSpaceFor(data.length))
                        return AddResult.NO_SPACE;
                    writer.write(data);
                }
            } catch (IOException | SecurityException e) {
                LOG.info("Could not read {}: {}", file.name(), e.toString());
                return AddResult.FAILED;
            }
            var hash = writer.hash();
            if (!hashes.add(hash) || restoreExisting(profile, hash))
                return AddResult.PRESENT;
            var format = PhotoFormats.detect(writer.data());
            if (format == null)
                return AddResult.UNSUPPORTED;
            var source = contents.source();
            if (source == null || !source.canDecode(format))
                return AddResult.UNREADABLE;
            var metadata = source.readMetadata(format, writer.data());
            byte[] thumbnail = source.createPreview(format, writer.data(), PhotoSource.THUMBNAIL_PIXELS);
            var photo = PhotoProto.newBuilder().setOriginalHash(hash.toProto()).setFullHash(hash.toProto())
                    .setFullSize(writer.size()).setFormat(format.toProto()).setName(limitName(file.name()))
                    .setTakenAt(metadata.takenAt() == null ? file.modifiedAt() : metadata.takenAt())
                    .setWidth(metadata.width()).setHeight(metadata.height()).setDuration(metadata.duration());
            if (metadata.utcOffsetMinutes() != null)
                photo.setUtcOffsetMinutes(metadata.utcOffsetMinutes());
            prepared.add(new Prepared(writer, photo.build(), thumbnail));
            used = true;
            return AddResult.ADDED;
        } catch (UnreadablePhotoException e) {
            LOG.info("Could not decode {}: {}", file.name(), e.getMessage());
            return AddResult.UNREADABLE;
        } finally {
            if (!used && device.blockedBy() == null && !device.isClosed())
                writer.discard();
        }
    }

    /** Keeps the extension. */
    private static String limitName(String name) {
        return name.length() <= PhotoStore.MAX_NAME_LENGTH ? name
                : name.substring(name.length() - PhotoStore.MAX_NAME_LENGTH);
    }

    /** Whether the photo does not have to be stored on this device. */
    private boolean restoreExisting(ProfileId profile, PhotoHash original) {
        var entry = device.read(() -> {
            var unit = requireLibrary(profile);
            var existing = unit.photos.get(original);
            return existing != null && (device.photoContentStore().isHeld(unit.id, existing.fullHash(), Kind.FULL)
                    || unit.isBackedUp(existing)) ? existing : null;
        });
        if (entry == null)
            return false;
        if (entry.deletedAt() != null)
            restore(profile, List.of(original));
        return true;
    }

    private void addPrepared(ProfileId profile, List<Prepared> prepared) {
        if (prepared.isEmpty())
            return;
        device.modify(() -> {
            var unit = requireLibrary(profile);
            var storage = PhotoContentService.storage(contents.keepsImported(unit));
            for (var photo : prepared) {
                var hash = PhotoHash.fromProto(photo.photo.getFullHash());
                device.photoContentStore().completeIncoming(photo.writer.id, hash, unit.id, contents.now());
                device.photoSources().addImported(PhotoHash.fromProto(photo.photo.getOriginalHash()));
            }
            unit.add(prepared.stream().map(photo -> new Addition(photo.photo, photo.thumbnail, storage)).toList(),
                    false);
        });
        prepared.clear();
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

    private void inParts(List<PhotoHash> originals, java.util.function.Consumer<List<PhotoHash>> action) {
        for (int i = 0; i < originals.size(); i += PhotoSyncUnit.MAX_HASHES) {
            var part = originals.subList(i, Math.min(originals.size(), i + PhotoSyncUnit.MAX_HASHES));
            device.modify(() -> action.accept(part));
        }
    }
}
