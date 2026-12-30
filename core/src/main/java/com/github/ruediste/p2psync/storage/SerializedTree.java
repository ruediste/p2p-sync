package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.List;

import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;

/**
 * Accesses the entries of a tree in serialized form, without knowing their
 * types. Used to transfer a tree to another device. Trees containing blobs are
 * accessed as {@link BlobPartMap}, so nothing depends on how the blobs are
 * stored. The entries of all other trees have the single part 0. In a
 * {@link FileTree}, the part of a segment is its data. The other trees must not
 * contain values which reference blocks.
 *
 * <p>
 * All keys passed have to be accepted by {@link #isValidKey}.
 */
public abstract sealed class SerializedTree {
    private final int keySize;

    private SerializedTree(int keySize) {
        this.keySize = keySize;
    }

    /** @param slot references the root, and is updated when writing */
    public static SerializedTree create(DataStorage storage, BTreeConfig<?, ?> config, RefSlot slot) {
        if (config instanceof BlobPartMap.Config<?> blobConfig)
            return new Blobs<>(storage, blobConfig, slot);
        if (config instanceof FileTree.Config)
            return new Files(storage, slot);
        return new Entries<>(storage, config, slot);
    }

    /** Whether a key can be used. Its content is hardly checked. */
    public boolean isValidKey(byte[] key) {
        return key.length == keySize;
    }

    /**
     * The key following the given one, or the first one if it is {@code null}.
     * Returns {@code null} if there is none.
     */
    public abstract byte[] higherKey(byte[] key);

    /** The existing parts in ascending order, empty if there is no such key. */
    public abstract List<Integer> parts(byte[] key);

    public abstract long length(byte[] key, int part);

    /** Returns less than requested if the part ends before. */
    public abstract byte[] read(byte[] key, int part, long offset, int length);

    /**
     * Whether data received from another device can be written. Does not consider the
     * existing data.
     */
    public abstract boolean canWrite(byte[] key, int part, long offset, byte[] data, boolean lastOfPart);

    /**
     * Writes data accepted by {@link #canWrite}. A part has to be written without
     * gaps.
     */
    public abstract void write(byte[] key, int part, long offset, byte[] data);

    private static byte[] bytes(ByteBuffer buffer) {
        byte[] result = new byte[buffer.remaining()];
        buffer.get(result);
        return result;
    }

    private static <K> K parse(KeyType<K> type, byte[] key) {
        return key == null ? null : type.deserialize(ByteBuffer.wrap(key));
    }

    private static <K> byte[] serialize(KeyType<K> type, K key) {
        return key == null ? null : bytes(type.serialize(key));
    }

    private static final class Entries<K, V> extends SerializedTree {
        private final BTree<K, V> tree;
        private final BTreeConfig<K, V> config;
        private final RefSlot slot;
        private final int maxValueSize;

        Entries(DataStorage storage, BTreeConfig<K, V> config, RefSlot slot) {
            super(config.keySize);
            this.config = config;
            this.slot = slot;
            tree = new BTree<>(storage, config, slot.blockOffset);
            maxValueSize = BTreeConfig.maxLeafValueSize(storage.blockSize(config.area), config.keySize);
        }

        @Override
        public byte[] higherKey(byte[] key) {
            return serialize(config.keyType, tree.higherKey(parse(config.keyType, key)));
        }

        @Override
        public List<Integer> parts(byte[] key) {
            return tree.contains(parse(config.keyType, key)) ? List.of(0) : List.of();
        }

        private byte[] value(byte[] key) {
            K parsed = parse(config.keyType, key);
            return bytes(config.valueType.serialize(parsed, tree.get(parsed)));
        }

        @Override
        public long length(byte[] key, int part) {
            return value(key).length;
        }

        @Override
        public byte[] read(byte[] key, int part, long offset, int length) {
            byte[] value = value(key);
            if (offset != 0 || length < value.length)
                throw new IllegalArgumentException("A value can only be read as a whole");
            return value;
        }

        @Override
        public boolean canWrite(byte[] key, int part, long offset, byte[] data, boolean lastOfPart) {
            if (part != 0 || offset != 0 || !lastOfPart || data.length > maxValueSize)
                return false;
            try {
                // the value types do not use the key
                V value = config.valueType.deserialize(null, ByteBuffer.wrap(data));
                return config.valueType.serialize(null, value).remaining() <= maxValueSize;
            } catch (RuntimeException e) {
                return false; // malformed
            }
        }

        @Override
        public void write(byte[] key, int part, long offset, byte[] data) {
            K parsed = parse(config.keyType, key);
            tree.put(parsed, config.valueType.deserialize(parsed, ByteBuffer.wrap(data)));
            slot.blockOffset = tree.rootOffset;
        }
    }

    private static final class Blobs<K> extends SerializedTree {
        private final BlobPartMap<K> map;
        private final KeyType<K> keyType;
        private final RefSlot slot;

        Blobs(DataStorage storage, BlobPartMap.Config<K> config, RefSlot slot) {
            super(config.mapKeyType.keySize());
            keyType = config.mapKeyType;
            this.slot = slot;
            map = new BlobPartMap<>(storage, config);
            map.setRootOffset(slot.blockOffset);
        }

        @Override
        public byte[] higherKey(byte[] key) {
            return serialize(keyType, map.higherKey(parse(keyType, key)));
        }

        @Override
        public List<Integer> parts(byte[] key) {
            return map.parts(parse(keyType, key));
        }

        @Override
        public long length(byte[] key, int part) {
            return map.length(parse(keyType, key), part);
        }

        @Override
        public byte[] read(byte[] key, int part, long offset, int length) {
            return map.read(parse(keyType, key), part, offset, length);
        }

        @Override
        public boolean canWrite(byte[] key, int part, long offset, byte[] data, boolean lastOfPart) {
            // an empty chunk is only useful if the part is empty
            return part >= 0 && part <= BlobPartMap.MAX_PART_NUMBER && offset >= 0
                    && (data.length > 0 || offset == 0 && lastOfPart);
        }

        @Override
        public void write(byte[] key, int part, long offset, byte[] data) {
            map.write(parse(keyType, key), part, offset, data);
            slot.blockOffset = map.rootOffset();
        }
    }

    private static final class Files extends SerializedTree {
        private final BTree<byte[], byte[]> tree;
        private final FileContent content;
        private final RefSlot slot;
        private final int maxValueSize;

        Files(DataStorage storage, RefSlot slot) {
            super(FileTree.CONFIG.keySize);
            this.slot = slot;
            tree = new BTree<>(storage, FileTree.CONFIG, slot.blockOffset);
            content = new FileContent(storage, tree);
            maxValueSize = BTreeConfig.maxLeafValueSize(storage.blockSize(FileTree.CONFIG.area),
                    FileTree.CONFIG.keySize);
        }

        @Override
        public boolean isValidKey(byte[] key) {
            return FileTree.isValidKey(key);
        }

        @Override
        public byte[] higherKey(byte[] key) {
            return tree.higherKey(key);
        }

        @Override
        public List<Integer> parts(byte[] key) {
            return tree.contains(key) ? List.of(0) : List.of();
        }

        @Override
        public long length(byte[] key, int part) {
            byte[] value = tree.get(key);
            return FileTree.isDataKey(key) ? FileContent.segmentLength(value) : value.length;
        }

        @Override
        public byte[] read(byte[] key, int part, long offset, int length) {
            byte[] value = tree.get(key);
            if (FileTree.isDataKey(key))
                return content.readSegment(value, Math.toIntExact(offset), length);
            if (offset != 0 || length < value.length)
                throw new IllegalArgumentException("A value can only be read as a whole");
            return value;
        }

        @Override
        public boolean canWrite(byte[] key, int part, long offset, byte[] data, boolean lastOfPart) {
            if (part != 0)
                return false;
            if (!FileTree.isDataKey(key))
                return offset == 0 && lastOfPart && data.length <= maxValueSize;
            long position = FileTree.offsetOf(key);
            return data.length > 0 && offset >= 0 && position >= 0
                    && position <= FileTree.MAX_FILE_SIZE - data.length
                    && offset <= FileTree.MAX_FILE_SIZE - data.length - position;
        }

        /** The segments created do not have to be the same as those of the source. */
        @Override
        public void write(byte[] key, int part, long offset, byte[] data) {
            if (FileTree.isDataKey(key))
                content.write(FileTree.guidOf(key), FileTree.offsetOf(key) + offset, data);
            else
                tree.put(key, data);
            slot.blockOffset = tree.rootOffset;
        }
    }
}
