package com.github.ruediste.p2psync.photo;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Key;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Addition;
import com.github.ruediste.p2psync.proto.Photo.PhotoEntryProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoIncomingContentProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoStorageProto;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.util.LoggedError;

/**
 * Keeps the {@link PhotoContentStore} and the state of the libraries consistent, and
 * decides which full files are needed and which can be removed. See
 * {@code doc/photos.md}. None of the methods may be called while holding the device lock.
 */
public final class PhotoContentService {
    private static final Logger LOG = LoggerFactory.getLogger(PhotoContentService.class);
    /** How many contents are examined while holding the device lock. */
    private static final int STEP = 200;
    private static final long MIN_RESERVE_BYTES = 1_000_000_000;
    /** The part of the storage which has to remain free, if this is more. */
    private static final double RESERVE_PART = 0.05;
    /** The part of the disk which additionally remains free when retrieving photos of albums. */
    private static final double ALBUM_RESERVE_PART = 0.1;

    /** How much is transferred during a sync window. */
    public final PhotoWindowLimit windowLimit = new PhotoWindowLimit();
    private final Device device;
    private volatile PhotoSource source;
    private Clock clock = Clock.systemUTC();
    private volatile long maxWaitingBytes = 100_000_000;
    private LongSupplier usableBytes;
    private LongSupplier totalBytes;

    public PhotoContentService(Device device) {
        this.device = device;
        usableBytes = () -> device.databaseFile().toFile().getUsableSpace();
        totalBytes = () -> device.databaseFile().toFile().getTotalSpace();
    }

    /** Has to be called before using photos. Without, no previews are created. */
    public void setSource(PhotoSource source) {
        this.source = source;
    }

    /** {@code null} if there is none. */
    public PhotoSource source() {
        return source;
    }

    /** Simulates a disk. */
    void setDisk(LongSupplier usableBytes, LongSupplier totalBytes) {
        this.usableBytes = usableBytes;
        this.totalBytes = totalBytes;
    }

    /** How much waits on this device for being passed on. */
    long maxWaitingBytes() {
        return maxWaitingBytes;
    }

    /** Allows tests with less data. */
    void setMaxWaitingBytes(long bytes) {
        maxWaitingBytes = bytes;
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    long now() {
        return clock.millis();
    }

    private PhotoContentStore store() {
        return device.photoContentStore();
    }

    // ------------------------------------------------------------------
    // Space
    // ------------------------------------------------------------------

    /**
     * Whether content of this size can be stored. A full disk would block the entire
     * device, so a part of it always remains free.
     */
    boolean hasSpaceFor(long bytes) {
        long required = bytes + reserve();
        long usable = usableBytes.getAsLong();
        // determining the unused space takes longer
        return usable >= required || usable + device.unusedDatabaseBytes() >= required;
    }

    /**
     * Whether a full file of another device can be stored. An album stops earlier, so other
     * members cannot use the space needed for the library.
     */
    boolean hasSpaceFor(PhotoSyncUnit unit, long bytes) {
        return hasSpaceFor(unit.isLibrary() ? bytes
                : bytes + (long) (totalBytes.getAsLong() * ALBUM_RESERVE_PART));
    }

    private long reserve() {
        return Math.max(MIN_RESERVE_BYTES, (long) (totalBytes.getAsLong() * RESERVE_PART));
    }

    /** How much can be stored, see {@link #hasSpaceFor}. */
    public long availableBytes() {
        return Math.max(0, usableBytes.getAsLong() + device.unusedDatabaseBytes() - reserve());
    }

    /** Changes the size of the cache on this device. */
    public void setCacheBytes(long bytes) {
        device.modify(() -> {
            device.photoSources().setCacheBytes(bytes);
            store().setCacheLimit(bytes);
        });
    }

    public long cacheBytes() {
        return device.read(() -> device.photoSources().cacheBytes());
    }

    /** Tells the other devices whether this one accepts further full files. */
    void setNoSpace(PhotoSyncUnit unit, boolean noSpace) {
        Predicate<PhotoSyncUnit> isNeeded = current -> isCurrent(current) && current.canRecord()
                && current.holdings.hasNoSpace(current.participantId) != noSpace;
        if (device.read(() -> isNeeded.test(unit)))
            device.modify(() -> {
                if (isNeeded.test(unit))
                    unit.setDevice(unit.keep(), noSpace);
            });
    }

    // ------------------------------------------------------------------
    // Writing content
    // ------------------------------------------------------------------

    /**
     * Writes incoming content while calculating its hash. If it is not completed, it has to
     * be discarded or continued later.
     */
    final class Writer {
        final long id;
        private final MessageDigest digest = DataPart.newDigest();
        private long size;

        private Writer(long id) {
            this.id = id;
        }

        long size() {
            return size;
        }

        /** Can be of any size. */
        void write(byte[] data) {
            for (int offset = 0; offset < data.length; offset += PhotoContentStore.MAX_WRITE_BYTES) {
                byte[] part = offset == 0 && data.length <= PhotoContentStore.MAX_WRITE_BYTES ? data
                        : java.util.Arrays.copyOfRange(data, offset,
                                Math.min(data.length, offset + PhotoContentStore.MAX_WRITE_BYTES));
                device.modifySilently(() -> {
                    store().append(id, part);
                    return null;
                });
                digest.update(part);
                size += part.length;
            }
        }

        /** The hash of everything written. Nothing can be written afterwards. */
        PhotoHash hash() {
            return PhotoHash.fromBytes(digest.digest());
        }

        void discard() {
            device.modifySilently(() -> {
                store().discardIncoming(id);
                return null;
            });
        }

        PhotoData data() {
            return new PhotoData() {
                @Override
                public long size() {
                    return size;
                }

                @Override
                public byte[] read(long offset, int length) {
                    return device.read(() -> store().readIncoming(id, offset, limit(length)));
                }
            };
        }
    }

    private static int limit(int length) {
        return Math.min(length, PhotoContentStore.MAX_WRITE_BYTES);
    }

    /** Starts importing a file. */
    Writer startImport(PhotoSyncUnit unit, long expectedSize) {
        return new Writer(device.modifySilently(() -> store().startIncoming(PhotoIncomingContentProto.newBuilder()
                .setUnitId(unit.id.toProto()).setKind(Kind.FULL.toProto()).setSize(expectedSize).build())));
    }

    /**
     * Starts retrieving a full file, or continues after an interruption.
     *
     * @param progress called regularly while reading what has been received before
     */
    Writer startRetrieval(PhotoSyncUnit unit, PhotoHash fullHash, long size, Runnable progress) {
        var description = PhotoIncomingContentProto.newBuilder().setUnitId(unit.id.toProto())
                .setKind(Kind.FULL.toProto()).setSha256(fullHash.toProto()).setSize(size).build();
        Long existing = device.read(() -> findIncoming(unit, fullHash));
        if (existing != null && !device.read(() -> store().incoming(existing)).equals(description))
            // the expected size was wrong
            new Writer(existing).discard();
        else if (existing != null) {
            var writer = new Writer(existing);
            while (true) {
                byte[] data = device.read(() -> store().readIncoming(existing, writer.size,
                        PhotoContentStore.MAX_WRITE_BYTES));
                if (data.length == 0)
                    return writer;
                writer.digest.update(data);
                writer.size += data.length;
                progress.run();
            }
        }
        return new Writer(device.modifySilently(() -> store().startIncoming(description)));
    }

    private Long findIncoming(PhotoSyncUnit unit, PhotoHash fullHash) {
        for (Long id = store().nextIncoming(null); id != null; id = store().nextIncoming(id)) {
            var incoming = store().incoming(id);
            if (incoming.getSha256().equals(fullHash.toProto()) && incoming.getUnitId().equals(unit.id.toProto()))
                return id;
        }
        return null;
    }

    /** The number of bytes retrieved before the last interruption. */
    long retrievedBytes(PhotoSyncUnit unit, PhotoHash fullHash) {
        return device.read(() -> {
            Long id = findIncoming(unit, fullHash);
            return id == null ? 0 : store().incomingSize(id);
        });
    }

    /**
     * Makes a retrieved full file available after verifying it. The others are told by
     * {@link #recordHoldings}.
     *
     * @return false if the hash is wrong. The data is discarded
     */
    boolean completeRetrieval(PhotoSyncUnit unit, PhotoHash fullHash, Writer writer) {
        boolean valid = writer.hash().equals(fullHash);
        device.modifySilently(() -> {
            // it can have been purged, or the library removed, in the meantime
            if (valid && isCurrent(unit) && unit.canRecord() && unit.photos.isUsed(fullHash))
                store().completeIncoming(writer.id, fullHash, unit.id, now());
            else
                store().discardIncoming(writer.id);
            return null;
        });
        return valid;
    }

    /** Adds a display preview to the cache. */
    /**
     * Adds a full file retrieved for viewing to the cache. Unlike those which this device
     * should store, it is started using {@link #startImport}.
     */
    void completeViewed(PhotoSyncUnit unit, PhotoHash fullHash, Writer writer) {
        device.modifySilently(() -> {
            if (isCurrent(unit) && unit.photos.isUsed(fullHash))
                store().completeIncoming(writer.id, fullHash, null, now());
            else
                store().discardIncoming(writer.id);
            return null;
        });
    }

    private void cachePreview(PhotoHash fullHash, byte[] preview, long lastUse) {
        device.modifySilently(() -> {
            long id = store().startIncoming(PhotoIncomingContentProto.newBuilder().setKind(Kind.DISPLAY.toProto())
                    .setSize(preview.length).build());
            for (int offset = 0; offset < preview.length; offset += PhotoContentStore.MAX_WRITE_BYTES)
                store().append(id, java.util.Arrays.copyOfRange(preview, offset,
                        Math.min(preview.length, offset + PhotoContentStore.MAX_WRITE_BYTES)));
            store().completeIncoming(id, fullHash, null, lastUse);
            return null;
        });
    }

    // ------------------------------------------------------------------
    // Reading content
    // ------------------------------------------------------------------

    /** The full file of a photo, {@code null} if this device does not have it. */
    public PhotoData fullFile(PhotoHash fullHash) {
        return data(fullHash, Kind.FULL);
    }

    PhotoData data(PhotoHash fullHash, Kind kind) {
        Long size = device.read(() -> store().contains(fullHash, kind) ? store().size(fullHash, kind) : null);
        return size == null ? null : new PhotoData() {
            @Override
            public long size() {
                return size;
            }

            @Override
            public byte[] read(long offset, int length) {
                return device.read(() -> store().read(fullHash, kind, offset, limit(length)));
            }
        };
    }

    /**
     * The display preview of a photo, from the cache or created from the full file.
     *
     * @param lastUse see {@link PhotoContentStore#completeIncoming}, {@code null} for now
     * @return a JPEG file, {@code null} if this device cannot supply it
     */
    byte[] displayPreview(PhotoFormat format, PhotoHash fullHash, Long lastUse) {
        byte[] cached = device.read(() -> store().contains(fullHash, Kind.DISPLAY)
                ? store().read(fullHash, Kind.DISPLAY, 0, Integer.MAX_VALUE)
                : null);
        if (cached != null) {
            long now = now();
            if (lastUse == null && device.read(() -> store().needsUse(fullHash, Kind.DISPLAY, now)))
                device.modifySilently(() -> {
                    store().use(fullHash, Kind.DISPLAY, now);
                    return null;
                });
            return cached;
        }
        var full = fullFile(fullHash);
        var current = source;
        if (full == null || current == null || !current.canDecode(format))
            return null;
        byte[] preview;
        try {
            preview = current.createPreview(format, full, PhotoSource.DISPLAY_PIXELS);
        } catch (UnreadablePhotoException | OutOfMemoryError e) {
            LOG.info("Could not create a preview: {}", new LoggedError(e));
            return null;
        } catch (RuntimeException e) {
            if (fullFile(fullHash) != null)
                throw e;
            return null; // removed in the meantime
        }
        if (hasSpaceFor(preview.length))
            cachePreview(fullHash, preview, lastUse == null ? now() : lastUse);
        return preview;
    }

    /** Stores a display preview received from another device. */
    void addDisplayPreview(PhotoHash fullHash, byte[] preview) {
        if (hasSpaceFor(preview.length))
            cachePreview(fullHash, preview, now());
    }

    // ------------------------------------------------------------------
    // Holdings
    // ------------------------------------------------------------------

    private boolean isCurrent(PhotoSyncUnit unit) {
        return device.findAnyUnit(unit.id) == unit;
    }

    /**
     * Nothing is changed while there are operations which have not been merged. While the unit
     * is paused, it is not known what the other devices have.
     */
    private boolean canCompare(PhotoSyncUnit unit) {
        return isCurrent(unit) && unit.canRecord() && !unit.canMerge() && !unit.isPaused();
    }

    /** Whether this device stores the full file of a photo permanently. */
    boolean keeps(PhotoSyncUnit unit, PhotoEntryProto entry) {
        return switch (unit.keep()) {
            case ALL -> true;
            case IMPORTED -> device.photoSources()
                    .isImported(PhotoHash.fromProto(entry.getPhoto().getOriginalHash()));
            case NONE -> false;
        };
    }

    private boolean keeps(PhotoSyncUnit unit, PhotoHash fullHash) {
        return unit.photos.entriesOf(fullHash).stream().anyMatch(entry -> keeps(unit, entry));
    }

    private static PhotoHash fullHash(PhotoEntryProto entry) {
        return PhotoHash.fromProto(entry.getPhoto().getFullHash());
    }

    private enum Action {
        NONE,
        /** Record that this device keeps the full file. */
        KEEP,
        /** Record that this device passes on the full file. */
        PASS_ON,
        /** Others have the full file: record that this device does not have it anymore. */
        REMOVE,
        /** Nobody needs the full file. */
        DISCARD,
        /** Nobody has the full file of the entry: replace it by the one of this device. */
        REPLACE
    }

    /** What has to be done with a full file held by the unit. */
    private Action action(PhotoSyncUnit unit, PhotoHash fullHash) {
        var entries = unit.photos.entriesOf(fullHash);
        if (entries.isEmpty())
            return unit.photos.isRemovalPending(fullHash) ? Action.NONE : Action.DISCARD;
        if (entries.stream().noneMatch(entry -> fullHash(entry).equals(fullHash))) {
            // another device has added the same photo with another full file before
            if (entries.stream().allMatch(entry -> store().isHeld(unit.id, fullHash(entry), Kind.FULL)
                    || isKeptByOthers(unit, fullHash(entry))))
                return Action.REMOVE;
            if (entries.stream().anyMatch(entry -> canReplace(unit, entry)))
                return Action.REPLACE;
        }
        boolean keep = keeps(unit, fullHash);
        if (!keep && isKeptByOthers(unit, fullHash))
            return Action.REMOVE;
        var holding = unit.holdings.get(fullHash, unit.participantId);
        if (holding != null && holding.getKeep() == keep)
            return Action.NONE;
        return keep ? Action.KEEP : Action.PASS_ON;
    }

    /** Whether nobody has the full file, and a profile of this device can replace it. */
    private static boolean canReplace(PhotoSyncUnit unit, PhotoEntryProto entry) {
        var addedBy = ProfileId.fromProto(entry.getAddedBy());
        return unit.holdings.holders(fullHash(entry), false).isEmpty()
                && (unit.isLibrary() || unit.canWrite(addedBy) && unit.participatingProfiles().contains(addedBy));
    }

    /**
     * Whether photos are passed on as soon as a single other device keeps them. Decided by
     * the libraries, also for the albums.
     */
    boolean isOneOtherDevice(PhotoSyncUnit unit) {
        return unit.isLibrary() ? device.photoSources().settings(unit.id).oneOtherDevice()
                : unit.participatingProfiles().stream().allMatch(profile -> device.photoSources()
                        .settings(PhotoSyncUnit.libraryId(profile)).oneOtherDevice());
    }

    /** How many other devices have to keep a photo until this one can remove it. */
    private int requiredOthers(PhotoSyncUnit unit) {
        return unit.keep() == PhotoKeep.NONE && isOneOtherDevice(unit) ? 1 : PhotoHoldingStore.REQUIRED_COPIES;
    }

    private boolean isKeptByOthers(PhotoSyncUnit unit, PhotoHash fullHash) {
        var others = unit.holdings.holders(fullHash, true).stream().filter(other -> !other.equals(unit.participantId))
                .toList();
        int required = requiredOthers(unit);
        return unit.photos.entriesOf(fullHash).stream().allMatch(entry -> others.stream()
                .filter(other -> unit.isCounted(entry, other)).count() >= required);
    }

    // ------------------------------------------------------------------
    // Importing
    // ------------------------------------------------------------------

    /**
     * The size of the full files waiting for being passed on. The device lock has to be
     * held.
     *
     * @param max stops counting when this is exceeded
     */
    long waitingBytes(PhotoSyncUnit unit, long max) {
        long result = 0;
        for (var keys = store().held(unit.id, null, STEP); !keys.isEmpty(); keys = store().held(unit.id,
                keys.get(keys.size() - 1), STEP)) {
            for (var key : keys) {
                if (key.kind() == Kind.FULL && !keeps(unit, key.fullHash()))
                    result += store().size(key.fullHash(), Kind.FULL);
                if (result > max)
                    return result;
            }
        }
        return result;
    }

    /** The photos with this original, or using this full file. */
    static List<PhotoEntryProto> entries(PhotoSyncUnit unit, PhotoHash hash) {
        var original = unit.photos.entry(hash);
        return original == null ? unit.photos.entriesOf(hash) : List.of(original);
    }

    /**
     * Whether a file of the gallery has to be backed up: it is neither known, nor stored on
     * this device, nor by enough others. Deleted photos are not backed up again. The
     * device lock has to be held.
     */
    boolean needsImport(PhotoSyncUnit unit, PhotoHash hash) {
        if (unit.photos.isPurged(hash))
            return false;
        var entries = entries(unit, hash);
        return entries.isEmpty() || entries.stream().anyMatch(entry -> !entry.hasDeletion()
                && PhotoStore.fullHashes(entry).stream().noneMatch(full -> store().isHeld(unit.id, full, Kind.FULL))
                && !isKeptByOthers(unit, fullHash(entry)));
    }

    // ------------------------------------------------------------------
    // Previews in advance
    // ------------------------------------------------------------------

    /** Photos taken before are not downloaded in advance, {@code null} for none. */
    private Long previewsSince(PhotoSyncUnit unit) {
        return switch (device.photoSources().settings(unit.id).previews()) {
            case OFF -> null;
            case YEAR -> clock.instant().atZone(ZoneOffset.UTC).minusMonths(12).toInstant().toEpochMilli();
            case ALL -> Long.MIN_VALUE;
        };
    }

    private boolean needsPreview(PhotoSyncUnit unit, PhotoHash fullHash, Long since) {
        return since != null && !store().isHeld(unit.id, fullHash, Kind.FULL)
                && unit.photos.entriesOf(fullHash).stream().anyMatch(entry -> !entry.hasDeletion()
                        && fullHash(entry).equals(fullHash) && entry.getPhoto().getTakenAt() >= since);
    }

    /**
     * Holds the previews which should be available in advance and are in the cache, and
     * releases those which are not needed anymore.
     *
     * @return those which have to be retrieved, the latest first
     */
    List<PhotoHash> missingPreviews(PhotoSyncUnit unit) {
        Key heldPosition = null;
        while (true) {
            var after = heldPosition;
            var keys = device.read(() -> store().held(unit.id, after, STEP));
            if (keys.isEmpty())
                break;
            heldPosition = keys.get(keys.size() - 1);
            Predicate<Key> isUnneeded = key -> key.kind() == Kind.DISPLAY && isCurrent(unit) && unit.canRecord()
                    && !needsPreview(unit, key.fullHash(), previewsSince(unit));
            if (device.read(() -> keys.stream().anyMatch(isUnneeded)))
                device.modifySilently(() -> {
                    keys.stream().filter(isUnneeded)
                            .forEach(key -> store().release(unit.id, key.fullHash(), Kind.DISPLAY, false));
                    return null;
                });
        }
        removePurgedFromCache(unit);
        var result = new ArrayList<PhotoHash>();
        PhotoStore.Position position = null;
        do {
            var after = position;
            var step = device.read(() -> {
                var since = isCurrent(unit) && unit.canRecord() ? previewsSince(unit) : null;
                return since == null ? List.<PhotoStore.Position>of() : unit.photos.timeline(after, STEP).stream()
                        .filter(photo -> photo.time() >= since).toList();
            });
            var needed = device.read(() -> step.stream().map(photo -> unit.photos.entry(photo.original()))
                    .filter(java.util.Objects::nonNull).map(PhotoContentService::fullHash)
                    .filter(hash -> !store().isHeld(unit.id, hash, Kind.DISPLAY)
                            && needsPreview(unit, hash, previewsSince(unit)))
                    .toList());
            if (device.read(() -> needed.stream().anyMatch(hash -> store().contains(hash, Kind.DISPLAY))))
                needed.forEach(hash -> holdPreview(unit, hash));
            result.addAll(device.read(() -> needed.stream()
                    .filter(hash -> !store().isHeld(unit.id, hash, Kind.DISPLAY)).toList()));
            position = step.size() < STEP ? null : step.get(step.size() - 1);
        } while (position != null);
        return result;
    }

    /** Does nothing if it is not in the cache. */
    private void holdPreview(PhotoSyncUnit unit, PhotoHash fullHash) {
        device.modifySilently(() -> {
            if (isCurrent(unit) && unit.canRecord() && store().contains(fullHash, Kind.DISPLAY)
                    && needsPreview(unit, fullHash, previewsSince(unit)))
                store().hold(unit.id, fullHash, Kind.DISPLAY);
            return null;
        });
    }

    /** Stores a preview retrieved in advance. */
    void addPreviewInAdvance(PhotoSyncUnit unit, PhotoHash fullHash, byte[] preview) {
        cachePreview(fullHash, preview, now());
        holdPreview(unit, fullHash);
    }

    /**
     * Compares the full files on this device with the state, and records the
     * differences. Has to be called after merging operations and at the start. Removes the
     * full files which are not needed anymore.
     */
    public void compare(PhotoSyncUnit unit) {
        Key position = null;
        while (true) {
            var after = position;
            var keys = device.read(() -> canCompare(unit) ? store().held(unit.id, after, STEP) : List.<Key>of());
            if (keys.isEmpty())
                break;
            position = keys.get(keys.size() - 1);
            var changed = device.read(() -> keys.stream().filter(key -> key.kind() == Kind.FULL).map(Key::fullHash)
                    .filter(hash -> canCompare(unit) && action(unit, hash) != Action.NONE).toList());
            if (changed.isEmpty())
                continue;
            changed.forEach(hash -> cachePreviewOfRemoved(unit, hash));
            for (int i = 0; i < changed.size(); i += PhotoSyncUnit.MAX_ADDED_PHOTOS) {
                var part = changed.subList(i, Math.min(changed.size(), i + PhotoSyncUnit.MAX_ADDED_PHOTOS));
                device.modify(() -> perform(unit, part));
            }
        }
        recordLost(unit);
        removePurgedFromCache(unit);
    }

    /** Also what was only viewed on this device is removed. */
    private void removePurgedFromCache(PhotoSyncUnit unit) {
        List<Key> purged = device.read(() -> canCompare(unit) ? store().cached().stream()
                .filter(key -> isRemovedForGood(unit, key.fullHash())).toList() : List.<Key>of());
        if (!purged.isEmpty())
            device.modifySilently(() -> {
                purged.stream().filter(key -> isRemovedForGood(unit, key.fullHash()))
                        .forEach(key -> store().removeCached(key.fullHash(), key.kind()));
                return null;
            });
    }

    private boolean isRemovedForGood(PhotoSyncUnit unit, PhotoHash fullHash) {
        return unit.photos.isPurged(fullHash) && !unit.photos.isRemovalPending(fullHash)
                && !isUsedByOthers(unit, fullHash);
    }

    /** Whether the library, or another album, contains the photo. */
    private boolean isUsedByOthers(PhotoSyncUnit unit, PhotoHash fullHash) {
        return device.allPhotoUnits().anyMatch(other -> other != unit && other.photos.isUsed(fullHash));
    }

    /** The photo can be viewed without connection afterwards. */
    private void cachePreviewOfRemoved(PhotoSyncUnit unit, PhotoHash fullHash) {
        var entry = device.read(() -> {
            if (!canCompare(unit) || action(unit, fullHash) != Action.REMOVE)
                return null;
            return unit.photos.entriesOf(fullHash).stream().filter(photo -> fullHash(photo).equals(fullHash)).findFirst()
                    .map(PhotoEntry::of).orElse(null);
        });
        // does not displace what the user has viewed
        if (entry != null)
            displayPreview(entry.format(), fullHash, entry.takenAt());
    }

    private void perform(PhotoSyncUnit unit, List<PhotoHash> fullHashes) {
        if (!canCompare(unit))
            return;
        var kept = new ArrayList<PhotoHash>();
        var passedOn = new ArrayList<PhotoHash>();
        var removed = new ArrayList<PhotoHash>();
        var replacements = new HashMap<ProfileId, List<Addition>>();
        for (var fullHash : fullHashes) {
            switch (action(unit, fullHash)) {
                case NONE -> {
                    // changed in the meantime
                }
                case KEEP -> kept.add(fullHash);
                case PASS_ON -> passedOn.add(fullHash);
                case REMOVE -> {
                    removed.add(fullHash);
                    store().release(unit.id, fullHash, Kind.FULL, true);
                }
                case DISCARD -> {
                    store().release(unit.id, fullHash, Kind.FULL, true);
                    boolean isUsed = isUsedByOthers(unit, fullHash);
                    store().release(unit.id, fullHash, Kind.DISPLAY, !isUsed);
                    if (!isUsed)
                        store().removeCached(fullHash, Kind.DISPLAY);
                }
                case REPLACE -> addReplacements(unit, fullHash, replacements);
            }
        }
        if (!kept.isEmpty())
            unit.hold(kept, true);
        if (!passedOn.isEmpty())
            unit.hold(passedOn, false);
        if (!removed.isEmpty())
            unit.lost(removed);
        replacements.forEach((profile, photos) -> {
            for (int i = 0; i < photos.size(); i += PhotoSyncUnit.MAX_ADDED_PHOTOS)
                unit.add(profile, photos.subList(i, Math.min(photos.size(), i + PhotoSyncUnit.MAX_ADDED_PHOTOS)), true);
        });
    }

    /** @param replacements by the profile which has added the photo */
    private void addReplacements(PhotoSyncUnit unit, PhotoHash fullHash,
            Map<ProfileId, List<Addition>> replacements) {
        var data = PhotoFormats.detect(new PhotoData() {
            @Override
            public long size() {
                return store().size(fullHash, Kind.FULL);
            }

            @Override
            public byte[] read(long offset, int length) {
                return store().read(fullHash, Kind.FULL, offset, limit(length));
            }
        });
        for (var entry : unit.photos.entriesOf(fullHash)) {
            if (data == null || !canReplace(unit, entry))
                continue;
            var photo = entry.getPhoto().toBuilder().setFullHash(fullHash.toProto())
                    .setFullSize(store().size(fullHash, Kind.FULL)).setFormat(data.toProto()).build();
            replacements.computeIfAbsent(ProfileId.fromProto(entry.getAddedBy()), profile -> new ArrayList<>())
                    .add(new Addition(photo, unit.photos.thumbnail(PhotoHash.fromProto(photo.getOriginalHash())),
                    storage(keeps(unit, entry))));
        }
    }

    static PhotoStorageProto storage(boolean keep) {
        return keep ? PhotoStorageProto.PHOTO_KEPT : PhotoStorageProto.PHOTO_PASSED_ON;
    }

    /** Whether a photo imported on this device is kept. */
    boolean keepsImported(PhotoSyncUnit unit) {
        return unit.keep() != PhotoKeep.NONE;
    }

    /** Records which full files this device should have, but are missing. */
    private void recordLost(PhotoSyncUnit unit) {
        PhotoHash position = null;
        do {
            var after = position;
            var step = device.read(() -> canCompare(unit)
                    ? unit.holdings.next(unit.participantId, after, STEP)
                    : new PhotoHoldingStore.Step(null, List.of()));
            Predicate<PhotoHash> isLost = hash -> unit.holdings.get(hash, unit.participantId) != null
                    && !store().isHeld(unit.id, hash, Kind.FULL);
            if (device.read(() -> step.fullHashes().stream().anyMatch(isLost)))
                device.modify(() -> {
                    var lost = canCompare(unit) ? step.fullHashes().stream().filter(isLost).toList()
                            : List.<PhotoHash>of();
                    if (!lost.isEmpty())
                        unit.lost(lost);
                });
            position = step.position();
        } while (position != null);
    }

    /** Tells the other devices which full files have been retrieved. */
    void recordHoldings(PhotoSyncUnit unit, List<PhotoHash> fullHashes) {
        if (fullHashes.isEmpty())
            return;
        device.modify(() -> {
            if (!isCurrent(unit) || !unit.canRecord())
                return;
            var held = fullHashes.stream().filter(hash -> store().isHeld(unit.id, hash, Kind.FULL)).toList();
            for (boolean keep : new boolean[] { true, false }) {
                var hashes = held.stream().filter(hash -> keeps(unit, hash) == keep).toList();
                if (!hashes.isEmpty())
                    unit.hold(hashes, keep);
            }
        });
    }

    /**
     * A full file or preview does not have the expected content. It has to be retrieved
     * again.
     */
    void removeDamaged(PhotoHash fullHash) {
        LOG.warn("The full file {} is damaged", fullHash);
        device.modify(() -> {
            for (var id : store().removeDamaged(fullHash, Kind.FULL)) {
                if (device.findAnyUnit(id) instanceof PhotoSyncUnit unit && unit.canRecord())
                    unit.lost(List.of(fullHash));
            }
        });
    }

    /**
     * Ends the holdings of libraries which have been removed from this device. The
     * contents become part of the cache.
     */
    void releaseRemovedUnits() {
        Predicate<FullGuid> exists = unit -> device.findAnyUnit(unit) != null;
        if (device.read(() -> !device.photoSources().unitsNot(exists).isEmpty()))
            device.modifySilently(() -> {
                device.photoSources().retainUnits(exists);
                return null;
            });
        for (var unit : device.read(() -> store().heldUnits())) {
            while (device.read(() -> device.findAnyUnit(unit) == null && !store().held(unit, null, 1).isEmpty()))
                device.modifySilently(() -> {
                    if (device.findAnyUnit(unit) == null)
                        store().held(unit, null, STEP)
                                .forEach(key -> store().release(unit, key.fullHash(), key.kind(), false));
                    return null;
                });
        }
    }

    // ------------------------------------------------------------------
    // Missing full files
    // ------------------------------------------------------------------

    /** A full file to be retrieved. */
    record Missing(PhotoHash fullHash, long size) {
    }

    /**
     * The full files this device should store and another one has. Those of devices waiting
     * for passing them on come first, then the latest. Also discards what has been
     * received of others.
     */
    List<Missing> missing(PhotoSyncUnit unit) {
        var waiting = new ArrayList<Missing>();
        var others = new ArrayList<Missing>();
        if (device.read(() -> isCurrent(unit) && unit.canRecord() && unit.keep() != PhotoKeep.NONE)) {
            for (boolean bin : new boolean[] { false, true }) {
                PhotoStore.Position position = null;
                do {
                    var after = position;
                    var step = device.read(() -> bin ? unit.photos.bin(after, STEP) : unit.photos.timeline(after, STEP));
                    device.read(() -> {
                        step.forEach(photo -> addMissing(unit, photo.original(), waiting, others));
                        return null;
                    });
                    position = step.size() < STEP ? null : step.get(step.size() - 1);
                } while (position != null);
            }
        }
        waiting.addAll(others);
        discardUnneeded(unit, waiting);
        return waiting;
    }

    private void addMissing(PhotoSyncUnit unit, PhotoHash original, List<Missing> waiting, List<Missing> others) {
        var entry = unit.photos.entry(original);
        if (entry == null || !keeps(unit, entry) || store().isHeld(unit.id, fullHash(entry), Kind.FULL))
            return;
        var holders = unit.holdings.holders(fullHash(entry), false);
        // an album uses the full file of the library
        if (holders.isEmpty() && !store().contains(fullHash(entry), Kind.FULL))
            return;
        boolean passedOn = unit.holdings.holders(fullHash(entry), true).size() < holders.size();
        (passedOn ? waiting : others).add(new Missing(fullHash(entry), entry.getPhoto().getFullSize()));
    }

    /** Removes transfers which have been interrupted, but are not needed anymore. */
    private void discardUnneeded(PhotoSyncUnit unit, List<Missing> missing) {
        var needed = missing.stream().map(item -> item.fullHash().toProto()).collect(java.util.stream.Collectors.toSet());
        List<Long> unneeded = device.read(() -> {
            var result = new ArrayList<Long>();
            for (Long id = store().nextIncoming(null); id != null; id = store().nextIncoming(id)) {
                var incoming = store().incoming(id);
                if (incoming.getUnitId().equals(unit.id.toProto()) && !incoming.getSha256().isEmpty()
                        && !needed.contains(incoming.getSha256()))
                    result.add(id);
            }
            return result;
        });
        if (!unneeded.isEmpty())
            device.modifySilently(() -> {
                unneeded.forEach(store()::discardIncoming);
                return null;
            });
    }

    /**
     * Holds a full file which is already on this device, for example because it was
     * viewed.
     *
     * @return whether this is the case
     */
    boolean adopt(PhotoSyncUnit unit, PhotoHash fullHash) {
        if (!device.read(() -> store().contains(fullHash, Kind.FULL)))
            return false;
        return device.modifySilently(() -> {
            if (!store().contains(fullHash, Kind.FULL) || !isCurrent(unit) || !unit.canRecord())
                return false;
            store().hold(unit.id, fullHash, Kind.FULL);
            return true;
        });
    }
}
