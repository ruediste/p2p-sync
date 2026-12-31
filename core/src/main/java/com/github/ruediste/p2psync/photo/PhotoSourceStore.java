package com.github.ruediste.p2psync.photo;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;
import java.util.function.Predicate;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.proto.Photo.PhotoFailureProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoGalleryFileProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoLocalSettingsProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoScanProto;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.google.protobuf.Empty;

/**
 * Where the photos of this device come from: which ones were imported here, the files
 * of the gallery with their hashes, and the {@link PhotoSettings}. Not replicated.
 * Only used for finding what has to be imported, and never for deciding whether a
 * photo is stored or backed up. See {@code doc/photos.md}.
 */
public final class PhotoSourceStore {
    /** The size of the cache until the user changes it. */
    public static final long DEFAULT_CACHE_BYTES = 500_000_000;

    /** A file which could not be backed up to a library. */
    private record FailureKey(FullGuid unit, PhotoHash hash) {
        static final KeyType<FailureKey> TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return FullGuid.KEY_TYPE.keySize() + PhotoHash.LENGTH;
            }

            @Override
            public ByteBuffer serialize(FailureKey value) {
                var buffer = ByteBuffer.allocate(keySize()).put(FullGuid.KEY_TYPE.serialize(value.unit));
                value.hash.writeTo(buffer);
                return buffer.flip();
            }

            @Override
            public FailureKey deserialize(ByteBuffer buffer) {
                return new FailureKey(FullGuid.KEY_TYPE.deserialize(buffer), PhotoHash.from(buffer));
            }
        };
    }

    private static final BTreeConfig<PhotoHash, Empty> IMPORTED_CONFIG = BTreeConfig.create(Area.META,
            PhotoHash.KEY_TYPE, Empty.parser());
    private static final BTreeConfig<FullGuid, PhotoLocalSettingsProto> SETTINGS_CONFIG = BTreeConfig
            .create(Area.META, FullGuid.KEY_TYPE, PhotoLocalSettingsProto.parser());
    private static final BTreeConfig<FullGuid, PhotoScanProto> SCANS_CONFIG = BTreeConfig.create(Area.META,
            FullGuid.KEY_TYPE, PhotoScanProto.parser());
    private static final BTreeConfig<Long, PhotoGalleryFileProto> FILES_CONFIG = BTreeConfig.create(Area.META,
            KeyType.longs(), PhotoGalleryFileProto.parser());
    private static final BTreeConfig<FailureKey, PhotoFailureProto> FAILURES_CONFIG = BTreeConfig.create(Area.META,
            FailureKey.TYPE, PhotoFailureProto.parser());

    private final DataStorage storage;
    /** By the hash of the original. */
    private final BTree<PhotoHash, Empty> imported;
    private final BTree<FullGuid, PhotoLocalSettingsProto> settings;
    private final BTree<FullGuid, PhotoScanProto> scans;
    private final BTree<Long, PhotoGalleryFileProto> files;
    private final BTree<FailureKey, PhotoFailureProto> failures;
    private long cacheBytes = DEFAULT_CACHE_BYTES;
    private long savedOffset;
    private boolean changed;

    public PhotoSourceStore(DataStorage storage) {
        this.storage = storage;
        imported = new BTree<>(storage, IMPORTED_CONFIG, 0);
        settings = new BTree<>(storage, SETTINGS_CONFIG, 0);
        scans = new BTree<>(storage, SCANS_CONFIG, 0);
        files = new BTree<>(storage, FILES_CONFIG, 0);
        failures = new BTree<>(storage, FAILURES_CONFIG, 0);
    }

    /** @param offset returned by {@link #save}, 0 for an empty store */
    public void load(long offset) {
        savedOffset = offset;
        changed = false;
        if (offset == 0)
            return;
        var root = storage.readBlock(offset, RootBlock.TYPE);
        imported.rootOffset = root.imported.blockOffset;
        settings.rootOffset = root.settings.blockOffset;
        scans.rootOffset = root.scans.blockOffset;
        files.rootOffset = root.files.blockOffset;
        failures.rootOffset = root.failures.blockOffset;
        cacheBytes = root.cacheBytes.value;
    }

    /** Returns the offset of the root block. */
    public long save() {
        if (changed) {
            var root = new RootBlock();
            root.imported.blockOffset = imported.rootOffset;
            root.settings.blockOffset = settings.rootOffset;
            root.scans.blockOffset = scans.rootOffset;
            root.files.blockOffset = files.rootOffset;
            root.failures.blockOffset = failures.rootOffset;
            root.cacheBytes.value = cacheBytes;
            savedOffset = storage.writeNewBlock(root);
            changed = false;
        }
        return savedOffset;
    }

    public boolean hasUnsavedChanges() {
        return changed;
    }

    public static BlockType<RootBlock> rootBlockType() {
        return RootBlock.TYPE;
    }

    /** Only used by this class, but its type is needed for the reference. */
    public static final class RootBlock extends SlotBlock<RootBlock> {
        static final BlockType<RootBlock> TYPE = new SlotBlockType<>(Area.DATA, false, RootBlock::new);

        final RefSlot imported = refSlot(IMPORTED_CONFIG);
        final RefSlot settings = refSlot(SETTINGS_CONFIG);
        final RefSlot scans = refSlot(SCANS_CONFIG);
        final RefSlot files = refSlot(FILES_CONFIG);
        final RefSlot failures = refSlot(FAILURES_CONFIG);
        final LongSlot cacheBytes = longSlot();

        @Override
        public BlockType<RootBlock> getBlockType() {
            return TYPE;
        }
    }

    // ------------------------------------------------------------------
    // Imported photos
    // ------------------------------------------------------------------

    void addImported(PhotoHash original) {
        if (imported.contains(original))
            return;
        changed = true;
        imported.put(original, Empty.getDefaultInstance());
    }

    /** Also if this device has passed the photo on in the meantime. */
    public boolean isImported(PhotoHash original) {
        return imported.contains(original);
    }

    // ------------------------------------------------------------------
    // Settings
    // ------------------------------------------------------------------

    public PhotoSettings settings(FullGuid unit) {
        return PhotoSettings.fromProto(settings.get(unit));
    }

    /** Forgets everything about the libraries which are not on this device anymore. */
    void retainUnits(Predicate<FullGuid> exists) {
        for (var unit : unitsNot(exists)) {
            changed = true;
            settings.remove(unit);
            scans.remove(unit);
            retainFailures(unit, hash -> false);
        }
    }

    /** The units with settings which are not on this device anymore. */
    List<FullGuid> unitsNot(Predicate<FullGuid> exists) {
        var result = new ArrayList<FullGuid>();
        for (var unit = settings.higherKey(null); unit != null; unit = settings.higherKey(unit)) {
            if (!exists.test(unit))
                result.add(unit);
        }
        return result;
    }

    void setSettings(FullGuid unit, PhotoSettings value) {
        changed = true;
        settings.put(unit, value.toProto());
    }

    public long cacheBytes() {
        return cacheBytes;
    }

    void setCacheBytes(long bytes) {
        changed = true;
        cacheBytes = bytes;
    }

    // ------------------------------------------------------------------
    // Files of the gallery
    // ------------------------------------------------------------------

    /** The last completed scan for a library, {@code null} if there is none. */
    PhotoScanProto scan(FullGuid unit) {
        return scans.get(unit);
    }

    void setScan(FullGuid unit, PhotoScanProto scan) {
        changed = true;
        scans.put(unit, scan);
    }

    /** The hash of a file, {@code null} if it is not known for this generation. */
    PhotoHash hash(long file, long generation) {
        var known = files.get(file);
        return known == null || known.getGeneration() != generation ? null : PhotoHash.fromProto(known.getSha256());
    }

    void setHash(long file, long generation, PhotoHash hash) {
        changed = true;
        files.put(file, PhotoGalleryFileProto.newBuilder().setGeneration(generation).setSha256(hash.toProto()).build());
    }

    /**
     * Forgets files which are not in the gallery anymore.
     *
     * @param after    the last file of the previous call, {@code null} for the first
     * @param maxCount limits how many are examined
     * @return the last file examined, {@code null} at the end
     */
    Long retainFiles(LongPredicate exists, Long after, int maxCount) {
        Long file = files.higherKey(after);
        for (int i = 0; file != null; i++) {
            if (!exists.test(file)) {
                changed = true;
                files.remove(file);
            }
            if (i + 1 >= maxCount)
                return file;
            file = files.higherKey(file);
        }
        return null;
    }

    /** {@code null} if the file has not failed. */
    PhotoFailureProto failure(FullGuid unit, PhotoHash hash) {
        return failures.get(new FailureKey(unit, hash));
    }

    void setFailure(FullGuid unit, PhotoHash hash, PhotoFailureProto failure) {
        changed = true;
        failures.put(new FailureKey(unit, hash), failure);
    }

    void removeFailure(FullGuid unit, PhotoHash hash) {
        if (failures.remove(new FailureKey(unit, hash)))
            changed = true;
    }

    private List<FailureKey> failureKeys(FullGuid unit) {
        var result = new ArrayList<FailureKey>();
        for (var key = failures.higherKey(new FailureKey(unit, PhotoHash.LOWEST)); key != null
                && key.unit.equals(unit); key = failures.higherKey(key))
            result.add(key);
        return result;
    }

    List<PhotoFailureProto> failures(FullGuid unit) {
        return failureKeys(unit).stream().map(failures::get).toList();
    }

    void retainFailures(FullGuid unit, Predicate<PhotoHash> exists) {
        for (var key : failureKeys(unit)) {
            if (!exists.test(key.hash))
                removeFailure(unit, key.hash);
        }
    }
}
