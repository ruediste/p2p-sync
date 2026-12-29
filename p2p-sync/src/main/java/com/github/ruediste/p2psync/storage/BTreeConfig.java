package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import com.github.ruediste.p2psync.storage.BTree.NodeBlock;
import com.github.ruediste.p2psync.storage.BTree.Storage;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * Service for managing B-Trees within the data storage system. The tree
 * follows the B-Tree implementation of BTRFS.
 *
 * <p/>
 * A tree is a copy-on-write B+ tree with variable sized values. Keys have a
 * fixed serialized size per tree. Internal nodes only store keys and child
 * pointers, leaves store the actual key/value pairs. All keys of a node are
 * sorted in ascending (unsigned lexicographic serialized-byte) order and each
 * child pointer holds the smallest key reachable in the child's subtree.
 *
 * <p/>
 * Modifications copy existing tree blocks, but may overwrite blocks modified in
 * the current transaction. Blocks are managed through {@link Storage}.
 * A {@link BTree} therefore references the root of a
 * particular version of the tree; the caller is responsible for persisting the
 * root offset. Entries declare their outgoing block references through their
 * {@link BlockType}; those references are owned by the leaf blocks.
 */
public class BTreeConfig<K, V> {

    static final int HEADER_SIZE = 5; // nritems (4) + level (1)
    static final int NODE_PTR_EXTRA = 8; // blockptr (8)

    /** Largest value that fits into a leaf block next to one item. */
    static int maxLeafValueSize(int blockSize, int keySize) {
        return blockSize - HEADER_SIZE - keySize - 2 * Integer.BYTES;
    }

    public final KeyType<K> keyType;
    public final ValueType<? super K, V> valueType;
    public final int keySize;
    /**
     * If true, the tree nodes are exclusive blocks (see
     * {@link BlockType#exclusive})
     */
    public final boolean exclusive;

    public final BlockType<NodeBlock> blockType;
    public final Area area;

    public static final ValueType<Object, byte[]> BYTE_ARRAY_VALUE_TYPE = valueType(new BinarySerializer<byte[]>() {
        @Override
        public ByteBuffer serialize(byte[] value) {
            return ByteBuffer.wrap(value);
        }

        @Override
        public byte[] deserialize(ByteBuffer buffer) {
            byte[] result = new byte[buffer.remaining()];
            buffer.get(result);
            return result;
        }
    });

    public interface ValueType<K, V> {
        ByteBuffer serialize(K key, V value);

        V deserialize(K key, ByteBuffer buffer);

        List<BlockRef> getReferencedBlocks(K key, V value, DataStorage storage);

        static ValueType<Object, Long> blockRef(BTreeConfig<?, ?> treeConfig) {
            return blockRef(treeConfig.blockType);
        }

        static ValueType<Object, Long> blockRef(BlockType<?> blockType) {
            return new ValueType<>() {
                @Override
                public ByteBuffer serialize(Object key, Long value) {
                    ByteBuffer buffer = ByteBuffer.allocate(Long.BYTES);
                    buffer.putLong(value);
                    buffer.flip();
                    return buffer;
                }

                @Override
                public Long deserialize(Object key, ByteBuffer buffer) {
                    if (buffer.remaining() != Long.BYTES)
                        throw new IllegalArgumentException(
                                "Expected " + Long.BYTES + " key bytes, got " + buffer.remaining());
                    return buffer.getLong();
                }

                @Override
                public List<BlockRef> getReferencedBlocks(Object key, Long value, DataStorage storage) {
                    return List.of(new BlockRef(value, blockType));
                }
            };
        }
    }

    public static <V> ValueType<Object, V> valueType(BlockType<V> blockType) {
        return new ValueType<>() {
            @Override
            public ByteBuffer serialize(Object key, V value) {
                return blockType.serialize(value);
            }

            @Override
            public V deserialize(Object key, ByteBuffer buffer) {
                return blockType.deserialize(buffer);
            }

            @Override
            public List<BlockRef> getReferencedBlocks(Object key, V value, DataStorage storage) {
                return blockType.getReferencedBlocks(value, storage);
            }
        };
    }

    /** Value type for values without block references. */
    public static <V> ValueType<Object, V> valueType(BinarySerializer<V> serializer) {
        return new ValueType<>() {
            @Override
            public ByteBuffer serialize(Object key, V value) {
                return serializer.serialize(value);
            }

            @Override
            public V deserialize(Object key, ByteBuffer buffer) {
                return serializer.deserialize(buffer);
            }

            @Override
            public List<BlockRef> getReferencedBlocks(Object key, V value, DataStorage storage) {
                return List.of();
            }
        };
    }

    public interface KeyType<T> extends BinarySerializer<T> {
        int keySize();

        static KeyType<byte[]> bytes(int size) {
            if (size <= 0)
                throw new IllegalArgumentException("Key size must be positive");
            return new ByteArrayKeySerializer(size);
        }

        static KeyType<Long> longs() {
            return new LongKeySerializer();
        }
    }

    private record LongKeySerializer() implements KeyType<Long> {
        @Override
        public int keySize() {
            return Long.BYTES;
        }

        @Override
        public ByteBuffer serialize(Long value) {
            ByteBuffer buffer = ByteBuffer.allocate(Long.BYTES);
            buffer.putLong(value);
            buffer.flip();
            return buffer;
        }

        @Override
        public Long deserialize(ByteBuffer buffer) {
            if (buffer.remaining() != Long.BYTES)
                throw new IllegalArgumentException("Expected " + Long.BYTES + " key bytes, got " + buffer.remaining());
            return buffer.getLong();
        }
    }

    private record ByteArrayKeySerializer(int keySize) implements KeyType<byte[]> {
        @Override
        public ByteBuffer serialize(byte[] value) {
            if (value.length != keySize)
                throw new IllegalArgumentException("Expected " + keySize + " key bytes, got " + value.length);
            return ByteBuffer.wrap(value);
        }

        @Override
        public byte[] deserialize(ByteBuffer buffer) {
            if (buffer.remaining() != keySize)
                throw new IllegalArgumentException("Expected " + keySize + " key bytes, got " + buffer.remaining());
            byte[] result = new byte[keySize];
            buffer.get(result);
            return result;
        }
    }

    /**
     * @param usedBytes bytes occupied by header, items and (for leaves) values
     */
    record NodeInfo(int level, int itemCount, long usedBytes) {
    }

    public static <K, V> BlockType<NodeBlock> blockType(KeyType<K> keySerializer,
            DataStorage.Area area, ValueType<? super K, V> valueType) {
        return blockType(keySerializer, area, false, valueType);
    }

    public static <K, V> BlockType<NodeBlock> blockType(KeyType<K> keySerializer,
            DataStorage.Area area, boolean exclusive, ValueType<? super K, V> valueType) {
        int keySize = keySerializer.keySize();
        return new BTree.NodeBlockType(area, exclusive, keySize) {
            @Override
            public List<BlockRef> getReferencedBlocks(NodeBlock value, DataStorage storage) {
                if (value.data.length < HEADER_SIZE)
                    throw new IllegalArgumentException("B-tree block is shorter than its header");
                ByteBuffer buffer = BTree.wrap(value.data);
                int itemCount = buffer.getInt();
                int level = Byte.toUnsignedInt(buffer.get());
                if (itemCount < 0)
                    throw new IllegalArgumentException("Negative B-tree item count");
                if (level == 0) {
                    int itemSize = keySize + 8;
                    if (HEADER_SIZE + (long) itemCount * itemSize > value.data.length)
                        throw new IllegalArgumentException("B-tree leaf items exceed block size");
                    List<BlockRef> references = new ArrayList<>();
                    for (int index = 0; index < itemCount; index++) {
                        int itemOffset = HEADER_SIZE + index * itemSize;
                        int dataOffset = buffer.getInt(itemOffset + keySize);
                        int dataSize = buffer.getInt(itemOffset + keySize + 4);
                        K itemKey = keySerializer.deserialize(ByteBuffer.wrap(value.data, itemOffset, keySize).slice());
                        V itemValue = valueType
                                .deserialize(itemKey, ByteBuffer.wrap(value.data, dataOffset, dataSize).slice());
                        references.addAll(valueType.getReferencedBlocks(itemKey, itemValue, storage));
                    }
                    return references;
                }
                int pointerSize = keySize + NODE_PTR_EXTRA;
                if (HEADER_SIZE + (long) itemCount * pointerSize > value.data.length)
                    throw new IllegalArgumentException("B-tree node pointers exceed block size");
                List<BlockRef> references = new ArrayList<>(itemCount);
                for (int index = 0; index < itemCount; index++) {
                    int offset = HEADER_SIZE + index * pointerSize + keySize;
                    long childOffset = buffer.getLong(offset);
                    if (childOffset != 0)
                        references.add(new BlockRef(childOffset, this));
                }
                return references;
            }

            @Override
            public ByteBuffer serialize(NodeBlock value) {
                return ByteBuffer.wrap(value.data);
            }

            @Override
            public NodeBlock deserialize(ByteBuffer buffer) {
                byte[] data = new byte[buffer.remaining()];
                buffer.get(data);
                return new NodeBlock(data, this);
            }

        };
    }

    public static <K, V> BTreeConfig<K, V> create(Area area, KeyType<K> keyType, ValueType<? super K, V> valueType) {
        return new BTreeConfig<>(area, keyType, valueType, false);
    }

    public static <K, V> BTreeConfig<K, V> create(Area area, KeyType<K> keyType, ValueType<? super K, V> valueType,
            boolean exclusive) {
        return new BTreeConfig<>(area, keyType, valueType, exclusive);
    }

    public static <K, V extends MessageLite> BTreeConfig<K, V> create(Area area, KeyType<K> keyType,
            Parser<V> valueType) {
        return new BTreeConfig<>(area, keyType, valueType(valueType), false);
    }

    public BTreeConfig(Area area, KeyType<K> keyType, ValueType<? super K, V> valueType,
            boolean exclusive) {
        this.exclusive = exclusive;
        this.keyType = java.util.Objects.requireNonNull(keyType);
        this.valueType = java.util.Objects.requireNonNull(valueType);
        this.keySize = keyType.keySize();
        this.blockType = blockType(keyType, area, exclusive, valueType);
        this.area = area;
    }

    public static <T extends MessageLite> ValueType<Object, T> valueType(Parser<T> parser) {
        return new ValueType<Object, T>() {

            @Override
            public ByteBuffer serialize(Object key, T value) {
                return ByteBuffer.wrap(value.toByteArray());
            }

            @Override
            public T deserialize(Object key, ByteBuffer buffer) {
                try {
                    return parser.parseFrom(buffer);
                } catch (InvalidProtocolBufferException e) {
                    throw new RuntimeException(e);
                }
            }

            @Override
            public List<BlockRef> getReferencedBlocks(Object key, T value, DataStorage storage) {
                return List.of();
            }

        };
    }
}
