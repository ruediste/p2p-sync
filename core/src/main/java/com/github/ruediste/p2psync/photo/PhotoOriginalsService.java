package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoGallery.GalleryFile;
import com.github.ruediste.p2psync.photo.PhotoSettings.Originals;
import com.github.ruediste.p2psync.util.LoggedError;

/**
 * Determines which files can be removed from the gallery of the phone, as the photos are
 * stored elsewhere. The files are removed by the caller, as this needs a confirmation of
 * the user. See {@code doc/photos.md}.
 */
public final class PhotoOriginalsService {
    private static final Logger LOG = LoggerFactory.getLogger(PhotoOriginalsService.class);
    private static final int STEP = 200;

    /**
     * A file which can be removed.
     *
     * @param converted  whether the full file of the photo is another one
     * @param singleCopy whether only one device stores the photo afterwards
     */
    public record Original(GalleryFile file, PhotoHash hash, boolean converted, boolean singleCopy) {
    }

    /**
     * @param originals   the files which can be removed
     * @param deleted     those of photos which have been deleted everywhere
     * @param notStored   the number of files which remain, as the photos are not stored
     *                    elsewhere
     */
    public record Removal(List<Original> originals, List<Original> deleted, int notStored) {
        public long bytes() {
            return originals.stream().mapToLong(original -> original.file.file().size()).sum();
        }
    }

    private final Device device;

    public PhotoOriginalsService(Device device) {
        this.device = device;
    }

    /**
     * Examines the albums which are backed up.
     *
     * @param keep what remains in the gallery nevertheless
     * @return {@code null} if the library is not available, or it is paused
     * @throws IOException if the gallery cannot be read
     */
    public Removal removable(ProfileId profile, PhotoGallery gallery, Originals keep) throws IOException {
        var unit = library(profile);
        if (unit == null)
            return null;
        var settings = device.read(() -> device.photoSources().settings(unit.id));
        long recent = device.photoContents.now() - Duration.ofDays(keep.keepRecentDays()).toMillis();
        var files = gallery.files(settings.albums(), 0);
        var originals = new ArrayList<Original>();
        var deleted = new ArrayList<Original>();
        int notStored = 0;
        for (int i = 0; i < files.size(); i += STEP) {
            var part = files.subList(i, Math.min(files.size(), i + STEP));
            var states = device.read(() -> part.stream().map(file -> state(unit, file)).toList());
            for (int k = 0; k < part.size(); k++) {
                var file = part.get(k);
                var state = states.get(k);
                if (state.kind == StateKind.NOT_STORED)
                    notStored++;
                else {
                    var original = new Original(file, state.hash, state.converted, state.singleCopy);
                    if (state.kind == StateKind.DELETED)
                        deleted.add(original);
                    else if (!isKept(file, state.takenAt, keep, recent))
                        originals.add(original);
                }
            }
        }
        return new Removal(List.copyOf(originals), List.copyOf(deleted), notStored);
    }

    private PhotoSyncUnit library(ProfileId profile) {
        return device.read(() -> {
            var unit = device.findLibrary(profile);
            // while the unit is paused, the others can have removed what they have announced to keep
            return unit != null && unit.canRecord() && !unit.isPaused() ? unit : null;
        });
    }

    private static boolean isKept(GalleryFile file, long takenAt, Originals keep, long recent) {
        return keep.keepRecentDays() > 0 && Math.max(takenAt, file.addedAt()) > recent
                || keep.keepAlbums().contains(file.album())
                || file.favorite() && keep.keepAlbums().contains(PhotoSettings.FAVORITES);
    }

    private enum StateKind {
        /** The photo is not stored elsewhere, or the file has not been examined yet. */
        NOT_STORED, STORED, DELETED
    }

    private record FileState(StateKind kind, PhotoHash hash, long takenAt, boolean converted, boolean singleCopy) {
        static final FileState NOT_STORED = new FileState(StateKind.NOT_STORED, null, 0, false, false);
    }

    private FileState state(PhotoSyncUnit unit, GalleryFile file) {
        var hash = device.photoSources().hash(file.id(), file.generation());
        return hash == null ? FileState.NOT_STORED : state(unit, hash);
    }

    private FileState state(PhotoSyncUnit unit, PhotoHash hash) {
        if (unit.photos.isPurged(hash))
            return new FileState(StateKind.DELETED, hash, 0, false, false);
        var entries = PhotoContentService.entries(unit, hash).stream().map(PhotoEntry::of).toList();
        // a file can be the full file of one photo, and the original of another one
        if (entries.isEmpty() || !entries.stream().allMatch(entry -> isStored(unit, entry)))
            return FileState.NOT_STORED;
        var shown = entries.stream().filter(entry -> entry.deletedAt() == null).findFirst();
        var entry = shown.orElse(entries.get(0));
        return new FileState(shown.isPresent() ? StateKind.STORED : StateKind.DELETED, hash, entry.takenAt(),
                !entry.fullHash().equals(hash),
                entries.stream().anyMatch(other -> unit.holdings.holders(other.fullHash(), false).size() < 2));
    }

    /** Whether the photo is not lost without the file in the gallery. */
    private boolean isStored(PhotoSyncUnit unit, PhotoEntry entry) {
        if (unit.holdings.holders(entry.fullHash(), false).size() >= PhotoHoldingStore.REQUIRED_COPIES)
            return true;
        if (unit.keep() != PhotoKeep.NONE)
            return isHeld(unit, entry);
        return device.photoSources().settings(unit.id).oneOtherDevice() && unit.holdings
                .holders(entry.fullHash(), true).stream().anyMatch(holder -> !holder.equals(unit.participantId));
    }

    private boolean isHeld(PhotoSyncUnit unit, PhotoEntry entry) {
        return device.photoContentStore().isHeld(unit.id, entry.fullHash(), Kind.FULL);
    }

    // ------------------------------------------------------------------
    // Verifying
    // ------------------------------------------------------------------

    /**
     * Has to be called just before removing files. Reads the files again and compares them
     * with what this device stores, so it can take long.
     *
     * @param cancelled checked regularly
     * @return those which can be removed safely, empty if cancelled
     */
    public List<Original> verify(ProfileId profile, List<Original> originals, BooleanSupplier cancelled) {
        var unit = library(profile);
        if (unit == null)
            return List.of();
        // what has been imported must survive a power failure
        device.force();
        var result = new ArrayList<Original>();
        for (var original : originals) {
            if (cancelled.getAsBoolean())
                return List.of();
            if (original.hash.equals(hash(original.file, cancelled)) && isIntact(unit, original.hash, cancelled)
                    && device.read(() -> unit.canRecord() && !unit.isPaused()
                            && state(unit, original.hash).kind != StateKind.NOT_STORED))
                result.add(original);
        }
        return cancelled.getAsBoolean() ? List.of() : result;
    }

    private static PhotoHash hash(GalleryFile file, BooleanSupplier cancelled) {
        try (InputStream in = file.file().open()) {
            return PhotoHash.of(in, cancelled);
        } catch (IOException | SecurityException e) {
            LOG.info("Could not read a file of the gallery: {}", new LoggedError(e));
            return null;
        }
    }

    /** Whether the full files on this device are not damaged. Others verify theirs when receiving them. */
    private boolean isIntact(PhotoSyncUnit unit, PhotoHash hash, BooleanSupplier cancelled) {
        Set<PhotoHash> held = device.read(() -> PhotoContentService.entries(unit, hash).stream().map(PhotoEntry::of)
                .filter(entry -> isHeld(unit, entry)).map(PhotoEntry::fullHash)
                .collect(java.util.stream.Collectors.toSet()));
        for (var fullHash : held) {
            var data = device.photoContents.fullFile(fullHash);
            // passed on in the meantime
            if (data == null)
                continue;
            try (var in = data.open()) {
                var actual = PhotoHash.of(in, cancelled);
                if (actual == null)
                    return false;
                if (!actual.equals(fullHash)) {
                    if (device.photoContents.fullFile(fullHash) != null)
                        device.photoContents.removeDamaged(fullHash);
                    return false;
                }
            } catch (IOException e) {
                return false;
            }
        }
        return true;
    }
}
