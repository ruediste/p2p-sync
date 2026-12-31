package com.github.ruediste.p2psync.photo;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentKindProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoIncomingContentProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoStoredContentProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.TypedBlobPartMap;
import com.google.protobuf.Empty;

/**
 * The full files and display previews on this device, see {@code doc/photos.md}. Not
 * replicated. Each content is stored once, regardless of how many units use it.
 *
 * <p>
 * The units <em>hold</em> the contents they need. These are never removed. All others
 * are the cache: if it becomes too large, those which have not been used for the
 * longest time are removed.
 *
 * <p>
 * Must only be accessed while holding the device lock, as all device state.
 */
public final class PhotoContentStore {
    /** The size of the cache in bytes. */
    static final long DEFAULT_CACHE_LIMIT = 500_000_000;
    /** The largest amount of data to be written by a transaction. */
    static final int MAX_WRITE_BYTES = 1024 * 1024;
    private static final int DATA_PART = 1;
    /** More precise times would change the storage each time a photo is viewed. */
    private static final long LAST_USE_PRECISION_MILLIS = 60_000;

    public enum Kind {
        /** The full file. Its hash is the one used as key. */
        FULL(PhotoContentKindProto.PHOTO_CONTENT_FULL),
        /** A JPEG file with a reduced size. */
        DISPLAY(PhotoContentKindProto.PHOTO_CONTENT_DISPLAY);

        private final PhotoContentKindProto proto;

        Kind(PhotoContentKindProto proto) {
            this.proto = proto;
        }

        PhotoContentKindProto toProto() {
            return proto;
        }

        /** @throws IllegalArgumentException if the value is unknown */
        static Kind fromProto(PhotoContentKindProto proto) {
            for (var kind : values()) {
                if (kind.proto == proto)
                    return kind;
            }
            throw new IllegalArgumentException("Unknown kind " + proto);
        }
    }

    /** @param fullHash the hash of the full file, also for the display preview */
    record Key(PhotoHash fullHash, Kind kind) {
        static final KeyType<Key> TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return PhotoHash.LENGTH + 1;
            }

            @Override
            public ByteBuffer serialize(Key value) {
                var buffer = ByteBuffer.allocate(keySize());
                value.writeTo(buffer);
                return buffer.flip();
            }

            @Override
            public Key deserialize(ByteBuffer buffer) {
                return from(buffer);
            }
        };

        private void writeTo(ByteBuffer buffer) {
            fullHash.writeTo(buffer);
            buffer.put((byte) kind.ordinal());
        }

        private static Key from(ByteBuffer buffer) {
            return new Key(PhotoHash.from(buffer), Kind.values()[buffer.get()]);
        }
    }

    /** Sorted by the last use. */
    private record CacheKey(long lastUse, Key content) {
        static final KeyType<CacheKey> TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return Long.BYTES + Key.TYPE.keySize();
            }

            @Override
            public ByteBuffer serialize(CacheKey value) {
                var buffer = ByteBuffer.allocate(keySize()).putLong(value.lastUse ^ Long.MIN_VALUE);
                value.content.writeTo(buffer);
                return buffer.flip();
            }

            @Override
            public CacheKey deserialize(ByteBuffer buffer) {
                return new CacheKey(buffer.getLong() ^ Long.MIN_VALUE, Key.from(buffer));
            }
        };
    }

    /** Sorted by the unit. */
    record HeldKey(FullGuid unit, Key content) {
        static final KeyType<HeldKey> TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return FullGuid.LENGTH + Key.TYPE.keySize();
            }

            @Override
            public ByteBuffer serialize(HeldKey value) {
                var buffer = ByteBuffer.allocate(keySize()).put(value.unit.bytes());
                value.content.writeTo(buffer);
                return buffer.flip();
            }

            @Override
            public HeldKey deserialize(ByteBuffer buffer) {
                var unit = new byte[FullGuid.LENGTH];
                buffer.get(unit);
                return new HeldKey(FullGuid.fromBytes(unit), Key.from(buffer));
            }
        };
    }

    private static final BlobPartMap.Config<Key> CONTENTS_CONFIG = new BlobPartMap.Config<>(Area.META, Key.TYPE);
    private static final BTreeConfig<CacheKey, Long> CACHE_CONFIG = BTreeConfig.create(Area.META, CacheKey.TYPE,
            BTreeConfig.valueType(DataStorage.LONG_SERIALIZER));
    private static final BTreeConfig<HeldKey, Empty> HELD_CONFIG = BTreeConfig.create(Area.META, HeldKey.TYPE,
            Empty.parser());
    private static final BlobPartMap.Config<Long> INCOMING_CONFIG = new BlobPartMap.Config<>(Area.META,
            KeyType.longs());

    /**
     * By the hash and kind. Part 0 describes the content, part 1 is the data.
     */
    private final TypedBlobPartMap<Key, PhotoStoredContentProto> contents;
    /** The contents no unit holds, with their size. */
    private final BTree<CacheKey, Long> cache;
    private final BTree<HeldKey, Empty> held;
    /** By a temporary number. Part 1 is the data written so far. */
    private final TypedBlobPartMap<Long, PhotoIncomingContentProto> incoming;
    private long cacheSize;
    private long lastIncoming;

    private final DataStorage storage;
    private long savedOffset;
    private boolean changed;
    private long cacheLimit = DEFAULT_CACHE_LIMIT;

    public PhotoContentStore(DataStorage storage) {
        this.storage = storage;
        contents = new TypedBlobPartMap<>(storage, CONTENTS_CONFIG, PhotoStoredContentProto.parser());
        cache = new BTree<>(storage, CACHE_CONFIG, 0);
        held = new BTree<>(storage, HELD_CONFIG, 0);
        incoming = new TypedBlobPartMap<>(storage, INCOMING_CONFIG, PhotoIncomingContentProto.parser());
    }

    /** @param offset returned by {@link #save}, 0 for an empty store */
    public void load(long offset) {
        savedOffset = offset;
        changed = false;
        if (offset == 0)
            return;
        var root = storage.readBlock(offset, RootBlock.TYPE);
        contents.setRootOffset(root.contents.blockOffset);
        cache.rootOffset = root.cache.blockOffset;
        held.rootOffset = root.held.blockOffset;
        incoming.setRootOffset(root.incoming.blockOffset);
        cacheSize = root.cacheSize.value;
        lastIncoming = root.lastIncoming.value;
    }

    /** Returns the offset of the root block. */
    public long save() {
        if (changed) {
            var root = new RootBlock();
            root.contents.blockOffset = contents.rootOffset();
            root.cache.blockOffset = cache.rootOffset;
            root.held.blockOffset = held.rootOffset;
            root.incoming.blockOffset = incoming.rootOffset();
            root.cacheSize.value = cacheSize;
            root.lastIncoming.value = lastIncoming;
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

        final RefSlot contents = refSlot(CONTENTS_CONFIG);
        final RefSlot cache = refSlot(CACHE_CONFIG);
        final RefSlot held = refSlot(HELD_CONFIG);
        final RefSlot incoming = refSlot(INCOMING_CONFIG);
        final LongSlot cacheSize = longSlot();
        final LongSlot lastIncoming = longSlot();

        @Override
        public BlockType<RootBlock> getBlockType() {
            return TYPE;
        }
    }

    // ------------------------------------------------------------------
    // Contents
    // ------------------------------------------------------------------

    public boolean contains(PhotoHash fullHash, Kind kind) {
        return contents.containsObject(new Key(fullHash, kind));
    }

    /** @throws NoSuchElementException if this device does not have the content */
    public long size(PhotoHash fullHash, Kind kind) {
        return contents.length(new Key(fullHash, kind), DATA_PART);
    }

    /** The number of units holding the content, 0 if it is only in the cache or missing. */
    int holdings(PhotoHash fullHash, Kind kind) {
        var content = contents.readObject(new Key(fullHash, kind));
        return content == null ? 0 : content.getHoldings();
    }

    /** Returns less data at the end. See {@link #size}. */
    public byte[] read(PhotoHash fullHash, Kind kind, long offset, int length) {
        return contents.read(new Key(fullHash, kind), DATA_PART, offset, length);
    }

    /**
     * Whether {@link #use} would change something.
     *
     * @param time in milliseconds since 1970-01-01
     */
    boolean needsUse(PhotoHash fullHash, Kind kind, long time) {
        var content = contents.readObject(new Key(fullHash, kind));
        return content != null && content.getHoldings() == 0
                && time - content.getLastUse() > LAST_USE_PRECISION_MILLIS;
    }

    /** Has to be called when a content is viewed, so it remains in the cache. */
    void use(PhotoHash fullHash, Kind kind, long time) {
        if (!needsUse(fullHash, kind, time))
            return;
        var key = new Key(fullHash, kind);
        var content = contents.readObject(key);
        changed = true;
        cache.remove(new CacheKey(content.getLastUse(), key));
        cache.put(new CacheKey(time, key), content.getSize());
        contents.writeObject(key, content.toBuilder().setLastUse(time).build());
    }

    /** The total size of the contents which are not held, in bytes. */
    public long cacheSize() {
        return cacheSize;
    }

    /** Removes contents of the cache if necessary. */
    void setCacheLimit(long bytes) {
        cacheLimit = bytes;
        limitCache();
    }

    /** Like {@link #setCacheLimit}, without removing anything yet. */
    public void initializeCacheLimit(long bytes) {
        cacheLimit = bytes;
    }

    private void addToCache(Key key, PhotoStoredContentProto content) {
        cache.put(new CacheKey(content.getLastUse(), key), content.getSize());
        cacheSize += content.getSize();
    }

    private void removeFromCache(Key key, PhotoStoredContentProto content) {
        cache.remove(new CacheKey(content.getLastUse(), key));
        cacheSize -= content.getSize();
    }

    private void limitCache() {
        while (cacheSize > cacheLimit) {
            changed = true;
            var first = cache.higherKey(null);
            cacheSize -= cache.get(first);
            cache.remove(first);
            contents.remove(first.content);
        }
    }

    // ------------------------------------------------------------------
    // Holding
    // ------------------------------------------------------------------

    public boolean isHeld(FullGuid unit, PhotoHash fullHash, Kind kind) {
        return held.contains(new HeldKey(unit, new Key(fullHash, kind)));
    }

    /**
     * Lets a unit hold a content, so it is not removed.
     *
     * @throws NoSuchElementException if this device does not have the content
     */
    void hold(FullGuid unit, PhotoHash fullHash, Kind kind) {
        if (isHeld(unit, fullHash, kind))
            return;
        var key = new Key(fullHash, kind);
        var content = contents.readObject(key);
        if (content == null)
            throw new NoSuchElementException("No content " + key);
        changed = true;
        if (content.getHoldings() == 0)
            removeFromCache(key, content);
        contents.writeObject(key, content.toBuilder().setHoldings(content.getHoldings() + 1).build());
        held.put(new HeldKey(unit, key), Empty.getDefaultInstance());
    }

    /**
     * Ends the holding of a unit. If no other unit holds the content, it becomes part
     * of the cache.
     *
     * @param remove whether to remove it instead
     */
    void release(FullGuid unit, PhotoHash fullHash, Kind kind, boolean remove) {
        var key = new Key(fullHash, kind);
        if (!held.remove(new HeldKey(unit, key)))
            return;
        changed = true;
        var content = contents.readObject(key);
        var released = content.toBuilder().setHoldings(content.getHoldings() - 1).build();
        if (released.getHoldings() == 0 && remove) {
            contents.remove(key);
            return;
        }
        contents.writeObject(key, released);
        if (released.getHoldings() == 0) {
            addToCache(key, released);
            limitCache();
        }
    }

    /** Removes a content no unit holds from the cache. */
    void removeCached(PhotoHash fullHash, Kind kind) {
        var key = new Key(fullHash, kind);
        var content = contents.readObject(key);
        if (content == null || content.getHoldings() > 0)
            return;
        changed = true;
        removeFromCache(key, content);
        contents.remove(key);
    }

    /**
     * Removes damaged content, whether it is held or not.
     *
     * @return the units which have been holding it
     */
    List<FullGuid> removeDamaged(PhotoHash fullHash, Kind kind) {
        var key = new Key(fullHash, kind);
        var units = heldUnits().stream().filter(unit -> held.contains(new HeldKey(unit, key))).toList();
        units.forEach(unit -> release(unit, fullHash, kind, true));
        removeCached(fullHash, kind);
        return units;
    }

    /** The units holding at least one content. */
    List<FullGuid> heldUnits() {
        var result = new ArrayList<FullGuid>();
        var highest = new byte[PhotoHash.LENGTH];
        java.util.Arrays.fill(highest, (byte) 0xFF);
        var last = new Key(PhotoHash.fromBytes(highest), Kind.DISPLAY);
        for (var key = held.higherKey(null); key != null; key = held.higherKey(new HeldKey(key.unit, last)))
            result.add(key.unit);
        return result;
    }

    /** The contents without holdings, the longest unused first. */
    List<Key> cached() {
        var result = new ArrayList<Key>();
        for (var key = cache.higherKey(null); key != null; key = cache.higherKey(key))
            result.add(key.content);
        return result;
    }

    /**
     * The next contents held by a unit.
     *
     * @param after the previous one, {@code null} for the first
     */
    List<Key> held(FullGuid unit, Key after, int maxCount) {
        var result = new ArrayList<Key>();
        var key = held.higherKey(new HeldKey(unit, after == null ? new Key(PhotoHash.LOWEST, Kind.FULL) : after));
        for (; key != null && key.unit.equals(unit) && result.size() < maxCount; key = held.higherKey(key))
            result.add(key.content);
        return result;
    }

    // ------------------------------------------------------------------
    // Incoming
    // ------------------------------------------------------------------

    /**
     * Starts receiving content.
     *
     * @return the number to be used for the other methods
     */
    long startIncoming(PhotoIncomingContentProto description) {
        changed = true;
        incoming.writeObject(++lastIncoming, description);
        incoming.write(lastIncoming, DATA_PART, 0, new byte[0]);
        return lastIncoming;
    }

    /** What is being received, {@code null} if it has been completed or discarded. */
    PhotoIncomingContentProto incoming(long id) {
        return incoming.readObject(id);
    }

    /** The next content being received, {@code null} at the end. */
    Long nextIncoming(Long after) {
        return incoming.higherKey(after);
    }

    /** The number of bytes received. */
    long incomingSize(long id) {
        return incoming.length(id, DATA_PART);
    }

    byte[] readIncoming(long id, long offset, int length) {
        return incoming.read(id, DATA_PART, offset, length);
    }

    /** Appends up to {@link #MAX_WRITE_BYTES}. */
    void append(long id, byte[] data) {
        changed = true;
        incoming.write(id, DATA_PART, incomingSize(id), data, incoming.readObject(id).getSize());
    }

    void discardIncoming(long id) {
        if (incoming.remove(id))
            changed = true;
    }

    /**
     * Makes received content available. The caller has to verify it before. The data is
     * not copied. It is removed if this device has the same content already.
     *
     * @param holder  the unit holding it, {@code null} if it is only cached
     * @param lastUse determines how long it remains in the cache
     */
    void completeIncoming(long id, PhotoHash fullHash, FullGuid holder, long lastUse) {
        changed = true;
        var key = new Key(fullHash, Kind.fromProto(incoming.readObject(id).getKind()));
        if (!contents.containsObject(key)) {
            contents.copyFrom(incoming, id, DATA_PART, key, DATA_PART);
            var content = PhotoStoredContentProto.newBuilder().setSize(incomingSize(id)).setLastUse(lastUse).build();
            contents.writeObject(key, content);
            addToCache(key, content);
        }
        incoming.remove(id);
        if (holder != null)
            hold(holder, fullHash, key.kind);
        limitCache();
    }

    /** They cannot be continued after a restart. */
    public void removeUnfinishedImports() {
        for (Long id = incoming.higherKey(null); id != null; id = incoming.higherKey(id)) {
            if (incoming.readObject(id).getSha256().isEmpty())
                discardIncoming(id);
        }
    }
}
