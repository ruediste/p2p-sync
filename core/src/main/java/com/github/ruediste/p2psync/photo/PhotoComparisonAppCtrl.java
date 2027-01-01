package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.photo.JpegReduction.Outcome;
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile;
import com.github.ruediste.p2psync.photo.PhotoSource.Conversion;
import com.github.ruediste.p2psync.photo.PhotoSource.MissingLibraryException;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;
import com.github.ruediste.p2psync.util.AppThreads;
import com.github.ruediste.p2psync.util.Event;

/**
 * Reduces photos chosen by the user with several qualities, so the results can be
 * compared. The photos are processed in the same way as by the backup, but are not added to
 * the library. All files are located in a temporary directory, which is deleted when closing
 * the comparison.
 *
 * <p>
 * A single thread does the work, and ends when nothing is left to do. The state is
 * protected by the monitor of this object.
 */
public final class PhotoComparisonAppCtrl implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PhotoComparisonAppCtrl.class);

    /** Why a photo cannot be compared at all. */
    public enum Problem {
        /** Such as videos. */
        UNSUPPORTED, UNREADABLE,
        /** Something has to be installed first. */
        MISSING_LIBRARY
    }

    /**
     * The result for a quality.
     *
     * @param file  the reduced photo, {@code null} if it remains as it is
     * @param size  what would be stored in bytes, also if the photo is not reduced
     * @param worst the part with the lowest score as it is shown, {@code null} if the photo
     *              is not reduced
     */
    public record Version(Outcome outcome, Path file, long size, PhotoTile worst) {
        public boolean isReduced() {
            return file != null;
        }
    }

    /**
     * @param id          remains the same
     * @param problem     {@code null} if there is none
     * @param library     what has to be installed, {@code null} unless it is missing
     * @param file        what the versions are compared with: the original, or the converted
     *                    one. {@code null} if it has not been read yet, or cannot be compared
     * @param isConverted whether the original has another format
     * @param size        of the file in bytes
     * @param width       in pixels, without applying the orientation. 0 if not known
     * @param orientation as defined by Exif
     * @param versions    those which are completed
     */
    public record ComparedPhoto(int id, String name, Problem problem, String library, Path file, boolean isConverted,
            long size, int width, int height, int orientation, Map<PhotoQuality, Version> versions) {
        private ComparedPhoto withProblem(Problem problem, String library) {
            return new ComparedPhoto(id, name, problem, library, null, false, 0, 0, 0, 1, Map.of());
        }

        private ComparedPhoto withVersion(PhotoQuality quality, Version version) {
            var all = new LinkedHashMap<>(versions);
            all.put(quality, version);
            return new ComparedPhoto(id, name, problem, library, file, isConverted, size, width, height, orientation,
                    Map.copyOf(all));
        }

        public int shownWidth() {
            return PhotoOrientation.isTransposed(orientation) ? height : width;
        }

        public int shownHeight() {
            return PhotoOrientation.isTransposed(orientation) ? width : height;
        }
    }

    /** @param photos how many were completed for the quality. The sizes are those of these photos */
    public record Total(int photos, long original, long reduced) {
        /** In percent. */
        public int saving() {
            return PhotoComparisonAppCtrl.saving(original, reduced);
        }
    }

    /** Triggered on any thread without holding the monitor, whenever something has changed. */
    public final Event<PhotoComparisonAppCtrl> changed = new Event<>();

    private final PhotoSource source;
    private final JpegReduction.Platform platform;
    private final Path directory;
    private final List<ComparedPhoto> photos = new ArrayList<>();
    /** For the photos which have not been read yet, by their ID. */
    private final Map<Integer, PhotoFile> waiting = new LinkedHashMap<>();
    /** {@code null} if none was entered. */
    private PhotoQuality ownTarget;
    private Thread worker;
    private boolean cancelled;
    private boolean closed;

    /**
     * @param source    has to support reducing photos
     * @param directory an empty one, which is deleted by {@link #close()}
     */
    public PhotoComparisonAppCtrl(PhotoSource source, Path directory) {
        this.source = source;
        this.directory = directory;
        platform = source.reduction().orElseThrow(() -> new IllegalArgumentException("Photos cannot be reduced here"));
    }

    /** In percent, 0 if the result is larger. */
    public static int saving(long original, long reduced) {
        return original == 0 ? 0 : (int) Math.max(0, Math.round(100.0 * (original - reduced) / original));
    }

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    /** Those which the photos are reduced with, starting with the best one. */
    public synchronized List<PhotoQuality> qualities() {
        return Stream.concat(PhotoQuality.CHOICES.stream().filter(PhotoQuality::isReduced), Stream.ofNullable(ownTarget))
                .distinct().sorted((a, b) -> b.targetScore() - a.targetScore()).toList();
    }

    public synchronized List<ComparedPhoto> photos() {
        return List.copyOf(photos);
    }

    public synchronized boolean isRunning() {
        return worker != null && !cancelled;
    }

    /** Whether the user has cancelled, so some versions are missing. */
    public synchronized boolean isIncomplete() {
        return worker == null && nextPhoto() != null;
    }

    /** The number of versions which are completed, including those of photos with a problem. */
    public synchronized int completed() {
        var qualities = qualities();
        return photos.stream().mapToInt(photo -> photo.problem != null ? qualities.size()
                : (int) qualities.stream().filter(photo.versions::containsKey).count()).sum();
    }

    /** See {@link #completed()}. */
    public synchronized int count() {
        return photos.size() * qualities().size();
    }

    public synchronized Total total(PhotoQuality quality) {
        int count = 0;
        long original = 0, reduced = 0;
        for (var photo : photos) {
            var version = photo.versions.get(quality);
            if (version == null)
                continue;
            count++;
            original += photo.size;
            reduced += version.size;
        }
        return new Total(count, original, reduced);
    }

    /** What can be used for a {@link BlindTest}. */
    public synchronized List<BlindTest.Pair> pairs() {
        return photos.stream().flatMap(photo -> qualities().stream()
                .filter(quality -> photo.versions.containsKey(quality) && photo.versions.get(quality).isReduced())
                .map(quality -> new BlindTest.Pair(photo.id, quality))).toList();
    }

    // ------------------------------------------------------------------
    // Changes by the user
    // ------------------------------------------------------------------

    public void add(List<? extends PhotoFile> files) {
        synchronized (this) {
            for (var file : files) {
                int id = photos.size();
                photos.add(new ComparedPhoto(id, file.name(), null, null, null, false, 0, 0, 0, 1, Map.of()));
                waiting.put(id, file);
            }
        }
        resume();
    }

    /**
     * The photos are only reduced for the new target, the other results remain.
     *
     * @param target a reduced quality, {@code null} for none
     */
    public void setOwnTarget(PhotoQuality target) {
        if (target != null && !target.isReduced())
            throw new IllegalArgumentException("No target");
        synchronized (this) {
            if (Objects.equals(ownTarget, target))
                return;
            ownTarget = target;
        }
        resume();
    }

    /** Stops after a moment. The versions which are completed remain. */
    public void cancel() {
        synchronized (this) {
            cancelled = true;
            if (worker != null)
                worker.interrupt();
        }
        changed.trigger(this);
    }

    /** Creates the missing versions. */
    public void resume() {
        synchronized (this) {
            if (closed)
                return;
            cancelled = false;
            if (worker == null && nextPhoto() != null)
                worker = AppThreads.start("photo-comparison", this::run);
        }
        changed.trigger(this);
    }

    /** Returns immediately. The files are deleted as soon as they are not used anymore. */
    @Override
    public void close() {
        synchronized (this) {
            if (closed)
                return;
            closed = true;
            cancelled = true;
            if (worker != null) {
                worker.interrupt();
                return;
            }
        }
        deleteFiles();
    }

    private void deleteFiles() {
        try (var files = Files.list(directory)) {
            for (var file : files.toList())
                Files.deleteIfExists(file);
            Files.deleteIfExists(directory);
        } catch (IOException e) {
            LOG.info("Could not delete {}: {}", directory, e.toString());
        }
    }

    // ------------------------------------------------------------------
    // Processing
    // ------------------------------------------------------------------

    private PhotoQuality missingQuality(ComparedPhoto photo) {
        return photo.problem != null ? null
                : qualities().stream().filter(quality -> !photo.versions.containsKey(quality)).findFirst().orElse(null);
    }

    private ComparedPhoto nextPhoto() {
        return photos.stream().filter(photo -> missingQuality(photo) != null).findFirst().orElse(null);
    }

    private synchronized PhotoQuality nextQuality(int id) {
        return cancelled ? null : missingQuality(photos.get(id));
    }

    private void update(ComparedPhoto photo) {
        synchronized (this) {
            photos.set(photo.id, photo);
        }
        changed.trigger(this);
    }

    private void run() {
        while (true) {
            ComparedPhoto photo;
            synchronized (this) {
                // from a cancellation which was followed by resuming
                Thread.interrupted();
                photo = cancelled ? null : nextPhoto();
                if (photo == null) {
                    worker = null;
                    break;
                }
            }
            try {
                process(photo);
            } catch (MissingLibraryException e) {
                update(photo.withProblem(Problem.MISSING_LIBRARY, e.library));
            } catch (UnreadablePhotoException | IOException | RuntimeException e) {
                if (Thread.currentThread().isInterrupted())
                    continue;
                LOG.info("Could not compare {}: {}", photo.name, e.toString());
                update(photo.withProblem(Problem.UNREADABLE, null));
            }
        }
        boolean delete;
        synchronized (this) {
            delete = closed;
        }
        if (delete)
            deleteFiles();
        else
            changed.trigger(this);
    }

    private void process(ComparedPhoto photo) throws UnreadablePhotoException, IOException {
        if (photo.file == null) {
            photo = read(photo);
            if (Thread.currentThread().isInterrupted())
                return;
            synchronized (this) {
                waiting.remove(photo.id);
            }
            update(photo);
            if (photo.problem != null)
                return;
        }
        var data = FilePhotoData.of(photo.file);
        boolean isJpeg = PhotoFormats.detect(data) == PhotoFormat.JPEG;
        try (var reduction = new JpegReduction(data, platform)) {
            for (var quality = nextQuality(photo.id); quality != null; quality = nextQuality(photo.id)) {
                var result = isJpeg ? reduction.reduce(quality) : new JpegReduction.Result(Outcome.NEVER_REDUCED, null, null);
                Path file = null;
                if (result.data() != null) {
                    file = directory.resolve(photo.id + "-" + quality.targetScore() + ".jpg");
                    Files.write(file, result.data());
                }
                // the result of an interrupted search is a failure
                if (Thread.currentThread().isInterrupted())
                    return;
                photo = photo.withVersion(quality, new Version(result.outcome(), file,
                        file == null ? photo.size : result.data().length, file == null ? null
                                : PhotoOrientation.toShown(result.worst(), photo.orientation, photo.width, photo.height)));
                update(photo);
            }
        }
    }

    /** Copies the file, and converts it if the library would do so as well. */
    private ComparedPhoto read(ComparedPhoto photo) throws UnreadablePhotoException, IOException {
        PhotoFile input;
        synchronized (this) {
            input = waiting.get(photo.id);
        }
        var file = directory.resolve(photo.id + "-original");
        try (var in = input.open(); var out = Files.newOutputStream(file)) {
            in.transferTo(out);
        }
        var format = PhotoFormats.detect(FilePhotoData.of(file));
        boolean convert = format == null;
        if (convert) {
            var converted = directory.resolve(photo.id + "-converted");
            try (var out = Files.newOutputStream(converted)) {
                if (source.convert(FilePhotoData.of(file), photo.name, false, out) != Conversion.DONE)
                    return photo.withProblem(Problem.UNSUPPORTED, null);
            }
            Files.delete(file);
            file = converted;
            format = PhotoFormats.detect(FilePhotoData.of(file));
        }
        if (format == null || format.isVideo())
            return photo.withProblem(Problem.UNSUPPORTED, null);
        if (!source.canDecode(format))
            return photo.withProblem(Problem.UNREADABLE, null);
        var data = FilePhotoData.of(file);
        int orientation = 1, width = 0, height = 0;
        // the others are never reduced, so they do not have to be shown
        if (format == PhotoFormat.JPEG) {
            orientation = ExifReader.readJpeg(data).orientation();
            var metadata = source.readMetadata(format, data);
            boolean transposed = PhotoOrientation.isTransposed(orientation);
            width = transposed ? metadata.height() : metadata.width();
            height = transposed ? metadata.width() : metadata.height();
        }
        return new ComparedPhoto(photo.id, photo.name, null, null, file, convert, data.size(), width, height, orientation,
                Map.of());
    }
}
