package com.github.ruediste.p2psync.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import com.github.ruediste.p2psync.storage.BlockType.BlockInstance;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage.Area;

public abstract class SlotBlock<TSelf> implements BlockInstance<TSelf> {
    private static int checkedListSize(int size) {
        if (size > 0xFFFF)
            throw new IllegalArgumentException("List slot exceeds unsigned 16-bit length");
        return size;
    }

    public static class SlotBlockType<T extends SlotBlock<?>> extends BlockType<T> {
        private Supplier<T> constructor;

        public SlotBlockType(Area area, boolean exclusive, Supplier<T> constructor) {
            super(area, exclusive);
            this.constructor = constructor;
        }

        /** Creates a block with empty references and values. */
        public T newInstance() {
            return constructor.get();
        }

        @Override
        public List<BlockType.BlockRef> getReferencedBlocks(T value, DataStorage storage) {
            return value.slots.stream().flatMap(slot -> slot.getReferencedBlocks(storage).stream()).toList();
        }

        @Override
        public ByteBuffer serialize(T value) {
            int size = value.slots.stream().mapToInt(Slot::serializedSize).sum();
            ByteBuffer buffer = ByteBuffer.allocate(size);
            for (Slot slot : value.slots) {
                slot.serialize(buffer);
            }
            buffer.flip();
            return buffer;
        }

        @Override
        public T deserialize(ByteBuffer buffer) {
            T instance = constructor.get();
            for (Slot slot : instance.slots) {
                slot.deserialize(buffer);
            }
            return instance;
        }
    }

    public static abstract class Slot {
        abstract List<BlockRef> getReferencedBlocks(DataStorage storage);

        abstract void serialize(ByteBuffer buffer);

        abstract int serializedSize();

        abstract void deserialize(ByteBuffer buffer);
    }

    public static class RefSlot extends Slot {
        public long blockOffset;
        public Supplier<BlockType<?>> type;
        /** The tree referenced, empty if it is something else. */
        private Optional<BTreeConfig<?, ?>> treeConfig = Optional.empty();

        public RefSlot() {
        }

        public RefSlot(Supplier<BlockType<?>> type) {
            this.type = type;
        }

        @Override
        List<BlockRef> getReferencedBlocks(DataStorage storage) {
            if (blockOffset == 0)
                return List.of();
            if (type == null)
                throw new IllegalStateException("Reference slot target type must be configured");
            return List.of(new BlockRef(blockOffset, type.get()));
        }

        @Override
        void serialize(ByteBuffer buffer) {
            buffer.putLong(blockOffset);
        }

        @Override
        int serializedSize() {
            return Long.BYTES;
        }

        @Override
        void deserialize(ByteBuffer buffer) {
            blockOffset = buffer.getLong();
        }
    }

    public static class BytesSlot extends Slot {
        public byte[] value = new byte[0];

        @Override
        List<BlockRef> getReferencedBlocks(DataStorage storage) {
            return List.of();
        }

        @Override
        void serialize(ByteBuffer buffer) {
            buffer.putInt(value.length);
            buffer.put(value);
        }

        @Override
        int serializedSize() {
            return Integer.BYTES + value.length;
        }

        @Override
        void deserialize(ByteBuffer buffer) {
            int size = buffer.getInt();
            if (size < 0 || size > buffer.remaining())
                throw new IllegalArgumentException("Invalid byte-slot length: " + size);
            value = new byte[size];
            buffer.get(value);
        }
    }

    public static class IntSlot extends Slot {
        public int value;

        @Override
        List<BlockRef> getReferencedBlocks(DataStorage storage) {
            return List.of();
        }

        @Override
        void serialize(ByteBuffer buffer) {
            buffer.putInt(value);
        }

        @Override
        int serializedSize() {
            return Integer.BYTES;
        }

        @Override
        void deserialize(ByteBuffer buffer) {
            value = buffer.getInt();
        }
    }

    /** Stored as a single byte, 1 for true and 0 for false. */
    public static class BoolSlot extends Slot {
        public boolean value;

        @Override
        List<BlockRef> getReferencedBlocks(DataStorage storage) {
            return List.of();
        }

        @Override
        void serialize(ByteBuffer buffer) {
            buffer.put((byte) (value ? 1 : 0));
        }

        @Override
        int serializedSize() {
            return Byte.BYTES;
        }

        @Override
        void deserialize(ByteBuffer buffer) {
            byte stored = buffer.get();
            if (stored != 0 && stored != 1)
                throw new IllegalArgumentException("Invalid bool slot value: " + stored);
            value = stored == 1;
        }
    }

    public static class UInt16sSlot extends Slot {
        public List<Integer> values = new ArrayList<>();

        @Override
        List<BlockRef> getReferencedBlocks(DataStorage storage) {
            return List.of();
        }

        @Override
        void serialize(ByteBuffer buffer) {
            buffer.putShort((short) checkedListSize(values.size()));
            for (int value : values) {
                buffer.putShort((short) value);
            }
        }

        @Override
        int serializedSize() {
            return Short.BYTES + checkedListSize(values.size()) * Short.BYTES;
        }

        @Override
        void deserialize(ByteBuffer buffer) {
            int size = Short.toUnsignedInt(buffer.getShort());
            if (size > buffer.remaining() / Short.BYTES)
                throw new IllegalArgumentException("Invalid uint16-list slot length: " + size);
            values = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                values.add(Short.toUnsignedInt(buffer.getShort()));
            }
        }
    }

    public static class UInt16Slot extends Slot {
        public int value;

        @Override
        List<BlockRef> getReferencedBlocks(DataStorage storage) {
            return List.of();
        }

        @Override
        void serialize(ByteBuffer buffer) {
            buffer.putShort((short) value);
        }

        @Override
        int serializedSize() {
            return Short.BYTES;
        }

        @Override
        void deserialize(ByteBuffer buffer) {
            value = Short.toUnsignedInt(buffer.getShort());
        }
    }

    public static class LongsSlot extends Slot {
        public List<Long> values = new ArrayList<>();

        @Override
        List<BlockType.BlockRef> getReferencedBlocks(DataStorage storage) {
            return List.of();
        }

        @Override
        void serialize(ByteBuffer buffer) {
            buffer.putShort((short) checkedListSize(values.size()));
            for (long value : values) {
                buffer.putLong(value);
            }
        }

        @Override
        int serializedSize() {
            return Short.BYTES + checkedListSize(values.size()) * Long.BYTES;
        }

        @Override
        void deserialize(ByteBuffer buffer) {
            int size = Short.toUnsignedInt(buffer.getShort());
            if (size > buffer.remaining() / Long.BYTES)
                throw new IllegalArgumentException("Invalid long-list slot length: " + size);
            values = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                values.add(buffer.getLong());
            }
        }
    }

    public static class LongSlot extends Slot {
        public long value;

        @Override
        List<BlockType.BlockRef> getReferencedBlocks(DataStorage storage) {
            return List.of();
        }

        @Override
        void serialize(ByteBuffer buffer) {
            buffer.putLong(value);
        }

        @Override
        int serializedSize() {
            return Long.BYTES;
        }

        @Override
        void deserialize(ByteBuffer buffer) {
            value = buffer.getLong();
        }
    }

    public static class RefsSlot extends Slot {
        public List<Long> blockOffsets = new ArrayList<>();
        public BlockType<?> type;

        public RefsSlot() {
        }

        public RefsSlot(BlockType<?> type) {
            this.type = type;
        }

        @Override
        List<BlockType.BlockRef> getReferencedBlocks(DataStorage storage) {
            if (blockOffsets.stream().noneMatch(offset -> offset != 0))
                return List.of();
            if (type == null)
                throw new IllegalStateException("Reference slot target type must be configured");
            return blockOffsets.stream().filter(offset -> offset != 0)
                    .map(offset -> new BlockType.BlockRef(offset, type)).toList();
        }

        @Override
        void serialize(ByteBuffer buffer) {
            buffer.putShort((short) checkedListSize(blockOffsets.size()));
            for (Long offset : blockOffsets) {
                buffer.putLong(offset);
            }
        }

        @Override
        int serializedSize() {
            return Short.BYTES + Long.BYTES * checkedListSize(blockOffsets.size());
        }

        @Override
        void deserialize(ByteBuffer buffer) {
            int size = Short.toUnsignedInt(buffer.getShort());
            if (size > buffer.remaining() / Long.BYTES)
                throw new IllegalArgumentException("Invalid reference-slot length: " + size);
            blockOffsets = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                blockOffsets.add(buffer.getLong());
            }
        }
    }

    List<Slot> slots = new ArrayList<>();

    /** The serialized size of this block, excluding any area padding. */
    public int serializedSize() {
        return slots.stream().mapToInt(Slot::serializedSize).sum();
    }

    private <T extends Slot> T addSlot(T slot) {
        slots.add(slot);
        return slot;
    }

    protected RefSlot refSlot() {
        return addSlot(new RefSlot());
    }

    /**
     * Adds a slot. Public, so a part of the slots can be defined by another class.
     */
    public RefSlot refSlot(BTreeConfig<?, ?> treeConfig) {
        RefSlot slot = refSlot(treeConfig.blockType);
        slot.treeConfig = Optional.of(treeConfig);
        return slot;
    }

    /**
     * Gives access to the serialized entries of all trees referenced by this block,
     * in the order of the slots. Modifying a tree changes the slot.
     *
     * @throws IllegalStateException if the block also references something else
     */
    public final List<SerializedTree> trees(DataStorage storage) {
        var result = new ArrayList<SerializedTree>();
        for (Slot slot : slots) {
            if (slot instanceof RefSlot ref) {
                BTreeConfig<?, ?> config = ref.treeConfig.orElseThrow(
                        () -> new IllegalStateException("The block does not only reference trees"));
                result.add(SerializedTree.create(storage, config, ref));
            }
        }
        return result;
    }

    /** Adds a slot, see {@link #refSlot(BTreeConfig)}. */
    public RefSlot refSlot(BlockType<?> type) {
        return refSlot(() -> type);
    }

    protected RefSlot refSlot(Supplier<BlockType<?>> type) {
        return addSlot(new RefSlot(type));
    }

    /** Adds a slot, see {@link #refSlot(BTreeConfig)}. */
    public IntSlot intSlot() {
        return addSlot(new IntSlot());
    }

    /** Adds a slot, see {@link #refSlot(BTreeConfig)}. */
    public BoolSlot boolSlot() {
        return addSlot(new BoolSlot());
    }

    /** Adds a slot, see {@link #refSlot(BTreeConfig)}. */
    public SlotBlock.LongSlot longSlot() {
        return addSlot(new SlotBlock.LongSlot());
    }

    protected SlotBlock.RefsSlot refsSlot() {
        return addSlot(new SlotBlock.RefsSlot());
    }

    protected SlotBlock.RefsSlot refsSlot(BlockType<?> type) {
        return addSlot(new SlotBlock.RefsSlot(type));
    }

    /** Adds a slot, see {@link #refSlot(BTreeConfig)}. */
    public BytesSlot bytesSlot() {
        return addSlot(new BytesSlot());
    }

    protected UInt16Slot uint16Slot() {
        return addSlot(new UInt16Slot());
    }

    protected UInt16sSlot uint16sSlot() {
        return addSlot(new UInt16sSlot());
    }

    protected SlotBlock.LongsSlot longsSlot() {
        return addSlot(new SlotBlock.LongsSlot());
    }

}