package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CancellationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoContentService.Writer;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile;
import com.github.ruediste.p2psync.photo.PhotoSource.MissingLibraryException;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Addition;
import com.github.ruediste.p2psync.proto.Photo.PhotoEntryProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoStorageProto;
import com.github.ruediste.p2psync.util.LoggedError;

/** Copies files into the library, and converts or reduces them if necessary. */
final class PhotoImportService {
    private static final Logger LOG = LoggerFactory.getLogger(PhotoImportService.class);
    private static final int COPY_BYTES = 1024 * 1024;

    private final Device device;
    private final PhotoContentService contents;

    PhotoImportService(Device device, PhotoContentService contents) {
        this.device = device;
        this.contents = contents;
    }

    /**
     * Starts adding files to a library or an album.
     *
     * @param backup      whether photos which have been deleted are ignored. Otherwise, they
     *                    are restored
     * @param mayCompress see {@link PhotoSource#convert}
     * @param mayReduce   whether photos can be reduced, which takes several seconds for each.
     *                    Otherwise, those which would be are postponed
     */
    Batch start(PhotoCollection target, boolean backup, boolean mayCompress, boolean mayReduce) {
        return new Batch(target, backup, mayCompress, mayReduce);
    }

    private record Prepared(Writer writer, PhotoHash fullHash, PhotoProto photo, byte[] thumbnail) {
    }

    private static final class NoSpaceException extends IOException {
        private static final long serialVersionUID = 1L;
    }

    /**
     * Adds files in groups. What has been added since the last {@link #flush()} is discarded
     * when closing it. Not thread safe.
     */
    final class Batch implements AutoCloseable {
        private final PhotoCollection target;
        private final boolean backup;
        private final boolean mayCompress;
        private final boolean mayReduce;
        private final List<Prepared> prepared = new ArrayList<>();
        private long preparedBytes;
        /** What has to be installed for the files which could not be added. */
        final Set<String> missingLibraries = new TreeSet<>();
        private final Set<PhotoHash> added = new HashSet<>();

        private Batch(PhotoCollection target, boolean backup, boolean mayCompress, boolean mayReduce) {
            this.target = target;
            this.backup = backup;
            this.mayCompress = mayCompress;
            this.mayReduce = mayReduce;
        }

        private PhotoSyncUnit unit() {
            return device.photos.requireUnit(target, true);
        }

        /**
         * Whether a file can be added without exceeding the limit of what is waiting for being
         * passed on. A file larger than the limit has to be the only one.
         */
        boolean fits(long size) {
            long waiting = preparedBytes + device.read(() -> unit().keep() != PhotoKeep.NONE ? 0
                    : contents.waitingBytes(unit(), contents.maxWaitingBytes()));
            return waiting == 0 || device.read(() -> unit().keep()) != PhotoKeep.NONE
                    || waiting + size <= contents.maxWaitingBytes();
        }

        boolean isEmpty() {
            return prepared.isEmpty();
        }

        /**
         * The file is only stored after the group is complete, or {@link #flush()}.
         *
         * @param observer mainly for reducing the photo. If it is cancelled, the result is {@link AddResult#FAILED}
         */
        AddResult add(PhotoFile file, PhotoReducer.Observer observer) {
            if (!contents.hasSpaceFor(file.size()))
                return AddResult.NO_SPACE;
            var writers = new ArrayList<Writer>();
            try {
                var original = start(writers, file.size());
                copy(file, original, observer);
                var hash = original.hash();
                if (!added.add(hash))
                    return AddResult.PRESENT;
                if (!target.isLibrary() && addFromLibrary(target, List.of(hash)) > 0)
                    return AddResult.ADDED;
                var known = device.read(() -> backup && !contents.needsImport(unit(), hash) ? null
                        : PhotoContentService.entries(unit(), hash));
                if (known == null || !backup && restoreExisting(known))
                    return AddResult.PRESENT;
                var result = prepare(file, original, hash, known, writers, observer);
                if (result == AddResult.ADDED) {
                    var last = prepared.get(prepared.size() - 1);
                    preparedBytes += last.writer.size();
                    writers.remove(last.writer);
                    if (prepared.size() == PhotoSyncUnit.MAX_ADDED_PHOTOS)
                        flush();
                } else
                    added.remove(hash);
                return result;
            } catch (NoSpaceException e) {
                return AddResult.NO_SPACE;
            } catch (MissingLibraryException e) {
                missingLibraries.add(e.library);
                return AddResult.MISSING_LIBRARY;
            } catch (UnreadablePhotoException e) {
                LOG.info("Could not decode a file: {}", new LoggedError(e));
                return AddResult.UNREADABLE;
            } catch (CancellationException e) {
                return AddResult.FAILED;
            } catch (IOException | SecurityException | OutOfMemoryError e) {
                // the others can still be added
                LOG.info("Could not read a file: {}", new LoggedError(e));
                return AddResult.FAILED;
            } finally {
                discard(writers);
            }
        }

        private Writer start(List<Writer> writers, long size) {
            var writer = contents.startImport(device.read(this::unit), size);
            writers.add(writer);
            return writer;
        }

        private void copy(PhotoFile file, Writer writer, PhotoReducer.Observer observer) throws IOException {
            try (InputStream in = file.open()) {
                for (byte[] data = in.readNBytes(COPY_BYTES); data.length > 0; data = in.readNBytes(COPY_BYTES)) {
                    if (observer.isCancelled())
                        throw new CancellationException();
                    if (writer.size() + data.length > file.size() && !contents.hasSpaceFor(data.length))
                        throw new NoSpaceException();
                    writer.write(data);
                }
            }
        }

        private AddResult prepare(PhotoFile file, Writer original, PhotoHash hash, List<PhotoEntryProto> known,
                List<Writer> writers, PhotoReducer.Observer observer) throws UnreadablePhotoException, IOException {
            for (var entry : known) {
                // the full file of a known photo: neither converted nor reduced again
                if (hash.equals(PhotoHash.fromProto(entry.getPhoto().getFullHash()))) {
                    byte[] thumbnail = device.read(() -> {
                        var id = PhotoHash.fromProto(entry.getPhoto().getOriginalHash());
                        return unit().photos.entry(id) == null ? null : unit().photos.thumbnail(id);
                    });
                    if (thumbnail != null) {
                        prepared.add(new Prepared(original, hash, entry.getPhoto(), thumbnail));
                        return AddResult.ADDED;
                    }
                }
            }
            var source = contents.source();
            if (source == null)
                return AddResult.UNSUPPORTED;
            var full = original;
            var fullHash = hash;
            var format = PhotoFormats.detect(original.data());
            if (format == null) {
                full = start(writers, 0);
                switch (convert(source, original.data(), file.name(), full)) {
                    case DONE -> {
                        fullHash = full.hash();
                        format = PhotoFormats.detect(full.data());
                    }
                    case POSTPONED -> {
                        return AddResult.POSTPONED;
                    }
                    case UNSUPPORTED -> {
                        return AddResult.UNSUPPORTED;
                    }
                }
                if (format == null)
                    throw new IllegalStateException("The converted file does not have a supported format");
            }
            if (!source.canDecode(format))
                return AddResult.UNREADABLE;
            var quality = quality();
            if (format == PhotoFormat.JPEG && quality.isReduced()) {
                if (!mayReduce)
                    return AddResult.POSTPONED;
                byte[] reduced = source.reduce(full.data(), quality, observer);
                if (reduced != null) {
                    full = start(writers, reduced.length);
                    write(reduced, full);
                    fullHash = full.hash();
                }
            }
            // the source can keep a copy while the same one is used
            var data = full.data();
            var photo = describe(source, format, data, hash, fullHash, file.name(), file.modifiedAt());
            byte[] thumbnail = source.createPreview(format, data, PhotoSource.THUMBNAIL_PIXELS);
            prepared.add(new Prepared(full, fullHash, photo, thumbnail));
            return AddResult.ADDED;
        }

        /** The setting of the library also applies to photos which are only added to an album. */
        private PhotoQuality quality() {
            return device.photos.quality(target.profile());
        }

        private void write(byte[] data, Writer writer) throws IOException {
            if (!contents.hasSpaceFor(data.length))
                throw new NoSpaceException();
            for (int offset = 0; offset < data.length; offset += COPY_BYTES)
                writer.write(Arrays.copyOfRange(data, offset, Math.min(data.length, offset + COPY_BYTES)));
        }

        private PhotoSource.Conversion convert(PhotoSource source, PhotoData data, String name, Writer target)
                throws UnreadablePhotoException, IOException {
            return source.convert(data, name, mayCompress, new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    write(new byte[] { (byte) value }, 0, 1);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    if (!contents.hasSpaceFor(length))
                        throw new NoSpaceException();
                    target.write(Arrays.copyOfRange(bytes, offset, offset + length));
                }
            });
        }

        /** Whether the photo does not have to be stored on this device. */
        private boolean restoreExisting(List<PhotoEntryProto> known) {
            var stored = device.read(() -> known.stream()
                    // otherwise, it is added like a new one
                    .filter(entry -> !entry.hasDeletion() || unit().mayModify(entry, target.profile()))
                    .map(PhotoEntry::of)
                    .filter(entry -> device.photoContentStore().isHeld(unit().id, entry.fullHash(), Kind.FULL)
                            || unit().isBackedUp(entry)
                            || !contents.needsImport(unit(), entry.id()) && entry.deletedAt() == null)
                    .toList());
            if (stored.isEmpty())
                return false;
            var deleted = stored.stream().filter(entry -> entry.deletedAt() != null).map(PhotoEntry::id).toList();
            if (!deleted.isEmpty())
                device.modify(() -> unit().restore(target.profile(), deleted));
            return true;
        }

        /** Stores the files added so far. */
        void flush() {
            if (prepared.isEmpty())
                return;
            device.modify(() -> {
                var unit = unit();
                var storage = PhotoContentService.storage(contents.keepsImported(unit));
                for (var photo : prepared) {
                    device.photoContentStore().completeIncoming(photo.writer.id, photo.fullHash, unit.id,
                            contents.now());
                    device.photoSources().addImported(PhotoHash.fromProto(photo.photo.getOriginalHash()));
                }
                unit.add(target.profile(), prepared.stream().map(photo -> new Addition(photo.photo, photo.thumbnail, storage)).toList(),
                        backup);
            });
            prepared.clear();
            preparedBytes = 0;
        }

        @Override
        public void close() {
            discard(prepared.stream().map(Prepared::writer).toList());
            prepared.clear();
        }

        private void discard(List<Writer> writers) {
            if (device.haltedBy() == null && !device.isClosed())
                writers.forEach(Writer::discard);
        }
    }

    private static PhotoProto describe(PhotoSource source, PhotoFormat format, PhotoData data, PhotoHash original,
            PhotoHash fullHash, String name, long defaultTakenAt) throws UnreadablePhotoException, IOException {
        var metadata = source.readMetadata(format, data);
        var photo = PhotoProto.newBuilder().setOriginalHash(original.toProto()).setFullHash(fullHash.toProto())
                .setFullSize(data.size()).setFormat(format.toProto()).setName(limitName(name))
                .setTakenAt(metadata.takenAt() == null ? defaultTakenAt : metadata.takenAt())
                .setWidth(metadata.width()).setHeight(metadata.height()).setDuration(metadata.duration());
        if (metadata.utcOffsetMinutes() != null)
            photo.setUtcOffsetMinutes(metadata.utcOffsetMinutes());
        return photo.build();
    }

    // ------------------------------------------------------------------
    // Between the library and the albums
    // ------------------------------------------------------------------

    /**
     * Adds photos of the library to an album. The full files are neither copied nor
     * retrieved.
     *
     * @return how many of the photos are in the library
     */
    int addFromLibrary(PhotoCollection album, List<PhotoHash> originals) {
        int result = 0;
        for (int i = 0; i < originals.size(); i += PhotoSyncUnit.MAX_ADDED_PHOTOS) {
            var part = originals.subList(i, Math.min(originals.size(), i + PhotoSyncUnit.MAX_ADDED_PHOTOS));
            if (device.read(() -> libraryPhotos(album.profile(), part).isEmpty()))
                continue;
            result += device.modify(() -> {
                var unit = device.photos.requireUnit(album, true);
                var photos = libraryPhotos(album.profile(), part);
                var additions = photos.stream().filter(photo -> {
                    var existing = unit.photos.entry(PhotoHash.fromProto(photo.getPhoto().getOriginalHash()));
                    return existing == null || existing.hasDeletion();
                }).map(photo -> addition(device.findLibrary(album.profile()), unit, photo)).toList();
                if (!additions.isEmpty())
                    unit.add(album.profile(), additions, false);
                return photos.size();
            });
        }
        return result;
    }

    private List<PhotoEntryProto> libraryPhotos(ProfileId profile, List<PhotoHash> originals) {
        var library = device.findLibrary(profile);
        return library == null ? List.of()
                : originals.stream().distinct().map(library.photos::entry)
                        .filter(photo -> photo != null && !photo.hasDeletion()).toList();
    }

    /** Holds the full file for the album, if this device is responsible for it. */
    private Addition addition(PhotoSyncUnit library, PhotoSyncUnit album, PhotoEntryProto photo) {
        var fullHash = PhotoHash.fromProto(photo.getPhoto().getFullHash());
        var store = device.photoContentStore();
        boolean keep = contents.keeps(album, photo);
        boolean hold = store.contains(fullHash, Kind.FULL) && (keep || store.isHeld(library.id, fullHash, Kind.FULL)
                || library.holdings.holders(fullHash, false).isEmpty());
        if (hold)
            store.hold(album.id, fullHash, Kind.FULL);
        return new Addition(photo.getPhoto(),
                library.photos.thumbnail(PhotoHash.fromProto(photo.getPhoto().getOriginalHash())),
                hold ? PhotoContentService.storage(keep) : PhotoStorageProto.PHOTO_NOT_STORED);
    }

    /**
     * Adds a photo of an album, whose full file is on this device, to the library of the
     * profile. The full file is not copied.
     */
    AddResult addToLibrary(ProfileId profile, PhotoEntry photo) {
        var fullHash = photo.fullHash();
        // Only trusts the own one. A wrong one could prevent the backup of another photo
        var original = photo.addedBy().equals(profile) ? photo.id() : fullHash;
        try (var batch = start(PhotoCollection.library(profile), false, false, false)) {
            var known = device.read(() -> PhotoContentService.entries(batch.unit(), original));
            if (batch.restoreExisting(known))
                return AddResult.PRESENT;
            var data = contents.fullFile(fullHash);
            var source = contents.source();
            var format = data == null ? null : PhotoFormats.detect(data);
            if (data == null || format == null)
                return AddResult.FAILED;
            if (source == null || !source.canDecode(format))
                return AddResult.UNREADABLE;
            var description = describe(source, format, data, original, fullHash, photo.name(), photo.takenAt());
            byte[] thumbnail = source.createPreview(format, data, PhotoSource.THUMBNAIL_PIXELS);
            return device.modify(() -> {
                var library = batch.unit();
                // it can have been removed from the cache
                if (!device.photoContentStore().contains(fullHash, Kind.FULL))
                    return AddResult.FAILED;
                device.photoContentStore().hold(library.id, fullHash, Kind.FULL);
                device.photoSources().addImported(original);
                library.add(profile, List.of(new Addition(description, thumbnail,
                        PhotoContentService.storage(contents.keepsImported(library)))), false);
                return AddResult.ADDED;
            });
        } catch (MissingLibraryException e) {
            return AddResult.MISSING_LIBRARY;
        } catch (UnreadablePhotoException e) {
            LOG.info("Could not decode a photo: {}", new LoggedError(e));
            return AddResult.UNREADABLE;
        } catch (IOException e) {
            LOG.info("Could not read a photo: {}", new LoggedError(e));
            return AddResult.FAILED;
        }
    }

    /** Keeps the extension. */
    private static String limitName(String name) {
        return name.length() <= PhotoStore.MAX_NAME_LENGTH ? name
                : name.substring(name.length() - PhotoStore.MAX_NAME_LENGTH);
    }
}
