package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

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

/** Copies files into the library, and converts them if necessary. */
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
     * Starts adding files to a library.
     *
     * @param backup      whether photos which have been deleted are ignored. Otherwise, they
     *                    are restored
     * @param mayCompress see {@link PhotoSource#convert}
     */
    Batch start(ProfileId profile, boolean backup, boolean mayCompress) {
        return new Batch(profile, backup, mayCompress);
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
        private final ProfileId profile;
        private final boolean backup;
        private final boolean mayCompress;
        private final List<Prepared> prepared = new ArrayList<>();
        private long preparedBytes;
        /** What has to be installed for the files which could not be added. */
        final Set<String> missingLibraries = new TreeSet<>();
        private final Set<PhotoHash> added = new HashSet<>();

        private Batch(ProfileId profile, boolean backup, boolean mayCompress) {
            this.profile = profile;
            this.backup = backup;
            this.mayCompress = mayCompress;
        }

        private PhotoSyncUnit unit() {
            var unit = device.findLibrary(profile);
            if (unit == null || !unit.canRecord())
                throw new IllegalStateException("The photo library is not available");
            return unit;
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

        /** The file is only stored after the group is complete, or {@link #flush()}. */
        AddResult add(PhotoFile file) {
            if (!contents.hasSpaceFor(file.size()))
                return AddResult.NO_SPACE;
            var writers = new ArrayList<Writer>();
            try {
                var original = start(writers, file.size());
                copy(file, original);
                var hash = original.hash();
                if (!added.add(hash))
                    return AddResult.PRESENT;
                var known = device.read(() -> backup && !contents.needsImport(unit(), hash) ? null
                        : PhotoContentService.entries(unit(), hash));
                if (known == null || !backup && restoreExisting(known))
                    return AddResult.PRESENT;
                var result = prepare(file, original, hash, known, writers);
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
                LOG.info("Could not decode {}: {}", file.name(), e.getMessage());
                return AddResult.UNREADABLE;
            } catch (IOException | SecurityException e) {
                LOG.info("Could not read {}: {}", file.name(), e.toString());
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

        private void copy(PhotoFile file, Writer writer) throws IOException {
            try (InputStream in = file.open()) {
                for (byte[] data = in.readNBytes(COPY_BYTES); data.length > 0; data = in.readNBytes(COPY_BYTES)) {
                    if (writer.size() + data.length > file.size() && !contents.hasSpaceFor(data.length))
                        throw new NoSpaceException();
                    writer.write(data);
                }
            }
        }

        private AddResult prepare(PhotoFile file, Writer original, PhotoHash hash, List<PhotoEntryProto> known,
                List<Writer> writers) throws UnreadablePhotoException, IOException {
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
            // the source can keep a copy while the same one is used
            var data = full.data();
            var metadata = source.readMetadata(format, data);
            byte[] thumbnail = source.createPreview(format, data, PhotoSource.THUMBNAIL_PIXELS);
            var photo = PhotoProto.newBuilder().setOriginalHash(hash.toProto()).setFullHash(fullHash.toProto())
                    .setFullSize(full.size()).setFormat(format.toProto()).setName(limitName(file.name()))
                    .setTakenAt(metadata.takenAt() == null ? file.modifiedAt() : metadata.takenAt())
                    .setWidth(metadata.width()).setHeight(metadata.height()).setDuration(metadata.duration());
            if (metadata.utcOffsetMinutes() != null)
                photo.setUtcOffsetMinutes(metadata.utcOffsetMinutes());
            prepared.add(new Prepared(full, fullHash, photo.build(), thumbnail));
            return AddResult.ADDED;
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
                    target.write(java.util.Arrays.copyOfRange(bytes, offset, offset + length));
                }
            });
        }

        /** Whether the photo does not have to be stored on this device. */
        private boolean restoreExisting(List<PhotoEntryProto> known) {
            var stored = device.read(() -> known.stream().map(PhotoEntry::of)
                    .filter(entry -> device.photoContentStore().isHeld(unit().id, entry.fullHash(), Kind.FULL)
                            || unit().isBackedUp(entry)
                            || !contents.needsImport(unit(), entry.id()) && entry.deletedAt() == null)
                    .toList());
            if (stored.isEmpty())
                return false;
            var deleted = stored.stream().filter(entry -> entry.deletedAt() != null).map(PhotoEntry::id).toList();
            if (!deleted.isEmpty())
                device.modify(() -> unit().restore(deleted));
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
                unit.add(prepared.stream().map(photo -> new Addition(photo.photo, photo.thumbnail, storage)).toList(),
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
            if (device.blockedBy() == null && !device.isClosed())
                writers.forEach(Writer::discard);
        }
    }

    /** Keeps the extension. */
    private static String limitName(String name) {
        return name.length() <= PhotoStore.MAX_NAME_LENGTH ? name
                : name.substring(name.length() - PhotoStore.MAX_NAME_LENGTH);
    }
}
