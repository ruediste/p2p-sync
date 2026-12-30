package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;

import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * A {@link BlobMap} with several numbered parts per key. Each part is a
 * separate blob. See {@link TypedBlobPartMap} for maps with a protobuf object
 * in part 0.
 */
public sealed class BlobPartMap<K> implements Iterable<K> permits TypedBlobPartMap {
    public static final int MAX_PART_NUMBER = 0xFFFF;

    /** @param part from 0 to {@link BlobPartMap#MAX_PART_NUMBER} */
    record PartKey<K>(K key, int part) {
        public PartKey {
            if (part < 0 || part > MAX_PART_NUMBER)
                throw new IllegalArgumentException("Invalid part number " + part);
        }
    }

    private record PartKeyType<K>(KeyType<K> keyType) implements KeyType<PartKey<K>> {
        @Override
        public int keySize() {
            return keyType.keySize() + Short.BYTES;
        }

        @Override
        public ByteBuffer serialize(PartKey<K> value) {
            return ByteBuffer.allocate(keySize()).put(keyType.serialize(value.key)).putShort((short) value.part)
                    .flip();
        }

        @Override
        public PartKey<K> deserialize(ByteBuffer buffer) {
            byte[] key = new byte[keyType.keySize()];
            buffer.get(key);
            return new PartKey<>(keyType.deserialize(ByteBuffer.wrap(key)), Short.toUnsignedInt(buffer.getShort()));
        }
    }

    /** The configuration of the tree containing the parts. */
    public static final class Config<K> extends BlobMap.Config<PartKey<K>> {
        /** The type of the keys without the part number. */
        final KeyType<K> mapKeyType;

        public Config(Area area, KeyType<K> keyType) {
            super(area, new PartKeyType<>(keyType));
            mapKeyType = keyType;
        }
    }

    private final BlobMap<PartKey<K>> blobs;

    public BlobPartMap(DataStorage storage, Config<K> config) {
        blobs = new BlobMap<>(storage, config);
    }

    public long rootOffset() {
        return blobs.rootOffset();
    }

    public void setRootOffset(long rootOffset) {
        blobs.setRootOffset(rootOffset);
    }

    /** Whether the given part exists. */
    public boolean contains(K key, int part) {
        return blobs.contains(new PartKey<>(key, part));
    }

    /** See {@link BlobMap#length(Object)}. */
    public long length(K key, int part) {
        return blobs.length(new PartKey<>(key, part));
    }

    /** See {@link BlobMap#read(Object, long, int)}. */
    public byte[] read(K key, int part, long offset, int length) {
        return blobs.read(new PartKey<>(key, part), offset, length);
    }

    /** See {@link BlobMap#read(Object, Parser)}. */
    <T extends MessageLite> T read(K key, int part, Parser<T> parser) {
        return blobs.read(new PartKey<>(key, part), parser);
    }

    /** See {@link BlobMap#write(Object, long, byte[])}. */
    public void write(K key, int part, long offset, byte[] data) {
        blobs.write(new PartKey<>(key, part), offset, data);
    }

    /** See {@link BlobMap#write(Object, long, byte[], long)}. */
    public void write(K key, int part, long offset, byte[] data, long expectedLength) {
        blobs.write(new PartKey<>(key, part), offset, data, expectedLength);
    }

    /** See {@link BlobMap#write(Object, MessageLite)}. */
    void write(K key, int part, MessageLite object) {
        blobs.write(new PartKey<>(key, part), object);
    }

    /**
     * The numbers of the existing parts of a key in ascending order, empty if there
     * are none.
     */
    public List<Integer> parts(K key) {
        var result = new ArrayList<Integer>();
        var iterator = blobs.iterator(new PartKey<>(key, 0));
        while (iterator.hasNext()) {
            PartKey<K> partKey = iterator.next();
            if (!partKey.key.equals(key))
                break;
            result.add(partKey.part);
        }
        return result;
    }

    /** Removes a single part. Returns false if it does not exist. */
    public boolean remove(K key, int part) {
        return blobs.remove(new PartKey<>(key, part));
    }

    /** Removes all parts of a key. Returns false if there are none. */
    public boolean remove(K key) {
        var parts = parts(key);
        parts.forEach(part -> remove(key, part));
        return !parts.isEmpty();
    }

    /** See {@link FileContent#copyFrom}. */
    void copyTo(K key, int part, long sourceOffset, long length, FileContent target, ShortGuid file, long offset) {
        target.copyFrom(blobs, new PartKey<>(key, part), sourceOffset, length, file, offset);
    }

    /**
     * Copies a single part, see {@link BlobMap#copyFrom(BlobMap, Object, Object)}.
     */
    public <S> void copyFrom(BlobPartMap<S> source, S sourceKey, int sourcePart, K targetKey, int targetPart) {
        blobs.copyFrom(source.blobs, new PartKey<>(sourceKey, sourcePart), new PartKey<>(targetKey, targetPart));
    }

    /**
     * Copies all parts of a key, replacing all parts of the target key. The data of
     * larger parts is shared, not copied.
     *
     * @throws NoSuchElementException if the source does not contain the key
     */
    @SuppressWarnings("unlikely-arg-type")
    public <S> void copyFrom(BlobPartMap<S> source, S sourceKey, K targetKey) {
        var parts = source.parts(sourceKey);
        if (parts.isEmpty())
            throw new NoSuchElementException("No parts with key " + sourceKey);
        if (source == this && sourceKey.equals(targetKey))
            return;
        remove(targetKey);
        for (int part : parts)
            copyFrom(source, sourceKey, part, targetKey, part);
    }

    /**
     * The greatest key less than the given one, or the last key if {@code key} is
     * {@code null}. Returns {@code null} if there is none. Allows processing the
     * keys in descending order, and modifying the map in between.
     */
    public K lowerKey(K key) {
        PartKey<K> result = blobs.lowerKey(key == null ? null : new PartKey<>(key, 0));
        return result == null ? null : result.key;
    }

    /**
     * The smallest key greater than the given one, or the first key if {@code key}
     * is {@code null}. Returns {@code null} if there is none. Allows processing the
     * keys in ascending order, and modifying the map in between.
     */
    public K higherKey(K key) {
        var iterator = key == null ? blobs.iterator() : blobs.iterator(new PartKey<>(key, MAX_PART_NUMBER));
        while (iterator.hasNext()) {
            K result = iterator.next().key;
            if (!result.equals(key))
                return result;
        }
        return null;
    }

    /**
     * The keys with at least one part in ascending order. The map must not be
     * modified while iterating.
     */
    @Override
    public Iterator<K> iterator() {
        var partKeys = blobs.iterator();
        return new Iterator<>() {
            private K next = advance(null);

            private K advance(K previous) {
                while (partKeys.hasNext()) {
                    K key = partKeys.next().key;
                    if (!key.equals(previous))
                        return key;
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public K next() {
                if (next == null)
                    throw new NoSuchElementException();
                K result = next;
                next = advance(result);
                return result;
            }
        };
    }
}
