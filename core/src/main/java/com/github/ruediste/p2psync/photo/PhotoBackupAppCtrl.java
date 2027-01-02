package com.github.ruediste.p2psync.photo;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoGallery.GalleryFile;
import com.github.ruediste.p2psync.photo.PhotoImportService.Batch;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile;
import com.github.ruediste.p2psync.proto.Photo.PhotoFailureProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoScanProto;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.util.AppThreads;
import com.github.ruediste.p2psync.util.Event;
import com.github.ruediste.p2psync.util.LoggedError;

/**
 * Decides when the gallery is scanned and which files are imported, see
 * {@code doc/photos.md}. Only works while somebody has requested it, for example while
 * the app is visible or a sync window is open.
 */
public final class PhotoBackupAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(PhotoBackupAppCtrl.class);
    /** How often all files are compared, and not only the changed ones. */
    private static final long COMPARE_MILLIS = Duration.ofDays(1).toMillis();
    /** Several files often change at the same time. */
    private static final long CHANGE_DELAY_MILLIS = 1000;
    /** How long imported files can wait for the others of the group. */
    private static final long GROUP_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long UPDATE_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** More photos are only reduced while charging, or while the app is open. */
    static final int MAX_REDUCED = 50;
    private static final int STEP = 200;
    private static final int HASH_BYTES = 256 * 1024;

    /** Why the import does not continue. */
    public enum Waiting {
        NOTHING,
        /** Photos have to be passed on first. */
        PASSING_ON,
        /** The storage is almost full. */
        SPACE,
        /** The remaining videos are compressed, or photos reduced, while charging, or while the app is open. */
        CHARGING,
        /** Some files could not be read, tried again by the next scan. */
        UNREADABLE,
        NOT_PERMITTED
    }

    /**
     * The state of the last scan.
     *
     * @param notImported the number of files of the gallery which still have to be
     *                    imported
     */
    public record Status(int notImported, Waiting waiting) {
    }

    /**
     * The photo which is being reduced.
     *
     * @param part how much has been done, from 0 to 1
     */
    public record Reducing(ProfileId profile, String name, double part) {
    }

    private final Device device;
    private final PhotoGallery gallery;
    private final PhotoContentService contents;
    private final PhotoImportService imports;
    private final long changeDelayMillis;
    private final Thread thread;
    private final Consumer<Device> changedListener = ignored -> deviceChanged();
    /** Triggered when the status has changed. */
    public final Event<PhotoBackupAppCtrl> changed = new Event<>();

    // guarded by this
    private boolean stopped;
    private final Set<Object> users = new HashSet<>();
    private boolean requested;
    private boolean working;
    /** Increased whenever the device has changed. */
    private long changes;
    /** The state and the settings of the libraries when they were last examined. */
    private List<?> libraries = List.of();
    private final Map<ProfileId, Status> statuses = new HashMap<>();
    private Reducing reducing;

    public PhotoBackupAppCtrl(Device device, PhotoGallery gallery) {
        this(device, gallery, CHANGE_DELAY_MILLIS);
    }

    PhotoBackupAppCtrl(Device device, PhotoGallery gallery, long changeDelayMillis) {
        this.device = device;
        this.gallery = gallery;
        this.changeDelayMillis = changeDelayMillis;
        contents = device.photoContents;
        imports = new PhotoImportService(device, contents);
        thread = AppThreads.unstarted("photo backup", this::run);
    }

    public void start() {
        libraries = readLibraries();
        device.changed.addListener(changedListener);
        thread.start();
    }

    /** What has not been completed is continued after the next start. */
    public void stop() {
        device.changed.removeListener(changedListener);
        synchronized (this) {
            stopped = true;
            notifyAll();
        }
        try {
            thread.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // Events
    // ------------------------------------------------------------------

    /**
     * Lets the backup run until {@link #release} is called with the same user, and starts a
     * scan.
     */
    public synchronized void request(Object user) {
        users.add(user);
        scan();
    }

    public synchronized void release(Object user) {
        users.remove(user);
        notifyAll();
    }

    /** Has to be called when the gallery could have changed. */
    public synchronized void scan() {
        requested = true;
        notifyAll();
    }

    private synchronized void wake() {
        changes++;
        notifyAll();
    }

    private List<?> readLibraries() {
        return device.read(() -> device.localProfiles().stream().map(local -> {
            var unit = device.findLibrary(local.id());
            return unit == null || !unit.canRecord() ? List.of()
                    : List.of(unit.participantId, unit.keep(), device.photoSources().settings(unit.id));
        }).toList());
    }

    private void deviceChanged() {
        if (device.haltedBy() == null && !device.isClosed()) {
            var current = readLibraries();
            synchronized (this) {
                // for example, a library has been joined, or the user has selected other albums
                if (!current.equals(libraries)) {
                    libraries = current;
                    requested = true;
                }
            }
        }
        wake();
    }

    /**
     * Whether files are being examined or imported. Not while waiting for other devices,
     * as nothing has to be done on this one.
     */
    public synchronized boolean isWorking() {
        return !stopped && !users.isEmpty() && (requested || working);
    }

    /** {@code null} if there is no backup, or before the first scan. */
    public synchronized Status status(ProfileId profile) {
        return statuses.get(profile);
    }

    /** {@code null} if no photo is being reduced. Changes often, without triggering {@link #changed}. */
    public synchronized Reducing reducing(ProfileId profile) {
        return reducing != null && reducing.profile.equals(profile) ? reducing : null;
    }

    private synchronized void setReducing(Reducing reducing) {
        this.reducing = reducing;
    }

    private void setStatus(ProfileId profile, Status status) {
        synchronized (this) {
            var previous = status == null ? statuses.remove(profile) : statuses.put(profile, status);
            if (java.util.Objects.equals(previous, status))
                return;
        }
        changed.trigger(this);
    }

    // ------------------------------------------------------------------
    // Thread
    // ------------------------------------------------------------------

    private void run() {
        while (awaitRequest()) {
            try {
                for (var profile : device.read(() -> device.localProfiles().stream().map(local -> local.id()).toList()))
                    scan(profile);
            } catch (RuntimeException | OutOfMemoryError e) {
                if (device.haltedBy() != null || device.isClosed())
                    return;
                LOG.warn("The backup of the photos failed", e);
            } finally {
                synchronized (this) {
                    working = false;
                }
            }
        }
    }

    private synchronized boolean awaitRequest() {
        try {
            while (!stopped && (users.isEmpty() || !requested))
                wait();
            if (!stopped && changeDelayMillis > 0)
                wait(changeDelayMillis);
        } catch (InterruptedException e) {
            return false;
        }
        working = true;
        requested = false;
        return !stopped;
    }

    /** Whether the current scan continues. Otherwise, the next one does. */
    private synchronized boolean mayContinue() {
        return !stopped && !users.isEmpty() && !requested;
    }

    private synchronized boolean isActive() {
        return !stopped && !users.isEmpty();
    }

    private void checkActive() throws IOException {
        if (!isActive())
            throw new IOException("The backup has been interrupted");
    }

    /** Reading a long video ends when the backup has to stop. */
    private PhotoFile interruptible(PhotoFile file) {
        return new PhotoFile() {
            @Override
            public String name() {
                return file.name();
            }

            @Override
            public long size() {
                return file.size();
            }

            @Override
            public long modifiedAt() {
                return file.modifiedAt();
            }

            @Override
            public InputStream open() throws IOException {
                return new FilterInputStream(file.open()) {
                    @Override
                    public int read(byte[] target, int offset, int length) throws IOException {
                        checkActive();
                        return super.read(target, offset, length);
                    }
                };
            }
        };
    }

    /** Waits until something has changed on the device. */
    private synchronized void awaitChange(long seen) throws InterruptedException {
        working = false;
        while (changes == seen && mayContinue())
            wait();
        working = true;
    }

    private synchronized long changes() {
        return changes;
    }

    private void scan(ProfileId profile) {
        var unit = device.read(() -> {
            var library = device.findLibrary(profile);
            return library != null && library.canRecord() && device.photoSources().settings(library.id).backup()
                    ? library
                    : null;
        });
        if (unit == null) {
            setStatus(profile, null);
            return;
        }
        if (!gallery.isPermitted()) {
            var previous = status(profile);
            setStatus(profile, new Status(previous == null ? 0 : previous.notImported, Waiting.NOT_PERMITTED));
            return;
        }
        try {
            new Scan(profile, unit).run();
        } catch (IOException e) {
            LOG.info("The gallery cannot be read: {}", new LoggedError(e));
            setStatus(profile, new Status(0, Waiting.UNREADABLE));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Examines and imports the files of the gallery once. */
    private final class Scan {
        final ProfileId profile;
        final PhotoSyncUnit unit;
        final Set<String> albums;
        final String platform = gallery.platform();
        final String version = gallery.version();
        /** The files changed afterwards are examined by the next scan. */
        final long generation = gallery.generation();
        Waiting waiting = Waiting.NOTHING;
        /** The files which have to be tried again. */
        int postponed;

        Scan(ProfileId profile, PhotoSyncUnit unit) {
            this.profile = profile;
            this.unit = unit;
            albums = device.read(() -> device.photoSources().settings(unit.id).albums());
        }

        /** Everything has to be compared again if it has changed. */
        private String conditions() {
            return device.read(() -> String.join("|", version, platform, String.join(",", new TreeSet<>(albums)),
                    unit.participantId.toString(), unit.keep().toString(),
                    String.valueOf(device.photoSources().settings(unit.id).oneOtherDevice())));
        }

        void run() throws IOException, InterruptedException {
            forgetOtherVersion();
            String conditions = conditions();
            var previous = device.read(() -> device.photoSources().scan(unit.id));
            boolean complete = previous == null || !previous.getConditions().equals(conditions)
                    || Math.abs(contents.now() - previous.getComparedAt()) > COMPARE_MILLIS;
            var files = gallery.files(albums, complete ? 0 : previous.getGeneration());
            var remaining = unknown(files);
            boolean finished = importFiles(remaining);
            if (!finished || !mayContinue() || postponed > 0)
                return;
            long comparedAt = complete ? contents.now() : previous.getComparedAt();
            device.modifySilently(() -> {
                device.photoSources().setScan(unit.id, PhotoScanProto.newBuilder().setGeneration(generation)
                        .setConditions(conditions).setComparedAt(comparedAt).build());
                return null;
            });
            if (complete)
                forgetRemoved(files);
        }

        /** The hashes are not valid anymore if the ids have changed. */
        private void forgetOtherVersion() {
            var previous = device.read(() -> device.photoSources().scan(unit.id));
            if (previous != null && !previous.getConditions().startsWith(version + "|"))
                retainFiles(Set.of());
        }

        private void retainFiles(Set<Long> ids) {
            Long position = null;
            do {
                var after = position;
                position = device.modifySilently(() -> device.photoSources().retainFiles(ids::contains, after, STEP));
            } while (position != null);
        }

        private void forgetRemoved(List<GalleryFile> files) throws IOException {
            var allAlbums = device.read(() -> {
                var result = new HashSet<String>();
                device.localProfiles().forEach(local -> result
                        .addAll(device.photoSources().settings(PhotoSyncUnit.libraryId(local.id())).albums()));
                return result;
            });
            var ids = new HashSet<Long>();
            gallery.files(allAlbums, 0).forEach(file -> ids.add(file.id()));
            retainFiles(ids);
            var hashes = new HashSet<PhotoHash>();
            for (int i = 0; i < files.size(); i += STEP) {
                var part = files.subList(i, Math.min(files.size(), i + STEP));
                device.read(() -> {
                    part.forEach(file -> hashes.add(device.photoSources().hash(file.id(), file.generation())));
                    return null;
                });
            }
            device.modify(() -> device.photoSources().retainFailures(unit.id, hashes::contains));
        }

        /** The files which could have to be imported. */
        private List<GalleryFile> unknown(List<GalleryFile> files) {
            var result = new ArrayList<GalleryFile>();
            for (int i = 0; i < files.size(); i += STEP) {
                var part = files.subList(i, Math.min(files.size(), i + STEP));
                result.addAll(device.read(() -> part.stream().filter(file -> {
                    var hash = device.photoSources().hash(file.id(), file.generation());
                    return hash == null || isNeeded(hash);
                }).toList()));
            }
            return result;
        }

        private boolean isNeeded(PhotoHash hash) {
            var failure = device.photoSources().failure(unit.id, hash);
            return (failure == null || !failure.getPlatform().equals(platform)) && contents.needsImport(unit, hash);
        }

        private void updateStatus(int remaining) {
            setStatus(profile, new Status(remaining + postponed, waiting));
        }

        /** Returns whether all files have been examined. */
        private boolean importFiles(List<GalleryFile> files) throws InterruptedException {
            boolean unlimited = contents.windowLimit.isUnlimited();
            try (var batch = imports.start(PhotoCollection.library(profile), true, unlimited,
                    unlimited || files.size() <= MAX_REDUCED)) {
                long groupStart = System.nanoTime();
                long lastUpdate = groupStart - UPDATE_NANOS;
                var hashes = new HashSet<PhotoHash>();
                for (int i = 0; i < files.size(); i++) {
                    if (System.nanoTime() - lastUpdate >= UPDATE_NANOS) {
                        updateStatus(files.size() - i);
                        lastUpdate = System.nanoTime();
                    }
                    if (batch.isEmpty())
                        groupStart = System.nanoTime();
                    else if (System.nanoTime() - groupStart > GROUP_NANOS)
                        batch.flush();
                    if (!importFile(files.get(i), batch, hashes, files.size() - i)) {
                        batch.flush();
                        updateStatus(files.size() - i);
                        return false;
                    }
                }
                batch.flush();
            }
            updateStatus(0);
            return true;
        }

        /** Returns whether to continue with the next file. */
        private boolean importFile(GalleryFile file, Batch batch, Set<PhotoHash> hashes, int remaining)
                throws InterruptedException {
            if (!mayContinue())
                return false;
            var hash = device.read(() -> device.photoSources().hash(file.id(), file.generation()));
            if (hash == null) {
                hash = hash(file.file());
                if (!mayContinue())
                    return false;
                if (hash == null) {
                    postponed++;
                    waiting = Waiting.UNREADABLE;
                    return true;
                }
                var known = hash;
                device.modifySilently(() -> {
                    device.photoSources().setHash(file.id(), file.generation(), known);
                    return null;
                });
            }
            var fileHash = hash;
            // the same photo can be in several albums
            if (!device.read(() -> isNeeded(fileHash)) || !hashes.add(fileHash))
                return true;
            if (file.duplicateRaw()) {
                setFailure(fileHash, file, false);
                return true;
            }
            for (long seen = changes(); !batch.fits(file.file().size()); seen = changes()) {
                if (!batch.isEmpty()) {
                    batch.flush();
                    continue;
                }
                waiting = Waiting.PASSING_ON;
                updateStatus(remaining);
                awaitChange(seen);
                if (!mayContinue())
                    return false;
            }
            if (waiting == Waiting.PASSING_ON) {
                waiting = Waiting.NOTHING;
                updateStatus(remaining);
            }
            AddResult result;
            try {
                result = batch.add(interruptible(file.file()), new PhotoReducer.Observer() {
                    @Override
                    public void progress(double part) {
                        setReducing(new Reducing(profile, file.file().name(), part));
                    }

                    @Override
                    public boolean isCancelled() {
                        return !isActive();
                    }
                });
            } finally {
                setReducing(null);
            }
            // the same file is tried again by the next scan
            if (result == AddResult.FAILED && !isActive())
                return false;
            return handle(result, fileHash, file);
        }

        private boolean handle(AddResult result, PhotoHash hash, GalleryFile file) {
            switch (result) {
                case ADDED, PRESENT -> device.modifySilently(() -> {
                    device.photoSources().removeFailure(unit.id, hash);
                    return null;
                });
                case UNSUPPORTED -> setFailure(hash, file, false);
                case UNREADABLE -> setFailure(hash, file, true);
                // only happens on computers, which have no gallery
                case FAILED, MISSING_LIBRARY -> {
                    postponed++;
                    waiting = Waiting.UNREADABLE;
                }
                case POSTPONED -> {
                    postponed++;
                    waiting = Waiting.CHARGING;
                }
                case NO_SPACE -> {
                    waiting = Waiting.SPACE;
                    return false;
                }
            }
            return true;
        }

        private void setFailure(PhotoHash hash, GalleryFile file, boolean damaged) {
            device.modify(() -> device.photoSources().setFailure(unit.id, hash, PhotoFailureProto.newBuilder()
                    .setName(file.file().name()).setDamaged(damaged).setPlatform(platform).build()));
        }

        /** {@code null} if the file cannot be read, or the backup has to stop. */
        private PhotoHash hash(PhotoFile file) {
            try (InputStream in = file.open()) {
                return PhotoHash.of(in, () -> !mayContinue());
            } catch (IOException | SecurityException e) {
                LOG.info("Could not read a file of the gallery: {}", new LoggedError(e));
                return null;
            }
        }
    }
}
