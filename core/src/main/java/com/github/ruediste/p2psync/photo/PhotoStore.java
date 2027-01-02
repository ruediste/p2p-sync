package com.github.ruediste.p2psync.photo;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.proto.Common.P2PTimestampProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoAddOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoAddProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoDeleteOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoDeletionProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoEntryProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoPurgeProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoSettingsProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoStorageProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.storage.TypedBlobPartMap;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.google.protobuf.ByteString;
import com.google.protobuf.Empty;

/**
 * The photos in the current state of a {@link PhotoSyncUnit}, with the timeline and
 * the recycle bin. See {@code doc/photos.md}.
 */
public final class PhotoStore {
    static final int THUMBNAIL_PART = 1;
    static final int MAX_THUMBNAIL_BYTES = 200_000;
    static final int MAX_NAME_LENGTH = 255;

    /** Sorted by the time, negative times first. */
    record TimeKey(long time, PhotoHash original) {
        static final KeyType<TimeKey> TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return Long.BYTES + PhotoHash.LENGTH;
            }

            @Override
            public ByteBuffer serialize(TimeKey value) {
                // the keys are compared as unsigned values
                var buffer = ByteBuffer.allocate(keySize()).putLong(value.time ^ Long.MIN_VALUE);
                value.original.writeTo(buffer);
                return buffer.flip();
            }

            @Override
            public TimeKey deserialize(ByteBuffer buffer) {
                return new TimeKey(buffer.getLong() ^ Long.MIN_VALUE, PhotoHash.from(buffer));
            }
        };
    }

    /** Sorted by the full file. */
    record ContentKey(PhotoHash fullHash, PhotoHash original) {
        static final KeyType<ContentKey> TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return 2 * PhotoHash.LENGTH;
            }

            @Override
            public ByteBuffer serialize(ContentKey value) {
                var buffer = ByteBuffer.allocate(keySize());
                value.fullHash.writeTo(buffer);
                value.original.writeTo(buffer);
                return buffer.flip();
            }

            @Override
            public ContentKey deserialize(ByteBuffer buffer) {
                return new ContentKey(PhotoHash.from(buffer), PhotoHash.from(buffer));
            }
        };
    }

    /** Sorted by the operation. */
    record RemovalKey(TimestampP2P purge, PhotoHash fullHash) {
        static final KeyType<RemovalKey> TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return TimestampP2P.LENGTH + PhotoHash.LENGTH;
            }

            @Override
            public ByteBuffer serialize(RemovalKey value) {
                var buffer = ByteBuffer.allocate(keySize()).put(value.purge.bytes());
                value.fullHash.writeTo(buffer);
                return buffer.flip();
            }

            @Override
            public RemovalKey deserialize(ByteBuffer buffer) {
                var timestamp = new byte[TimestampP2P.LENGTH];
                buffer.get(timestamp);
                return new RemovalKey(TimestampP2P.fromBytes(timestamp), PhotoHash.from(buffer));
            }
        };
    }

    private static final BlobPartMap.Config<PhotoHash> ENTRIES_CONFIG = new BlobPartMap.Config<>(Area.META,
            PhotoHash.KEY_TYPE);
    private static final BTreeConfig<ContentKey, Empty> CONTENTS_CONFIG = BTreeConfig.create(Area.META,
            ContentKey.TYPE, Empty.parser());
    private static final BTreeConfig<TimeKey, Empty> TIME_CONFIG = BTreeConfig.create(Area.META, TimeKey.TYPE,
            Empty.parser());
    private static final BTreeConfig<PhotoHash, P2PTimestampProto> PURGED_CONFIG = BTreeConfig.create(Area.META,
            PhotoHash.KEY_TYPE, P2PTimestampProto.parser());
    private static final BTreeConfig<RemovalKey, Empty> REMOVALS_CONFIG = BTreeConfig.create(Area.META,
            RemovalKey.TYPE, Empty.parser());
    private static final BTreeConfig<Long, PhotoSettingsProto> SETTINGS_CONFIG = BTreeConfig.create(Area.META,
            KeyType.longs(), PhotoSettingsProto.parser());
    private static final long SETTINGS_KEY = 0;

    /** The slots of a block referencing the photos. */
    static final class Slots {
        private final RefSlot entries;
        private final RefSlot contents;
        private final RefSlot timeline;
        private final RefSlot bin;
        private final RefSlot purged;
        private final RefSlot removals;
        private final RefSlot settings;

        Slots(SlotBlock<?> block) {
            entries = block.refSlot(ENTRIES_CONFIG);
            contents = block.refSlot(CONTENTS_CONFIG);
            timeline = block.refSlot(TIME_CONFIG);
            bin = block.refSlot(TIME_CONFIG);
            purged = block.refSlot(PURGED_CONFIG);
            removals = block.refSlot(REMOVALS_CONFIG);
            settings = block.refSlot(SETTINGS_CONFIG);
        }
    }

    /** By the hash of the original. Part 0 describes the photo, part 1 is the thumbnail. */
    private final TypedBlobPartMap<PhotoHash, PhotoEntryProto> entries;
    /**
     * The full files of the entries, including those of devices which added the same
     * photo later.
     */
    private final BTree<ContentKey, Empty> contents;
    /** The entries which are not in the recycle bin, by the time taken. */
    private final BTree<TimeKey, Empty> timeline;
    /** The entries in the recycle bin, by the time of the deletion. */
    private final BTree<TimeKey, Empty> bin;
    /**
     * The hashes of originals and full files which have been purged, with the
     * operation. They are not added by the backup again.
     */
    private final BTree<PhotoHash, P2PTimestampProto> purged;
    /**
     * The full files purged by operations which have not been acknowledged by all
     * devices. Before, a device could still restore the photo.
     */
    private final BTree<RemovalKey, Empty> removals;
    private final BTree<Long, PhotoSettingsProto> settings;

    private final PhotoSyncUnit unit;
    private final PhotoHoldingStore holdings;

    PhotoStore(DataStorage storage, PhotoSyncUnit unit, PhotoHoldingStore holdings) {
        this.unit = unit;
        this.holdings = holdings;
        entries = new TypedBlobPartMap<>(storage, ENTRIES_CONFIG, PhotoEntryProto.parser());
        contents = new BTree<>(storage, CONTENTS_CONFIG, 0);
        timeline = new BTree<>(storage, TIME_CONFIG, 0);
        bin = new BTree<>(storage, TIME_CONFIG, 0);
        purged = new BTree<>(storage, PURGED_CONFIG, 0);
        removals = new BTree<>(storage, REMOVALS_CONFIG, 0);
        settings = new BTree<>(storage, SETTINGS_CONFIG, 0);
    }

    void load(Slots slots) {
        entries.setRootOffset(slots.entries.blockOffset);
        contents.rootOffset = slots.contents.blockOffset;
        timeline.rootOffset = slots.timeline.blockOffset;
        bin.rootOffset = slots.bin.blockOffset;
        purged.rootOffset = slots.purged.blockOffset;
        removals.rootOffset = slots.removals.blockOffset;
        settings.rootOffset = slots.settings.blockOffset;
    }

    void save(Slots slots) {
        slots.entries.blockOffset = entries.rootOffset();
        slots.contents.blockOffset = contents.rootOffset;
        slots.timeline.blockOffset = timeline.rootOffset;
        slots.bin.blockOffset = bin.rootOffset;
        slots.purged.blockOffset = purged.rootOffset;
        slots.removals.blockOffset = removals.rootOffset;
        slots.settings.blockOffset = settings.rootOffset;
    }

    /** See {@link PhotoSyncUnit#addChecks}. */
    void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(entries, this::isValidEntry));
        checks.add(new StateCheck<>(contents, key -> {
            var entry = entries.readObject(key.original);
            return entry != null && fullHashes(entry).contains(key.fullHash);
        }));
        checks.add(new StateCheck<>(timeline, key -> {
            var entry = entries.readObject(key.original);
            return entry != null && !entry.hasDeletion() && timeKey(entry).equals(key);
        }));
        checks.add(new StateCheck<>(bin, key -> {
            var entry = entries.readObject(key.original);
            return entry != null && entry.hasDeletion() && timeKey(entry).equals(key);
        }));
        checks.add(new StateCheck<>(purged, hash -> TimestampP2P.fromProto(purged.get(hash)) != null));
        checks.add(new StateCheck<>(removals, key -> true));
        checks.add(new StateCheck<>(settings, key -> key == SETTINGS_KEY && settings.get(key) != null));
    }

    private boolean isValidEntry(PhotoHash original) {
        var entry = entries.readObject(original);
        if (!entries.parts(original).equals(List.of(0, THUMBNAIL_PART))
                || !isValid(entry.getPhoto()) || !original.toProto().equals(entry.getPhoto().getOriginalHash())
                || !isValidThumbnail(entries.length(original, THUMBNAIL_PART), max -> entries.read(original,
                        THUMBNAIL_PART, 0, max)))
            return false;
        if (entry.hasDeletion())
            TimestampP2P.fromProto(entry.getDeletion().getOperation());
        ProfileId.fromProto(entry.getAddedBy());
        return (entry.hasDeletion() ? bin : timeline).contains(timeKey(entry))
                && fullHashes(entry).stream().allMatch(hash -> contents.contains(new ContentKey(hash, original)));
    }

    /** Whether the description contained in an operation can be used. */
    static boolean isValid(PhotoProto photo) {
        try {
            PhotoHash.fromProto(photo.getOriginalHash());
            PhotoHash.fromProto(photo.getFullHash());
            PhotoFormat.fromProto(photo.getFormat());
        } catch (IllegalArgumentException e) {
            return false;
        }
        return photo.getFullSize() > 0 && photo.getName().length() <= MAX_NAME_LENGTH && photo.getWidth() > 0
                && photo.getHeight() > 0 && photo.getDuration() >= 0;
    }

    private interface Prefix {
        byte[] read(int length);
    }

    private static boolean isValidThumbnail(long size, Prefix prefix) {
        return size > PhotoFormats.JPEG_HEADER_BYTES && size <= MAX_THUMBNAIL_BYTES
                && PhotoFormats.isJpeg(prefix.read(PhotoFormats.JPEG_HEADER_BYTES));
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /** @param original the hash of the original. {@code null} if it is unknown */
    public PhotoEntry get(PhotoHash original) {
        var entry = entries.readObject(original);
        return entry == null ? null : PhotoEntry.of(entry);
    }

    PhotoEntryProto entry(PhotoHash original) {
        return entries.readObject(original);
    }

    /** The JPEG file. */
    public byte[] thumbnail(PhotoHash original) {
        return entries.read(original, THUMBNAIL_PART, 0, MAX_THUMBNAIL_BYTES);
    }

    /**
     * A photo of the timeline or of the recycle bin.
     *
     * @param time when the photo was taken or deleted
     */
    public record Position(long time, PhotoHash original) {
    }

    /**
     * The photos which are not in the recycle bin, the latest first.
     *
     * @param after the previous one, {@code null} for the first
     */
    public List<Position> timeline(Position after, int maxCount) {
        return list(timeline, after, maxCount);
    }

    /** The photos in the recycle bin, the last ones deleted first. */
    public List<Position> bin(Position after, int maxCount) {
        return list(bin, after, maxCount);
    }

    private static List<Position> list(BTree<TimeKey, Empty> tree, Position after, int maxCount) {
        var result = new ArrayList<Position>();
        if (after == null && maxCount == Integer.MAX_VALUE) {
            // much faster than searching each of them
            for (var entry : tree)
                result.add(new Position(entry.key.time, entry.key.original));
            Collections.reverse(result);
            return result;
        }
        var entry = after == null ? tree.lastEntry() : tree.lowerEntry(new TimeKey(after.time, after.original));
        while (entry != null && result.size() < maxCount) {
            result.add(new Position(entry.key.time, entry.key.original));
            entry = tree.lowerEntry(entry.key);
        }
        return result;
    }

    /** The photos using a full file, also those whose full file is another one. */
    List<PhotoEntryProto> entriesOf(PhotoHash fullHash) {
        var result = new ArrayList<PhotoEntryProto>();
        var key = contents.higherKey(new ContentKey(fullHash, PhotoHash.LOWEST));
        while (key != null && key.fullHash.equals(fullHash)) {
            result.add(entries.readObject(key.original));
            key = contents.higherKey(key);
        }
        return result;
    }

    /** Whether a photo uses this full file, or a device has added a photo with it. */
    public boolean isUsed(PhotoHash fullHash) {
        var key = contents.higherKey(new ContentKey(fullHash, PhotoHash.LOWEST));
        return key != null && key.fullHash.equals(fullHash);
    }

    /** Whether a device could still restore a photo with this full file. */
    boolean isRemovalPending(PhotoHash fullHash) {
        // there are only entries for a short time
        for (var key = removals.higherKey(null); key != null; key = removals.higherKey(key)) {
            if (key.fullHash.equals(fullHash))
                return true;
        }
        return false;
    }

    /** Whether the original or the full file has been removed for good. */
    public boolean isPurged(PhotoHash hash) {
        return purged.contains(hash);
    }

    /** Whether photos are reduced when adding them. */
    public PhotoQuality quality() {
        return PhotoQuality.fromProto(settings.get(SETTINGS_KEY));
    }

    static List<PhotoHash> fullHashes(PhotoEntryProto entry) {
        var result = new ArrayList<PhotoHash>();
        result.add(PhotoHash.fromProto(entry.getPhoto().getFullHash()));
        entry.getOtherFullHashesList().forEach(hash -> result.add(PhotoHash.fromProto(hash)));
        return result;
    }

    private static TimeKey timeKey(PhotoEntryProto entry) {
        return new TimeKey(entry.hasDeletion() ? entry.getDeletion().getDeletedAt() : entry.getPhoto().getTakenAt(),
                PhotoHash.fromProto(entry.getPhoto().getOriginalHash()));
    }

    // ------------------------------------------------------------------
    // Applying operations
    // ------------------------------------------------------------------

    /** @throws IllegalArgumentException if the settings are not valid */
    void applySettings(PhotoSettingsProto operation) {
        PhotoQuality.fromProto(operation);
        settings.put(SETTINGS_KEY, operation);
    }

    void applyAdd(TimestampP2P timestamp, ProfileId profile, PhotoAddOperationProto operation) {
        for (int i = 0; i < operation.getPhotosCount(); i++) {
            int part = i + 1;
            var added = operation.getPhotos(i);
            var log = unit.operations.log;
            if (isValid(added.getPhoto())
                    && isValidThumbnail(log.length(timestamp, part), max -> log.read(timestamp, part, 0, max)))
                applyAdd(timestamp, part, profile, added, operation);
        }
    }

    private void applyAdd(TimestampP2P timestamp, int thumbnailPart, ProfileId profile, PhotoAddProto added,
            PhotoAddOperationProto operation) {
        boolean backup = operation.getBackup();
        long addedAt = Math.max(0, operation.getAddedAt());
        var photo = added.getPhoto();
        var original = PhotoHash.fromProto(photo.getOriginalHash());
        var fullHash = PhotoHash.fromProto(photo.getFullHash());
        var entry = entries.readObject(original);
        if (entry == null) {
            var purge = purged.get(original) != null ? purged.get(original) : purged.get(fullHash);
            if (backup && purge != null) {
                // The author can have stored the file. It is kept until the purge is final
                if (!isUsed(fullHash))
                    removals.put(new RemovalKey(TimestampP2P.fromProto(purge), fullHash), Empty.getDefaultInstance());
                removeAcknowledged();
                return;
            }
            purged.remove(original);
            purged.remove(fullHash);
            write(PhotoEntryProto.newBuilder().setPhoto(photo).setAddedBy(profile.toProto())
                    .setAddedAt(addedAt).build(), null,
                    timestamp, thumbnailPart);
        } else {
            var current = PhotoHash.fromProto(entry.getPhoto().getFullHash());
            var changed = entry.toBuilder();
            // somebody else has deleted it, so it is added like a new one
            boolean takenOver = !backup && entry.hasDeletion() && !unit.mayModify(entry, profile);
            // nobody can replace the photos of others
            boolean replaced = takenOver || !fullHash.equals(current) && holdings.holders(current, false).isEmpty()
                    && profile.toProto().equals(entry.getAddedBy());
            if (replaced)
                changed.setPhoto(photo).setAddedBy(profile.toProto()).setAddedAt(addedAt);
            var others = fullHashes(entry);
            others.add(fullHash);
            var used = PhotoHash.fromProto(changed.getPhoto().getFullHash());
            changed.clearOtherFullHashes();
            others.stream().distinct().filter(hash -> !hash.equals(used))
                    .forEach(hash -> changed.addOtherFullHashes(hash.toProto()));
            if (!backup)
                changed.clearDeletion();
            write(changed.build(), entry, replaced ? timestamp : null, thumbnailPart);
        }
        if (added.getStorage() == PhotoStorageProto.PHOTO_KEPT
                || added.getStorage() == PhotoStorageProto.PHOTO_PASSED_ON)
            holdings.put(fullHash, timestamp.participantId(), added.getStorage() == PhotoStorageProto.PHOTO_KEPT);
    }

    /**
     * Creates or replaces an entry.
     *
     * @param previous           {@code null} if there is none
     * @param thumbnailOperation the operation containing the thumbnail, {@code null} to
     *                           not change it
     */
    private void write(PhotoEntryProto entry, PhotoEntryProto previous, TimestampP2P thumbnailOperation,
            int thumbnailPart) {
        if (entry.equals(previous))
            return;
        var original = PhotoHash.fromProto(entry.getPhoto().getOriginalHash());
        if (previous != null)
            (previous.hasDeletion() ? bin : timeline).remove(timeKey(previous));
        entries.writeObject(original, entry);
        if (thumbnailOperation != null)
            entries.copyFrom(unit.operations.log, thumbnailOperation, thumbnailPart, original, THUMBNAIL_PART);
        (entry.hasDeletion() ? bin : timeline).put(timeKey(entry), Empty.getDefaultInstance());
        fullHashes(entry).forEach(hash -> contents.put(new ContentKey(hash, original), Empty.getDefaultInstance()));
    }

    void applyDelete(TimestampP2P timestamp, ProfileId profile, PhotoDeleteOperationProto operation) {
        forEachEntry(profile, operation.getOriginalHashesList(), entry -> {
            if (!entry.hasDeletion())
                write(entry.toBuilder().setDeletion(PhotoDeletionProto.newBuilder().setOperation(timestamp.toProto())
                        .setDeletedAt(operation.getDeletedAt())).build(), entry, null, 0);
        });
    }

    void applyRestore(ProfileId profile, List<ByteString> originals) {
        forEachEntry(profile, originals, entry -> write(entry.toBuilder().clearDeletion().build(), entry, null, 0));
    }

    /** Ignores the photos the profile may not modify. */
    private void forEachEntry(ProfileId profile, List<ByteString> originals, Consumer<PhotoEntryProto> action) {
        // malformed hashes must not be noticed after the first change
        for (var original : originals.stream().map(PhotoHash::fromProto).toList()) {
            var entry = entries.readObject(original);
            if (entry != null && unit.mayModify(entry, profile))
                action.accept(entry);
        }
    }

    void applyPurge(TimestampP2P timestamp, ProfileId profile, List<PhotoPurgeProto> photos) {
        for (var photo : photos) {
            if (photo.getOriginalHash().size() != PhotoHash.LENGTH)
                continue;
            var original = PhotoHash.fromProto(photo.getOriginalHash());
            var entry = entries.readObject(original);
            if (entry == null || !entry.hasDeletion() || !unit.mayModify(entry, profile)
                    || !entry.getDeletion().getOperation().equals(photo.getDeletedBy()))
                continue;
            bin.remove(timeKey(entry));
            entries.remove(original);
            purged.put(original, timestamp.toProto());
            for (var fullHash : fullHashes(entry)) {
                contents.remove(new ContentKey(fullHash, original));
                if (isUsed(fullHash))
                    continue;
                holdings.removeAll(fullHash);
                purged.put(fullHash, timestamp.toProto());
                removals.put(new RemovalKey(timestamp, fullHash), Empty.getDefaultInstance());
            }
        }
        removeAcknowledged();
    }

    void applyHold(ParticipantId author, List<ByteString> fullHashes, boolean keep) {
        for (var fullHash : fullHashes.stream().map(PhotoHash::fromProto).toList()) {
            if (isUsed(fullHash))
                holdings.put(fullHash, author, keep);
        }
    }

    void applyLost(ParticipantId author, List<ByteString> fullHashes) {
        fullHashes.stream().map(PhotoHash::fromProto).toList().forEach(hash -> holdings.remove(hash, author));
    }

    /**
     * Forgets the purges which have been acknowledged by all devices. Has to be called
     * whenever further operations have been acknowledged.
     */
    void removeAcknowledged() {
        RemovalKey key = removals.higherKey(null);
        while (key != null) {
            var purge = key.purge;
            boolean acknowledged = purge.counter() <= unit.acknowledgedByAll(purge.participantId());
            while (key != null && key.purge.equals(purge)) {
                if (acknowledged)
                    removals.remove(key);
                key = removals.higherKey(key);
            }
        }
    }
}
