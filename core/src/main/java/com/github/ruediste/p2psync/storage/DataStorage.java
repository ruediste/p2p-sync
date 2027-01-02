package com.github.ruediste.p2psync.storage;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import com.github.ruediste.p2psync.storage.BlockType.BlockInstance;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.util.Event;

/**
 * A single-file copy-on-write storage system with SYSTEM, META, and DATA areas.
 * It manages block allocation, reference counts, free-space trees, and
 * transaction-local block changes.
 */
public class DataStorage implements Closeable {

    public static final byte[] MAGIC = new byte[] {
            (byte) 0xd6, (byte) 0x1b, (byte) 0x52, (byte) 0xd5, (byte) 0x6d,
            (byte) 0xc6, (byte) 0x7e, (byte) 0x4f, (byte) 0xfd, (byte) 0x40,
            (byte) 0xc6, (byte) 0xd8, (byte) 0xf5, (byte) 0xee, (byte) 0x03, (byte) 0xdb
    };

    /**
     * The version of the format of the file, except for the state of the units. Files of
     * earlier versions have to be migrated when opening them, see {@code doc/data-storage.md}.
     */
    public static final long FORMAT_VERSION = 4;
    public static final int SUPERBLOCK_SIZE = 4096;
    private static final int BLOCK_OFFSET_SIZE = Long.BYTES;

    /** Ref-counted block type holding raw bytes in the given area. */
    public static BlockType<ByteArrayBlock> byteArrayBlockType(Area area) {
        return byteArrayBlockType(area, false);
    }

    /** Block type holding raw bytes without references in the given area. */
    public static BlockType<ByteArrayBlock> byteArrayBlockType(Area area, boolean exclusive) {
        return new BlockType<>(area, exclusive) {
            @Override
            public List<BlockRef> getReferencedBlocks(ByteArrayBlock value, DataStorage storage) {
                return List.of();
            }

            @Override
            public ByteBuffer serialize(ByteArrayBlock value) {
                return ByteBuffer.wrap(value.data);
            }

            @Override
            public ByteArrayBlock deserialize(ByteBuffer buffer) {
                byte[] data = new byte[buffer.remaining()];
                buffer.get(data);
                return new ByteArrayBlock(this, data);
            }
        };
    }

    /** Ref-counted block type holding raw bytes in the {@link Area#DATA} area. */
    public static final BlockType<ByteArrayBlock> BYTE_ARRAY_BLOCK_TYPE = byteArrayBlockType(Area.DATA);

    public static class ByteArrayBlock implements BlockInstance<ByteArrayBlock> {
        final byte[] data;
        private final BlockType<ByteArrayBlock> type;

        /** Creates a block in the {@link Area#DATA} area. */
        public ByteArrayBlock(byte[] data) {
            this(BYTE_ARRAY_BLOCK_TYPE, data);
        }

        public ByteArrayBlock(BlockType<ByteArrayBlock> type, byte[] data) {
            this.type = java.util.Objects.requireNonNull(type);
            this.data = data.clone();
        }

        public byte[] data() {
            return data.clone();
        }

        @Override
        public BlockType<ByteArrayBlock> getBlockType() {
            return type;
        }
    }

    private static class DeferredFreeBlockListBlock {
        /** Offset of this block in the storage, 0 if not yet written */
        long offset;
        long next;
        final List<Long> blockOffsets = new ArrayList<>();

        DeferredFreeBlockListBlock(long next) {
            this.next = next;
        }
    }

    public class BTreeStorage implements BTree.Storage {

        @Override
        public int blockSize(Area area) {
            return DataStorage.this.blockSize(area);
        }

        @Override
        public BTree.NodeBlock readBlock(long blockOffset, BlockType<BTree.NodeBlock> type) {
            return DataStorage.this.readBlock(blockOffset, type);
        }

        @Override
        public long replaceBlock(long blockOffset, BTree.NodeBlock data, RefMode mode) {
            return DataStorage.this.replaceBlock(blockOffset, data, mode, false);
        }

        @Override
        public long writeNewBlock(BTree.NodeBlock data) {
            return DataStorage.this.writeNewBlock(data);
        }

        @Override
        public RefMode childRefMode(long blockOffset, RefMode mode) {
            return DataStorage.this.childRefMode(blockOffset, mode);
        }

        @Override
        public boolean prepareFreeSpace(Area area, int blockCount) {
            return refillFreeBlocks(area, blockCount);
        }
    }

    /**
     * Storage of the free space trees. All their mutations run within
     * {@link DataStorage#mutateFreeTree(Supplier)}, such that blocks freed while a
     * free space tree is being mutated are only added to a free space tree once the
     * outermost mutation completed.
     *
     * <p>
     * Strictly, only the META free space tree requires this: all free space tree
     * nodes are META blocks, so only the META tree could be added to in the middle
     * of one of its own mutations. It is used for all free space trees anyway, so
     * a META tree mutation never runs within the mutation of another free space
     * tree. Otherwise it could use up the free blocks reserved for the outer
     * mutation by {@link #prepareFreeSpace(Area, int)}.
     */
    class FreeTreeBTreeStorage extends BTreeStorage {
        @Override
        public <T> T mutate(Supplier<T> mutation) {
            return mutateFreeTree(mutation);
        }
    }

    public enum Area {
        SYSTEM,
        META,
        DATA
    }

    public static class SuperBlock {
        byte[] magic = new byte[MAGIC.length];
        long version;
        long rootBlock;

        // block sizes have to be here in order to load the root block
        public int dataBlockSize;
        public int metaBlockSize;
        public int systemBlockSize;
    }

    public class RootRefHandle<T extends BlockInstance<T>> {

        public final int id;
        public final BlockType<T> blockType;

        public long blockOffset;

        private RootRefHandle(int id, BlockType<T> blockType) {
            this.id = id;
            this.blockType = blockType;
        }

        public void write(T value) {
            // The root block holds the single reference of the handle. If the current
            // block is shared, it has to be retained.
            blockOffset = replaceBlock(blockOffset, value,
                    blockOffset == 0 ? RefMode.TRANSFER : childRefMode(blockOffset, RefMode.TRANSFER));
        }
    }

    public class RootLongHandle {

        public final int id;
        public long value;

        private RootLongHandle(int id) {
            this.id = id;
        }

    }

    public RootLongHandle getRootLongHandle(int id) {
        if (id < 0 || id > 0xFFFF)
            throw new IllegalArgumentException("RootLongHandle id must be an unsigned 16-bit integer");
        if (rootLongHandles.containsKey(id))
            throw new IllegalStateException("RootLongHandle with id " + id + " already exists");
        var handle = new RootLongHandle(id);
        rootLongHandles.put(id, handle);
        return handle;
    }

    public <T extends BlockInstance<T>> RootRefHandle<T> getRootRefHandle(int id, BlockType<T> blockType) {
        if (id < 0 || id > 0xFFFF)
            throw new IllegalArgumentException("RootRefHandle id must be an unsigned 16-bit integer");
        if (rootRefHandles.containsKey(id))
            throw new IllegalStateException("RootRefHandle with id " + id + " already exists");
        var handle = new RootRefHandle<>(id, blockType);
        rootRefHandles.put(id, handle);
        return handle;
    }

    public static class InfoBlock implements BlockInstance<InfoBlock> {
        static final BlockType<InfoBlock> TYPE = new BlockType<>(Area.SYSTEM, false) {
            @Override
            public List<BlockRef> getReferencedBlocks(InfoBlock value, DataStorage storage) {
                return List.of();
            }

            @Override
            public ByteBuffer serialize(InfoBlock value) {
                return ByteBuffer.allocate(Integer.BYTES).putInt(value.inlineDataThreshold).flip();
            }

            @Override
            public InfoBlock deserialize(ByteBuffer buffer) {
                var value = new InfoBlock();
                value.inlineDataThreshold = buffer.getInt();
                return value;
            }
        };

        private int inlineDataThreshold;

        public int getInlineDataThreshold() {
            return inlineDataThreshold;
        }

        public void setInlineDataThreshold(int inlineDataThreshold) {
            this.inlineDataThreshold = inlineDataThreshold;
        }

        @Override
        public BlockType<InfoBlock> getBlockType() {
            return TYPE;
        }

    }

    public final Event<Void> beforeCommit = new Event<>();

    /**
     * Triggered when {@link #format} initializes a new data file, including when
     * {@link #open} creates a missing or empty file. Fires after the storage
     * structures are set up and before the initial commit: listeners can write the
     * initial content (blocks and root handles), which becomes part of that commit.
     * Listeners must not commit themselves.
     */
    public final Event<Void> newFileInitialized = new Event<>();

    HashMap<Integer, RootRefHandle<?>> rootRefHandles = new HashMap<>();

    private HashMap<Integer, RootLongHandle> rootLongHandles = new HashMap<>();

    RandomAccessFile file;
    private volatile Object requiredLock;

    SuperBlock superBlock;
    RootBlock rootBlock;
    InfoBlock infoBlock;

    /**
     * The deferred free blocks store all blocks which are not used anymore, but
     * have been used in the last transaction. They are persisted to disk and added
     * back to the free space tree at the beginning of the next transaction.
     * 
     * The blocks are stored as a linked list, with each block pointing to the next
     * one. Only the head of the list is kept in memory. The lists are stored in
     * system space.
     * 
     * They are stored in the {@link Area#META} area.
     */
    EnumMap<Area, DeferredFreeBlockListBlock> deferredFreeBlockHeads = new EnumMap<>(Area.class);

    private void initializeDeferredFreeBlockHeads() {
        deferredFreeBlockHeads.clear();
        for (Area area : Area.values()) {
            deferredFreeBlockHeads.put(area, new DeferredFreeBlockListBlock(0));
        }
    }

    EnumMap<Area, TreeSet<Long>> freeBlocks = new EnumMap<>(Area.class);
    {
        for (Area area : Area.values()) {
            freeBlocks.put(area, new TreeSet<>());
        }
    }

    /**
     * Allocated offsets that still need to be removed from their area's free tree.
     */
    EnumMap<Area, HashSet<Long>> pendingFreeTreeRemovals = new EnumMap<>(Area.class);

    /**
     * While removing the {@link #pendingFreeTreeRemovals} from the free trees,
     * callbacks use it to detect in-flight blocks. When they become free during the
     * removal process, they are added to the {@link #putBackBlocksToFreeTree}.
     */
    EnumMap<Area, HashSet<Long>> blocksBeingRemovedFromFreeTree = new EnumMap<>(Area.class);

    /**
     * In-flight blocks that hit zero refs, to reinsert after their removal batch.
     */
    EnumMap<Area, HashSet<Long>> putBackBlocksToFreeTree = new EnumMap<>(Area.class);
    {
        for (Area area : Area.values()) {
            pendingFreeTreeRemovals.put(area, new HashSet<>());
            blocksBeingRemovedFromFreeTree.put(area, new HashSet<>());
            putBackBlocksToFreeTree.put(area, new HashSet<>());
        }
    }

    // Persistent B-trees for free space
    final EnumMap<Area, BTree<byte[], byte[]>> freeSpaceTrees = new EnumMap<>(Area.class);

    /**
     * Offset of the last block that has been added to the {@link #freeBlocks}. Null
     * if no block has been added yet.
     */
    final EnumMap<Area, Long> freeSpaceAllocationOffset = new EnumMap<>(Area.class);

    /**
     * Persistent B-tree for reference counts of blocks.
     * Key: block offset (uint64)
     * Value: reference count (uint64)
     */
    BTree<Long, Long> refCountTree;

    /**
     * An entry in {@link #modifiedBlocks}.
     * 
     * @param data       the block data, or null for direct writes and blocks which
     *                   have never been written
     * @param references the list of block references contained in this block
     */
    record ModifiedBlock(byte[] data, List<BlockRef> references) {
    }

    /**
     * Write-time snapshots of modified blocks. Direct writes retain references
     * with null data; reserved blocks have a null entry until written.
     */
    final HashMap<Long, ModifiedBlock> modifiedBlocks = new HashMap<>();

    /**
     * Committed blocks which have been replaced in {@link RefMode#TRANSFER} mode.
     * Their references have been moved to the new version, so freeing them must not
     * release their references again.
     */
    final HashSet<Long> referencesTransferred = new HashSet<>();

    /**
     * Pending absolute reference counts. Newly allocated blocks are freed
     * immediately when their count becomes zero.
     */
    RefCountUpdates refCountUpdates = new RefCountUpdates(this);

    /**
     * The update currently being written; callbacks for this block must not cancel
     * or reclaim it while its tree write is still being applied.
     */
    private long refCountBeingApplied;

    /** See {@link #changeCount()}. */
    private long changeCount;

    /**
     * Nesting depth of free space tree mutations, see
     * {@link #mutateFreeTree(Supplier)}.
     */
    private int freeTreeMutationDepth;

    /** True while {@link #deferredFreeTreeAdditions} are being drained. */
    private boolean drainingFreeTreeAdditions;

    private record FreeTreeAddition(long offset, long size, Area area) {
    }

    /**
     * Blocks freed while a free space tree was being mutated. They are added to the
     * free space trees once the outermost mutation completed.
     */
    private final java.util.ArrayDeque<FreeTreeAddition> deferredFreeTreeAdditions = new java.util.ArrayDeque<>();

    /**
     * Runs a mutation of a free space tree. Freeing a block during the mutation
     * can require adding it to a free space tree, possibly the one being mutated.
     * Such additions are deferred until the outermost mutation completed, so a
     * tree is never mutated while one of its mutations is still in progress.
     * 
     * <p>
     * A failed mutation leaves the storage in an inconsistent state; it must be
     * abandoned by closing and reopening the storage.
     */
    <T> T mutateFreeTree(Supplier<T> mutation) {
        freeTreeMutationDepth++;
        boolean completed = false;
        try {
            T result = mutation.get();
            completed = true;
            return result;
        } finally {
            freeTreeMutationDepth--;
            if (completed && freeTreeMutationDepth == 0)
                drainDeferredFreeTreeAdditions();
        }
    }

    private void drainDeferredFreeTreeAdditions() {
        // additions deferred while draining are picked up by the outer loop
        if (drainingFreeTreeAdditions)
            return;
        drainingFreeTreeAdditions = true;
        try {
            while (!deferredFreeTreeAdditions.isEmpty()) {
                var addition = deferredFreeTreeAdditions.remove();
                mutateFreeTree(() -> {
                    addToFreeTreeNow(addition.offset(), addition.size(), addition.area());
                    return null;
                });
            }
        } finally {
            drainingFreeTreeAdditions = false;
        }
    }

    /** Returns the current transaction's count, including unapplied changes. */
    public long getRefCount(long blockOffset) {
        var update = refCountUpdates.get(blockOffset);
        return update == null ? getRefPersistedCount(blockOffset) : update.count;
    }

    /**
     * Determines the mode for replacing a block, given the mode inherited from
     * its parent. The old version of the block remains referenced if the parent
     * is retained or if the block itself is shared.
     * 
     * @param blockOffset the offset of the block being replaced
     * @param mode        the reference mode inherited from the parent block
     * @return the effective reference mode for replacing the block
     */
    public RefMode childRefMode(long blockOffset, RefMode mode) {
        return switch (mode) {
            case RETAIN -> RefMode.RETAIN;
            // Other owners of a shared block still need its old version.
            case TRANSFER -> getRefCount(blockOffset) > 1 ? RefMode.RETAIN : RefMode.TRANSFER;
        };
    }

    /**
     * Returns a block allocated in the current transaction to the free space.
     */
    private void freeAllocatedBlock(long blockOffset, Area area) {
        modifiedBlocks.remove(blockOffset);
        boolean wasPending = pendingFreeTreeRemovals.get(area).remove(blockOffset);
        boolean wasBeingRemoved = blocksBeingRemovedFromFreeTree.get(area).contains(blockOffset);
        if (wasPending && wasBeingRemoved)
            throw new IllegalStateException("Block is both pending and being removed: " + blockOffset);
        if (wasBeingRemoved)
            // In-flight removals must finish before reinsertion.
            putBackBlocksToFreeTree.get(area).add(blockOffset);
        else if (wasPending)
            // Pending allocations are still in the free tree, so cancelling the
            // reservation suffices.
            freeBlocks.get(area).add(blockOffset);
        else
            addBlockToFreeTree(blockOffset, area);
    }

    private void resetInMemoryState() {
        superBlock = null;
        rootBlock = null;
        rootRefHandles.values().forEach(handle -> handle.blockOffset = 0);
        rootLongHandles.values().forEach(handle -> handle.value = 0);
        infoBlock = null;
        deferredFreeBlockHeads.clear();
        for (Area area : Area.values()) {
            freeBlocks.get(area).clear();
            pendingFreeTreeRemovals.get(area).clear();
            blocksBeingRemovedFromFreeTree.get(area).clear();
            putBackBlocksToFreeTree.get(area).clear();
        }
        freeSpaceTrees.clear();
        freeSpaceAllocationOffset.clear();
        freeTreeMutationDepth = 0;
        drainingFreeTreeAdditions = false;
        deferredFreeTreeAdditions.clear();
        modifiedBlocks.clear();
        referencesTransferred.clear();
        refCountUpdates.clear();
        refCountTree = null;
    }

    public static final BinarySerializer<Long> LONG_SERIALIZER = new BinarySerializer<>() {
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
    };

    /**
     * Configuration of the free space trees. All of them are stored in the META
     * area, regardless of the area they describe. Their nodes are exclusive.
     */
    static final BTreeConfig<byte[], byte[]> FREE_SPACE_TREE_CONFIG = new BTreeConfig<>(Area.META,
            BTreeConfig.KeyType.bytes(BLOCK_OFFSET_SIZE), BTreeConfig.BYTE_ARRAY_VALUE_TYPE, true);

    /** Configuration of the reference count tree. Its nodes are exclusive. */
    static final BTreeConfig<Long, Long> REF_COUNT_TREE_CONFIG = new BTreeConfig<>(Area.META,
            BTreeConfig.KeyType.longs(), BTreeConfig.valueType(LONG_SERIALIZER), true);

    private static void validateFormatArguments(long systemBytes, long metaBytes, long dataBytes,
            int dataBlockSize, int metaBlockSize, int systemBlockSize) {
        if (systemBytes <= 0 || metaBytes <= 0 || dataBytes <= 0)
            throw new IllegalArgumentException("Area sizes must be positive");
        if (dataBlockSize <= 0 || systemBlockSize < RootBlock.FIXED_SERIALIZED_SIZE
                || metaBlockSize < BTreeConfig.HEADER_SIZE)
            throw new IllegalArgumentException("Invalid block sizes");
        if (systemBytes % systemBlockSize != 0 || metaBytes % metaBlockSize != 0 || dataBytes % dataBlockSize != 0)
            throw new IllegalArgumentException("Area sizes must be multiples of their block sizes");
    }

    private void validateBlockOffset(long offset, int blockSize, String description) {
        long fileLength;
        try {
            fileLength = file.length();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (offset < SUPERBLOCK_SIZE || offset > fileLength - blockSize)
            throw new UncheckedIOException(new IOException("Invalid " + description + " offset: " + offset));
    }

    private void validateRootBlockFitsCurrentHandles(int systemBlockSize) {
        int required = RootBlock.serializedSizeForHandles(rootRefHandles.size(), rootLongHandles.size());
        if (required > systemBlockSize)
            throw new IllegalArgumentException("Root block requires " + required + " bytes but SYSTEM blocks are "
                    + systemBlockSize + " bytes");
    }

    private void validateRootBlockSize() {
        int size = rootBlock.serializedSize();
        if (size > blockSize(Area.SYSTEM))
            throw new IllegalStateException("Root block requires " + size + " bytes but SYSTEM blocks are "
                    + blockSize(Area.SYSTEM) + " bytes");
    }

    /**
     * Increments the reference count of the referenced block. References to
     * exclusive blocks are tracked as well, but not stored in the ref count tree
     * (see {@link RefCountUpdates}).
     */
    public void incrementRefCount(BlockRef ref) {
        changeCount++;
        if (ref.blockOffset() == 0)
            return;
        var update = refCountUpdates.getOrCreate(ref);
        update.count = Math.incrementExact(update.count);
        if (ref.blockOffset() != refCountBeingApplied && update.count == update.initialCount)
            refCountUpdates.remove(ref.blockOffset());
    }

    /**
     * Decrements the reference count of the referenced block, freeing it when the
     * count reaches zero. Blocks allocated in the current transaction are freed
     * immediately, others at commit. References to exclusive blocks are tracked
     * the same way (see {@link RefCountUpdates}).
     */
    public void decrementRefCount(BlockRef ref) {
        changeCount++;
        if (ref.blockOffset() == 0)
            return;

        var update = refCountUpdates.getOrCreate(ref);

        if (update.count <= 0)
            throw new IllegalStateException("Reference count for " + ref.type().area + " block " + ref.blockOffset()
                    + " would become negative");
        update.count--;

        if (update.count == 0) {
            // check if this is a block that was newly allocated in this transaction and the
            // count reached zero. If so, remove it.
            if (ref.blockOffset() != refCountBeingApplied && modifiedBlocks.containsKey(ref.blockOffset())
                    && update.initialCount == 0)
                freeUnreferencedAllocatedBlock(ref);
        } else if (ref.blockOffset() != refCountBeingApplied && update.count == update.initialCount) {
            refCountUpdates.remove(ref.blockOffset());
        }
    }

    /**
     * Frees a block immediately which was written in the current transaction and
     * has never been referenced, including its references to other blocks. Without
     * this, it would be freed at commit. Use {@link #decrementRefCount} to drop a
     * reference to a block instead. Does nothing if the offset is zero.
     *
     * @throws IllegalStateException if the block was not written in the current
     *                               transaction, or if it is referenced. Nothing is
     *                               changed in this case.
     */
    public void releaseUnreferencedBlock(BlockRef ref) {
        if (ref.blockOffset() == 0)
            return;
        if (!modifiedBlocks.containsKey(ref.blockOffset()))
            throw new IllegalStateException(ref.type().area + " block " + ref.blockOffset()
                    + " was not written in the current transaction");
        var update = refCountUpdates.get(ref.blockOffset());
        if (update != null && update.count != 0)
            throw new IllegalStateException(ref.type().area + " block " + ref.blockOffset() + " is referenced "
                    + update.count + " times");
        changeCount++;
        freeUnreferencedAllocatedBlock(ref);
    }

    /**
     * Frees a block allocated in the current transaction with a ref count of zero.
     */
    private void freeUnreferencedAllocatedBlock(BlockRef ref) {
        releaseReferencedBlocks(ref.blockOffset(), ref.type());
        freeAllocatedBlock(ref.blockOffset(), ref.type().area);
        refCountUpdates.remove(ref.blockOffset());
    }

    private void releaseReferencedBlocks(long blockOffset, BlockType<?> type) {
        if (referencesTransferred.remove(blockOffset)) {
            // the references have been moved to the replacement of the block
            return;
        }
        var existing = modifiedBlocks.get(blockOffset);
        if (existing != null) {
            existing.references().forEach(this::decrementRefCount);
            return;
        }
        releaseReferencedBlocksHelper(blockOffset, type);
    }

    private <T> void releaseReferencedBlocksHelper(long blockOffset, BlockType<T> type) {
        T value = type.deserialize(ByteBuffer.wrap(readFromDisk(blockOffset, blockSize(type.area))));
        for (BlockRef reference : type.getReferencedBlocks(value, this))
            decrementRefCount(reference);
    }

    public void open(String path) {
        close();
        resetInMemoryState();
        File storageFile = new File(path);
        if (!storageFile.exists() || storageFile.length() == 0) {
            format(path);
            return;
        }
        if (storageFile.length() < SUPERBLOCK_SIZE)
            throw new UncheckedIOException(new IOException("Truncated data storage superblock"));
        try {
            file = new RandomAccessFile(path, "rw");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            readSuperBlock();
            readRootBlock();
            truncateToRootFileLength();
            readInfoBlock();
            loadSystemTrees();
            loadPendingMetaFreeTreeRemoveBlocks();
            addDeferredFreeBlocksToFreeTree();
        } catch (RuntimeException e) {
            close();
            resetInMemoryState();
            throw e;
        }
    }

    /**
     * Opens an existing file read-only and loads only the committed root state,
     * without starting a transaction. Used for inspection; never commit afterwards.
     */
    void openReadOnly(String path) {
        close();
        resetInMemoryState();
        try {
            file = new RandomAccessFile(path, "r");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            if (file.length() < SUPERBLOCK_SIZE)
                throw new UncheckedIOException(new IOException("Truncated data storage superblock"));
            readSuperBlock();
            readRootBlock();
            readInfoBlock();
            loadSystemTrees();
        } catch (IOException e) {
            close();
            resetInMemoryState();
            throw new UncheckedIOException(e);
        } catch (RuntimeException e) {
            close();
            resetInMemoryState();
            throw e;
        }
    }

    public void format(String path) {
        format(path, 32 * 1024, 2 * 1024 * 1024, 8 * 1024 * 1024, 4 * 1024, 16 * 1024, 4 * 1024);
    }

    public void format(String path, long systemBytes, long metaBytes, long dataBytes) {
        format(path, systemBytes, metaBytes, dataBytes, 4 * 1024, 16 * 1024, 4 * 1024);
    }

    public void format(String path, long systemBytes, long metaBytes, long dataBytes,
            int dataBlockSize, int metaBlockSize, int systemBlockSize) {
        validateFormatArguments(systemBytes, metaBytes, dataBytes, dataBlockSize, metaBlockSize, systemBlockSize);
        close();
        resetInMemoryState();
        try {
            file = new RandomAccessFile(path, "rw");
            file.setLength(0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        superBlock = new SuperBlock();
        superBlock.magic = MAGIC;
        superBlock.version = FORMAT_VERSION;
        superBlock.dataBlockSize = dataBlockSize;
        superBlock.metaBlockSize = metaBlockSize;
        superBlock.systemBlockSize = systemBlockSize;
        superBlock.rootBlock = 0;
        initializeDeferredFreeBlockHeads();

        infoBlock = new InfoBlock();
        infoBlock.inlineDataThreshold = 16384;

        rootBlock = new RootBlock(this);
        validateRootBlockFitsCurrentHandles(systemBlockSize);

        // define file layout
        long systemStart;
        long metaStart;
        long dataStart;
        {
            systemStart = alignUp(SUPERBLOCK_SIZE, systemBlockSize);
            metaStart = alignUp(Math.addExact(systemStart, systemBytes), metaBlockSize);
            dataStart = alignUp(Math.addExact(metaStart, metaBytes), dataBlockSize);
        }
        try {
            rootBlock.fileLength.value = Math.addExact(dataStart, dataBytes);
            file.setLength(rootBlock.fileLength.value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Formatted area layout exceeds supported file size", e);
        }

        // Seed a bounded META bootstrap pool; the rest of the area is fetched from its
        // tree.
        long bootstrapBlocks = Math.min(256, metaBytes / metaBlockSize);
        long bootstrapEnd = Math.addExact(metaStart, Math.multiplyExact(bootstrapBlocks, (long) metaBlockSize));
        for (var offset = metaStart; offset < bootstrapEnd; offset += metaBlockSize)
            freeBlocks.get(Area.META).add(offset);
        if (bootstrapBlocks > 0)
            freeSpaceAllocationOffset.put(Area.META, bootstrapEnd - metaBlockSize);

        // initialize the free space trees
        {
            var tree = new BTree<>(new FreeTreeBTreeStorage(), FREE_SPACE_TREE_CONFIG, 0);
            tree.put(u64(systemStart), u64(systemBytes));
            freeSpaceTrees.put(Area.SYSTEM, tree);
        }
        {
            var tree = new BTree<>(new FreeTreeBTreeStorage(), FREE_SPACE_TREE_CONFIG, 0);
            tree.put(u64(metaStart), u64(metaBytes));
            freeSpaceTrees.put(Area.META, tree);
        }
        {
            var tree = new BTree<>(new FreeTreeBTreeStorage(), FREE_SPACE_TREE_CONFIG, 0);
            tree.put(u64(dataStart), u64(dataBytes));
            freeSpaceTrees.put(Area.DATA, tree);
        }

        refCountTree = new BTree<>(new BTreeStorage(), REF_COUNT_TREE_CONFIG, 0);

        rootBlock.infoBlock.blockOffset = writeNewBlock(infoBlock);
        newFileInitialized.trigger(null);
        commit();
    }

    private void readSuperBlock() {
        byte[] buf = new byte[SUPERBLOCK_SIZE];
        try {
            file.seek(0);
            file.readFully(buf);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ByteBuffer bb = ByteBuffer.wrap(buf);
        superBlock = new SuperBlock();
        bb.get(superBlock.magic);
        if (!java.util.Arrays.equals(superBlock.magic, MAGIC)) {
            throw new UncheckedIOException(new IOException("Not a p2p-sync data file (bad magic)"));
        }
        superBlock.version = bb.getLong();
        superBlock.rootBlock = bb.getLong();
        superBlock.dataBlockSize = bb.getInt();
        superBlock.metaBlockSize = bb.getInt();
        superBlock.systemBlockSize = bb.getInt();
        if (superBlock.version > FORMAT_VERSION)
            throw new NewerVersionException("file format", superBlock.version, FORMAT_VERSION);
        if (superBlock.version != FORMAT_VERSION)
            throw new UncheckedIOException(
                    new IOException("Unsupported data storage format version: " + superBlock.version));
        if (superBlock.dataBlockSize <= 0 || superBlock.metaBlockSize < BTreeConfig.HEADER_SIZE
                || superBlock.systemBlockSize < RootBlock.FIXED_SERIALIZED_SIZE)
            throw new UncheckedIOException(new IOException("Invalid data storage block sizes"));
        validateBlockOffset(superBlock.rootBlock, superBlock.systemBlockSize, "root block");
        initializeDeferredFreeBlockHeads();
    }

    private void writeSuperBlock() {
        byte[] buf = new byte[SUPERBLOCK_SIZE];
        ByteBuffer bb = ByteBuffer.wrap(buf);
        bb.put(superBlock.magic);
        bb.putLong(superBlock.version);
        bb.putLong(superBlock.rootBlock);
        bb.putInt(superBlock.dataBlockSize);
        bb.putInt(superBlock.metaBlockSize);
        bb.putInt(superBlock.systemBlockSize);
        try {
            file.seek(0);
            file.write(buf);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void readRootBlock() {
        rootBlock = readBlock(superBlock.rootBlock, RootBlock.getBlockType(this));
        validateRootBlockSize();

        // restore root reference handles
        for (int i = 0; i < rootBlock.refHandles.handleIds.size(); i++) {
            var id = rootBlock.refHandles.handleIds.get(i);
            var value = rootBlock.refHandles.blockOffsets.get(i);
            Optional.ofNullable(rootRefHandles.get(id))
                    .ifPresent(handle -> handle.blockOffset = value);
        }

        // restore root long handles
        if (rootBlock.longHandleIds.values.size() != rootBlock.longHandles.values.size())
            throw new IllegalStateException("Root long handle ID and value lists differ in size");
        Set<Integer> restoredLongHandleIds = new HashSet<>();
        for (int i = 0; i < rootBlock.longHandleIds.values.size(); i++) {
            var id = rootBlock.longHandleIds.values.get(i);
            if (!restoredLongHandleIds.add(id))
                throw new IllegalStateException("Duplicate root long handle id: " + id);
            var value = rootBlock.longHandles.values.get(i);
            Optional.ofNullable(rootLongHandles.get(id))
                    .ifPresent(handle -> handle.value = value);
        }
    }

    private void truncateToRootFileLength() {
        long actualLength = getFileLength();
        if (rootBlock.fileLength.value < SUPERBLOCK_SIZE || rootBlock.fileLength.value > actualLength)
            throw new UncheckedIOException(
                    new IOException("Invalid committed file length: " + rootBlock.fileLength.value));
        if (superBlock.rootBlock > rootBlock.fileLength.value - blockSize(Area.SYSTEM))
            throw new UncheckedIOException(new IOException("Committed file length does not contain its root block"));

        try {
            file.setLength(rootBlock.fileLength.value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private long getFileLength() {
        try {
            return file.length();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void readInfoBlock() {
        validateBlockOffset(rootBlock.infoBlock.blockOffset, blockSize(Area.SYSTEM), "info block");
        infoBlock = readBlock(rootBlock.infoBlock.blockOffset, InfoBlock.TYPE);
    }

    private void loadSystemTrees() {
        for (Area area : Area.values()) {
            BTree.Storage storage = new FreeTreeBTreeStorage();
            BTree<byte[], byte[]> tree = new BTree<>(storage, FREE_SPACE_TREE_CONFIG, rootBlock.getFreeTreeRoot(area));
            freeSpaceTrees.put(area, tree);
        }
        refCountTree = new BTree<>(new BTreeStorage(), REF_COUNT_TREE_CONFIG, rootBlock.refCountTree.blockOffset);
    }

    /**
     * Take a free block from the specified area. If no free blocks are available,
     * attempts to refill the free blocks, possibly extending the storage if needed.
     *
     */
    long takeFreeBlock(BlockType<?> type) {
        var offset = takeFreeBlockNoRefcount(type.area);
        refCountUpdates.create(offset, type, 0);
        return offset;
    }

    long takeFreeBlockNoRefcount(Area area) {
        changeCount++;
        var freeBlocks = this.freeBlocks.get(area);
        if (freeBlocks.isEmpty())
            refillFreeBlocks(area, 256);
        var offset = freeBlocks.isEmpty() ? null : freeBlocks.first();
        if (offset == null)
            throw new IllegalStateException("No free " + area + " blocks available after refill");
        if (pendingFreeTreeRemovals.get(area).contains(offset)
                || blocksBeingRemovedFromFreeTree.get(area).contains(offset))
            throw new IllegalStateException("Block is already allocated or reserved: " + offset);
        if (refCountUpdates.containsKey(offset))
            throw new IllegalStateException("Block already has a refcount update: " + offset);
        freeBlocks.remove(offset);
        pendingFreeTreeRemovals.get(area).add(offset);
        modifiedBlocks.put(offset, new ModifiedBlock(null, List.of()));
        return offset;
    }

    /**
     * Refill the free blocks for the given area up to the desired count. Returns
     * true if there were already enough free blocks, false if the storage had to be
     * extended.
     * 
     */
    private boolean refillFreeBlocks(Area area, int desiredFreeBlockCount) {
        var blocks = freeBlocks.get(area);
        if (desiredFreeBlockCount <= blocks.size())
            return true;

        BTree<byte[], byte[]> tree = freeSpaceTrees.get(area);
        if (tree == null)
            throw new IllegalStateException("Free-space tree is not initialized for " + area);

        int blockSize = blockSize(area);
        var unchanged = true;

        while (true) {
            Long cursor = freeSpaceAllocationOffset.get(area);
            var iterator = cursor == null ? tree.iterator() : tree.floorOrLowestIterator(u64(cursor));
            while (iterator.hasNext() && blocks.size() < desiredFreeBlockCount) {
                // read the next free-space tree entry
                var entry = iterator.next();
                if (entry.key.length != Long.BYTES || entry.value.length != Long.BYTES)
                    throw new IllegalStateException("Invalid free-space tree entry size for " + area);
                long extentOffset = toLong(entry.key);
                long extentSize = toLong(entry.value);
                if (extentOffset < SUPERBLOCK_SIZE || extentSize <= 0
                        || extentOffset % blockSize != 0 || extentSize % blockSize != 0)
                    throw new IllegalStateException("Misaligned or empty free extent in " + area + " tree");
                long extentEnd;
                try {
                    extentEnd = Math.addExact(extentOffset, extentSize);
                } catch (ArithmeticException e) {
                    throw new IllegalStateException("Free extent overflows file offsets", e);
                }
                if (extentEnd > rootBlock.fileLength.value)
                    throw new IllegalStateException("Free extent exceeds storage file length in " + area + " tree");

                long offset = extentOffset;
                // Skip blocks that are before the cursor
                if (cursor != null) {
                    // the cursor is not in this extent, skip to the next one
                    if (extentEnd <= cursor)
                        continue;

                    if (offset <= cursor) {
                        try {
                            offset = Math.addExact(cursor, blockSize);
                        } catch (ArithmeticException e) {
                            throw new IllegalStateException("Free-space cursor overflows file offsets", e);
                        }
                    }
                }

                // iterate over the blocks within the current free-space extent and add them to
                // the free block list
                for (; offset < extentEnd
                        && blocks.size() < desiredFreeBlockCount; offset += blockSize) {
                    cursor = offset;

                    // Skip blocks which are already being removed from the free tree. This can
                    // happen as deferred removals are added to to the pendingFreeTreeRemovals,
                    // while the allocation cursor starts at the beginning of the free blocks.
                    if (pendingFreeTreeRemovals.get(area).contains(offset)
                            || blocksBeingRemovedFromFreeTree.get(area).contains(offset)) {
                        continue;
                    }

                    if (!blocks.add(offset))
                        throw new IllegalStateException("Free extent returned a duplicate block " + offset);
                }
            }

            freeSpaceAllocationOffset.put(area, cursor);

            // If we have gathered enough free blocks, update the allocation offset and
            // return.
            if (blocks.size() >= desiredFreeBlockCount) {
                return unchanged;
            }

            // we iterated to the end of the current free-space extents without gathering
            // enough free blocks, so we need to extend the storage.
            unchanged = false;
            extend(area);
        }
    }

    /**
     * The size of the parts of the file which are not used, and are allocated before
     * the file is extended. Does not include what was released by the last transactions.
     */
    public long unusedBytes() {
        long result = 0;
        for (var tree : List.of(freeSpaceTrees.get(Area.META), freeSpaceTrees.get(Area.DATA))) {
            for (var extent : tree)
                result += toLong(extent.value);
        }
        return result;
    }

    private static long alignUp(long value, int alignment) {
        long remainder = value % alignment;
        return remainder == 0 ? value : Math.addExact(value, alignment - remainder);
    }

    public int blockSize(Area kind) {
        return switch (kind) {
            case SYSTEM -> superBlock.systemBlockSize;
            case META -> superBlock.metaBlockSize;
            case DATA -> superBlock.dataBlockSize;
        };
    }

    /**
     * Fails if a block is accessed without holding this lock. The position of the file is
     * shared, so accessing it by several threads at the same time returns wrong data.
     */
    public void requireLock(Object lock) {
        requiredLock = lock;
    }

    private void checkLock() {
        if (requiredLock != null && !Thread.holdsLock(requiredLock))
            throw new IllegalStateException("The storage is accessed without holding the lock");
    }

    public byte[] readBlock(long blockOffset, Area area) {
        checkLock();
        var existing = modifiedBlocks.get(blockOffset);
        if (existing != null && existing.data() != null)
            return existing.data().clone();
        return readFromDisk(blockOffset, blockSize(area));
    }

    public <T extends BlockInstance<T>> T readBlock(long blockOffset, BlockType<T> type) {
        return type.deserialize(ByteBuffer.wrap(readBlock(blockOffset, type.area)));
    }

    /**
     * Increases whenever blocks are written, allocated or freed, or references to
     * them change. Allows to find out whether something was changed in the
     * meantime, not how much.
     */
    public long changeCount() {
        return changeCount;
    }

    public boolean isBlockModifiedInCurrentTransaction(long blockOffset) {
        return modifiedBlocks.containsKey(blockOffset);
    }

    public <T extends BlockInstance<T>> long replaceBlock(long blockOffset, T data, RefMode mode) {
        return replaceBlock(blockOffset, data, mode, false);
    }

    /**
     * Writes a new version of a block.
     *
     * <p>
     * In {@link RefMode#TRANSFER} mode, the old version is freed once it is no
     * longer referenced, without releasing its references (they have been moved
     * to the new version). In {@link RefMode#RETAIN} mode, the old version stays
     * unchanged and the new version references all its blocks itself.
     *
     * <p>
     * The reference to the block itself is managed by its owner: when the owner
     * drops the reference to the old version, the old version is freed (counted
     * blocks once their count reaches zero, exclusive blocks immediately).
     *
     * @param direct if true, the block is written to disk immediately
     */
    <T extends BlockInstance<T>> long replaceBlock(long blockOffset, T data, RefMode mode, boolean direct) {
        java.util.Objects.requireNonNull(mode);

        if (blockOffset == 0) {
            // No existing block: allocate a new block
            return writeNewBlock(data, direct);
        }

        // the block can be overwritten in-place if it has already been modified in this
        // transaction and if the old version is not retained.
        boolean overwriteInPlace = mode == RefMode.TRANSFER && isBlockModifiedInCurrentTransaction(blockOffset);

        // reference updating
        var type = data.getBlockType();
        var newReferences = type.getReferencedBlocks(data, this);
        var oldReferences = type.getReferencedBlocks(readBlock(blockOffset, type), this);

        switch (mode) {
            case TRANSFER:
                // increment/decrement the delta of the references. Increment first: a newly
                // referenced block might be reachable from a dropped block (e.g. when the
                // root of a tree collapses onto its child), and releasing the dropped block
                // must not free it.
                subtractReferences(newReferences, oldReferences).forEach(this::incrementRefCount);
                subtractReferences(oldReferences, newReferences).forEach(this::decrementRefCount);

                // if the block is updated in-place, the reference count will not be decremented
                if (!overwriteInPlace)
                    referencesTransferred.add(blockOffset);
                break;
            case RETAIN:
                // reference all blocks in the new block
                var oldOffsets = oldReferences.stream().map(BlockRef::blockOffset).collect(Collectors.toSet());
                for (var r : newReferences) {
                    if (r.type().exclusive && oldOffsets.contains(r.blockOffset())) {
                        throw new IllegalStateException(
                                "The old block is retained and already references an exclusive block that would be referenced again by the new block");
                    }
                    incrementRefCount(r);
                }
                break;
            default:
                throw new IllegalStateException("Unexpected RefMode: " + mode);
        }

        // perform the write
        var offset = overwriteInPlace ? blockOffset : allocateBlock(type);
        serializeAndWrite(offset, data, direct, newReferences);

        return offset;
    }

    /**
     * The references which remain after removing each reference of
     * {@code subtracted} once. A block can contain several references to the same
     * block, for example a B-tree leaf after copying a blob within the tree.
     */
    private static List<BlockRef> subtractReferences(List<BlockRef> references, List<BlockRef> subtracted) {
        var counts = new HashMap<Long, Integer>();
        subtracted.forEach(r -> counts.merge(r.blockOffset(), 1, Integer::sum));
        return references.stream().filter(r -> counts.merge(r.blockOffset(), -1, Integer::sum) < 0).toList();
    }

    public <T extends BlockInstance<T>> long writeNewBlock(T data) {
        return writeNewBlock(data, false);
    }

    public <T extends BlockInstance<T>> long writeNewBlock(T data, boolean direct) {
        var type = data.getBlockType();
        var offset = allocateBlock(type);
        var references = type.getReferencedBlocks(data, this);
        serializeAndWrite(offset, data, direct, references);
        references.forEach(this::incrementRefCount);
        return offset;
    }

    /**
     * Allocates a block for the given type. Blocks start with a reference count of
     * zero, such that they are reclaimed at commit if never referenced.
     */
    private long allocateBlock(BlockType<?> type) {
        return takeFreeBlock(type);
    }

    private <T extends BlockInstance<T>> ModifiedBlock serializeAndWrite(long blockOffset, T data, boolean direct,
            List<BlockRef> references) {
        checkLock();
        changeCount++;
        byte[] bytes = serializeBlock(data);
        var existing = modifiedBlocks.put(blockOffset, new ModifiedBlock(direct ? null : bytes, references));
        if (direct)
            writeToDisk(blockOffset, bytes);
        return existing;
    }

    /**
     * Writes raw block data without any reference bookkeeping. Used for the
     * internal lists, which are not reference counted.
     */
    private void writeRawBlock(long blockOffset, byte[] data) {
        modifiedBlocks.put(blockOffset, new ModifiedBlock(data, List.of()));
    }

    private <T extends BlockInstance<T>> byte[] serializeBlock(T data) {
        BlockType<T> type = data.getBlockType();
        // by contract, a BlockInstance<TSelf> is a TSelf
        ByteBuffer serialized = type.serialize(data);
        int size = blockSize(type.area);
        if (serialized.remaining() > size)
            throw new IllegalArgumentException(
                    "block size mismatch: expected at most " + size + " got " + serialized.remaining());
        byte[] bytes = new byte[size];
        serialized.get(bytes, 0, serialized.remaining());
        return bytes;
    }

    /**
     * Adds the given block which was used in the previous transaction and is no
     * longer referenced to the deferred free blocks list for the specified area.
     * 
     */
    public void addToDeferredFreeBlocks(long blockOffset, Area area) {
        // this block has been modified in a previous transaction
        var head = deferredFreeBlockHeads.get(area);
        int capacity = (blockSize(Area.META) - 2 * Long.BYTES) / Long.BYTES;
        if (head.blockOffsets.size() == capacity) {
            // the current freed block list block is full, allocate a new one
            writeDeferredFreeBlockListBlock(head);
            head = new DeferredFreeBlockListBlock(head.offset);
            deferredFreeBlockHeads.put(area, head);
        }
        head.blockOffsets.add(blockOffset);
    }

    private void writeDeferredFreeBlockListBlock(DeferredFreeBlockListBlock block) {
        if (block.offset == 0)
            block.offset = takeFreeBlockNoRefcount(Area.META);
        var buffer = ByteBuffer.allocate(blockSize(Area.META));
        buffer.putLong(block.next);
        buffer.putLong(block.blockOffsets.size());
        for (long blockOffset : block.blockOffsets)
            buffer.putLong(blockOffset);
        writeRawBlock(block.offset, buffer.array());
    }

    /**
     * Adds the given block to the appropriate free space tree, merging with
     * adjacent free blocks if possible. While a free space tree is being mutated,
     * the addition is deferred (see {@link #mutateFreeTree(Supplier)}).
     */
    private void addBlockToFreeTree(long blockOffset, Area area) {
        addToFreeTree(blockOffset, blockSize(area), area);
    }

    /** Like {@link #addBlockToFreeTree}, for a range of consecutive blocks. */
    private void addToFreeTree(long rangeOffset, long rangeSize, Area area) {
        if (freeTreeMutationDepth > 0) {
            deferredFreeTreeAdditions.add(new FreeTreeAddition(rangeOffset, rangeSize, area));
            return;
        }
        // run the lookup, removal and insertion as a single mutation
        mutateFreeTree(() -> {
            addToFreeTreeNow(rangeOffset, rangeSize, area);
            return null;
        });
    }

    private void addToFreeTreeNow(long rangeOffset, long rangeSize, Area area) {
        var tree = freeSpaceTrees.get(area);
        var it = tree.floorOrLowestIterator(u64(rangeOffset));
        long mergedOffset = rangeOffset;
        long mergedSize = rangeSize;
        byte[] successorKey = null;
        for (int inspected = 0; inspected < 2 && it.hasNext(); inspected++) {
            var entry = it.next();
            var offset = toLong(entry.key);
            var size = toLong(entry.value);

            if (offset < rangeOffset) {
                if (offset + size == rangeOffset) {
                    mergedOffset = offset;
                    mergedSize += size;
                }
            } else {
                if (offset == rangeOffset + rangeSize) {
                    mergedSize += size;
                    successorKey = entry.key;
                }
                break;
            }
        }
        if (successorKey != null)
            tree.remove(successorKey);
        tree.put(u64(mergedOffset), u64(mergedSize));
    }

    private void addDeferredFreeBlocksToFreeTree() {
        for (Area area : Area.values()) {
            long offset = rootBlock.getDeferredFreeListHead(area);
            rootBlock.setDeferredFreeListHead(area, 0);

            var freedBlocks = LongStream.builder();
            Set<Long> visited = new HashSet<>();
            while (offset != 0) {
                validateBlockOffset(offset, blockSize(Area.META), "deferred free list block");
                if (!visited.add(offset))
                    throw new IllegalStateException("Cycle in deferred free list");

                // free the list block itself first
                addToDeferredFreeBlocks(offset, Area.META);

                var block = ByteBuffer.wrap(readBlock(offset, Area.META));
                var next = block.getLong();
                var count = block.getLong();
                for (int i = 0; i < count; i++) {
                    freedBlocks.add(block.getLong());
                }
                offset = next;
            }
            // Removing a large blob frees many consecutive blocks
            forEachRange(freedBlocks.build().toArray(), blockSize(area),
                    (rangeOffset, rangeSize) -> addToFreeTree(rangeOffset, rangeSize, area));
        }
    }

    private void loadPendingMetaFreeTreeRemoveBlocks() {
        int capacity = (blockSize(Area.META) - 2 * Long.BYTES) / Long.BYTES;
        long offset = rootBlock.pendingMetaFreeTreeRemovalList.value;
        Set<Long> visited = new HashSet<>();
        while (offset != 0) {
            validateBlockOffset(offset, blockSize(Area.META), "deferred-meta-free-tree-remove list block");
            if (!visited.add(offset))
                throw new IllegalStateException("Cycle in deferred-meta-free-tree-remove list");
            PendingMetaFreeTreeRemoveListBlock block = PendingMetaFreeTreeRemoveListBlock.deserialize(
                    readBlock(offset, Area.META), capacity);

            addToDeferredFreeBlocks(offset, Area.META);
            for (long reserved : block.blockOffsets) {
                validateBlockOffset(reserved, blockSize(Area.META), "deferred-meta-free-tree-remove block");
                if (!pendingFreeTreeRemovals.get(Area.META).add(reserved))
                    throw new IllegalStateException("Duplicate deferred-meta-free-tree-remove block: " + reserved);
            }
            offset = block.next;
        }
    }

    /**
     * Extends the storage area by allocating additional blocks. Updates the
     * corresponding free tree.
     */
    private void extend(Area area) {
        BTree<byte[], byte[]> tree = freeSpaceTrees.get(area);
        if (tree == null)
            throw new IllegalStateException("Free-space tree is not initialized for " + area);
        int blockSize = blockSize(area);
        try {
            long start = alignUp(file.length(), blockSize);
            long minimumGrowth = Math.multiplyExact((long) blockSize, 256);
            long growth = alignUp(Math.max(1L << 20, minimumGrowth), blockSize);
            long end = Math.addExact(start, growth);
            file.setLength(end);
            rootBlock.fileLength.value = end;

            // all free space trees live in the META area. Make sure there is enough space
            // when extending the META area
            if (area == Area.META) {
                var freeBlocks = this.freeBlocks.get(Area.META);
                var required = tree.getWorstCaseBlocksForWrite() - freeBlocks.size();
                if (required > 0) {
                    for (int i = 0; i < required; i++) {
                        freeBlocks.add(start + i * blockSize);
                    }
                    freeSpaceAllocationOffset.put(Area.META, start + (required - 1) * blockSize);
                }
            }
            tree.put(u64(start), u64(growth));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (ArithmeticException e) {
            throw new IllegalStateException("Storage extension overflows file offsets", e);
        }
    }

    /**
     * Removes a block from the free-space tree for the specified area.
     * Splits the free extent if necessary.
     * *
     */
    private void removeFromFreeTree(Area area, long rangeOffset, long rangeSize) {
        BTree<byte[], byte[]> tree = freeSpaceTrees.get(area);
        long rangeEnd = rangeOffset + rangeSize;
        // Usually the range is within a single extent
        for (long offset = rangeOffset; offset < rangeEnd;) {
            var iterator = tree.floorOrLowestIterator(u64(offset));
            if (!iterator.hasNext())
                throw new IllegalStateException(
                        "Allocated block is missing from " + area + " free-space tree: " + offset);

            var entry = iterator.next();
            long extentOffset = toLong(entry.key);
            long extentEnd;
            try {
                extentEnd = Math.addExact(extentOffset, toLong(entry.value));
            } catch (ArithmeticException e) {
                throw new IllegalStateException("Free-space range overflows file offsets", e);
            }
            if (offset < extentOffset || offset + blockSize(area) > extentEnd)
                throw new IllegalStateException(
                        "Allocated block is not contained in " + area + " free extent: " + offset);
            long start = offset;
            long end = Math.min(rangeEnd, extentEnd);

            // run the removal and insertions as a single mutation
            mutateFreeTree(() -> {
                tree.remove(entry.key);
                if (start > extentOffset)
                    tree.put(u64(extentOffset), u64(start - extentOffset));
                if (end < extentEnd)
                    tree.put(u64(end), u64(extentEnd - end));
                return null;
            });
            offset = end;
        }
    }

    private interface RangeConsumer {
        void accept(long offset, long size);
    }

    /** Sorts the offsets and combines consecutive blocks to ranges. */
    private static void forEachRange(long[] blockOffsets, int blockSize, RangeConsumer consumer) {
        Arrays.sort(blockOffsets);
        for (int i = 0; i < blockOffsets.length;) {
            int start = i++;
            while (i < blockOffsets.length && blockOffsets[i] == blockOffsets[i - 1] + blockSize)
                i++;
            consumer.accept(blockOffsets[start], blockOffsets[i - 1] + blockSize - blockOffsets[start]);
        }
    }

    /**
     * Writes all pending free tree removals from the free trees.
     */
    void applyPendingFreeTreeRemovals() {
        // Work from a snapshot so recursive tree writes become pending for a later
        // sweep.
        for (Area area : Area.values()) {

            // Take a snapshot of the pending removals for this area.
            var pending = pendingFreeTreeRemovals.get(area);
            blocksBeingRemovedFromFreeTree.put(area, pending);
            pendingFreeTreeRemovals.put(area, new HashSet<>());

            // Remove each pending block from the free tree.
            forEachRange(pending.stream().mapToLong(Long::longValue).toArray(), blockSize(area),
                    (rangeOffset, rangeSize) -> removeFromFreeTree(area, rangeOffset, rangeSize));

            blocksBeingRemovedFromFreeTree.put(area, new HashSet<>());

            // Reinsert only after the batch is gone from the tree, avoiding recursive
            // updates.
            for (long blockOffset : putBackBlocksToFreeTree.get(area))
                addBlockToFreeTree(blockOffset, area);

            // free memory
            putBackBlocksToFreeTree.put(area, new HashSet<>());
        }
    }

    private void applyRefCountUpdates() {
        while (!refCountUpdates.entrySet().isEmpty()) {
            // update the root block to ensure it reflects the latest block references
            updateAndWriteRootBlock();

            boolean progress = false;
            Map.Entry<Long, RefCountUpdates.RefCountUpdate> postponed = null;
            for (var entry : new ArrayList<>(refCountUpdates.entrySet())) {
                long blockOffset = entry.getKey();
                var update = entry.getValue();
                if (refCountUpdates.get(blockOffset) != update)
                    continue;
                if (update.blockType.exclusive && update.count > 1) {
                    // Mutating the ref count tree or a free space tree can replace its root
                    // several times. Until the root block is updated and the intermediate roots
                    // are released, a node can temporarily have several references. Try again
                    // in the next pass.
                    postponed = entry;
                    continue;
                }
                progress = true;
                long count = update.count;
                if (update.blockType.exclusive) {
                    // exclusive counts are not stored in the ref count tree
                    if (count < 0)
                        throw new IllegalStateException("Exclusive " + update.blockType.area + " block "
                                + blockOffset + " is referenced " + count + " times");
                    update.initialCount = count;
                } else {
                    refCountBeingApplied = blockOffset;
                    try {
                        if (count == 0)
                            refCountTree.remove(blockOffset);
                        else if (count > 0)
                            refCountTree.put(blockOffset, count);
                        else
                            throw new IllegalStateException(
                                    "Reference count for " + update.blockType.area + " block " + blockOffset
                                            + " went negative: " + count);
                        update.initialCount = count;
                    } finally {
                        refCountBeingApplied = 0;
                    }
                }
                if (update.count != count)
                    continue;
                refCountUpdates.remove(blockOffset);
                if (count == 0) {
                    releaseReferencedBlocks(blockOffset, update.blockType);

                    if (modifiedBlocks.containsKey(blockOffset)) {
                        freeAllocatedBlock(blockOffset, update.blockType.area);
                    } else {
                        // This block was used in the previous transaction. Add it to the free space in
                        // the next transaction.
                        addToDeferredFreeBlocks(blockOffset, update.blockType.area);
                    }
                }
            }
            if (!progress && postponed != null)
                throw new IllegalStateException("Exclusive " + postponed.getValue().blockType.area + " block "
                        + postponed.getKey() + " is referenced " + postponed.getValue().count + " times");
        }
    }

    private void applyRefCountUpdatesAndRemovePendingFreeTreeRemovals() {
        // Bound recursive META-tree updates; persist any remaining META work for next
        // time.
        for (int round = 0; round < 2; round++) {
            applyRefCountUpdates();
            applyPendingFreeTreeRemovals();
        }
    }

    private static class PendingMetaFreeTreeRemoveListBlock {
        public long next;
        public long count;
        public List<Long> blockOffsets;

        public static PendingMetaFreeTreeRemoveListBlock deserialize(byte[] bytes, int capacity) {
            PendingMetaFreeTreeRemoveListBlock block = new PendingMetaFreeTreeRemoveListBlock();
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            block.next = buffer.getLong();
            block.count = buffer.getLong();
            if (block.count < 0 || block.count > capacity)
                throw new IllegalStateException("Invalid meta-reserved list count: " + block.count);
            block.blockOffsets = new ArrayList<>();
            for (int i = 0; i < block.count; i++) {
                block.blockOffsets.add(buffer.getLong());
            }
            return block;
        }
    }

    /**
     * @param blockAllocator Allocates blocks, returns true there were already
     *                       enough blocks allocated, false if new blocks were
     *                       allocated
     */
    private record DeferredPersistor(Supplier<Boolean> blockAllocator, Runnable persist) {
    }

    private <T> DeferredPersistor persistListInMeta(Supplier<Collection<T>> entries, int entrySize,
            BiConsumer<ByteBuffer, T> persist, Consumer<Long> setHead) {
        if (entrySize <= 0)
            throw new IllegalArgumentException("Deferred META list entry size must be positive");
        int capacity = (blockSize(Area.META) - 2 * Long.BYTES) / entrySize;
        if (capacity <= 0)
            throw new IllegalStateException("META block is too small for a deferred list");

        List<Long> listOffsets = new ArrayList<>();
        return new DeferredPersistor(
                () -> {
                    int requiredListBlocks = requiredDeferredMetaListBlockCount(
                            entries.get().size(), listOffsets.size(), capacity);
                    if (listOffsets.size() >= requiredListBlocks)
                        return true;
                    var offset = takeFreeBlockNoRefcount(Area.META);
                    modifiedBlocks.put(offset, null);
                    listOffsets.add(offset);
                    return false;
                },
                () -> {
                    Collection<T> records = entries.get();
                    if (records.isEmpty() && listOffsets.isEmpty()) {
                        setHead.accept(0L);
                        return;
                    }

                    int recordIndex = 0;
                    long next = 0;
                    var it = records.iterator();
                    for (int blockIndex = 0; blockIndex < listOffsets.size(); blockIndex++) {
                        byte[] bytes = new byte[blockSize(Area.META)];
                        ByteBuffer buffer = ByteBuffer.wrap(bytes);
                        int count = Math.min(capacity, records.size() - recordIndex);
                        buffer.putLong(next);
                        buffer.putLong(count);
                        for (int index = 0; index < count; index++)
                            persist.accept(buffer, it.next());
                        recordIndex += count;
                        long blockOffset = listOffsets.get(blockIndex);
                        writeRawBlock(blockOffset, bytes);
                        next = blockOffset;
                    }
                    if (it.hasNext())
                        throw new IllegalStateException("Deferred META list entries exceed allocated blocks");
                    // each block links to its predecessor, so the last written block is the head
                    setHead.accept(next);
                });
    }

    static int requiredDeferredMetaListBlockCount(int entryCount, int listBlockCount, int capacity) {
        if (entryCount < listBlockCount || listBlockCount < 0 || capacity <= 0)
            throw new IllegalArgumentException("Invalid deferred META list sizing");

        int entriesBesidesOwnBlocks = entryCount - listBlockCount;
        if (entriesBesidesOwnBlocks == 0)
            return 0;
        if (capacity == 1)
            throw new IllegalStateException("META deferred list cannot store entries with capacity 1");

        // Every list block is also an entry, leaving capacity - 1 slots per block
        // for entries that do not belong to the list itself.
        return 1 + (entriesBesidesOwnBlocks - 1) / (capacity - 1);
    }

    private DeferredPersistor persistPendingMetaFreeTreeRemovalList() {
        return persistListInMeta(
                () -> pendingFreeTreeRemovals.get(Area.META),
                Long.BYTES,
                ByteBuffer::putLong, head -> rootBlock.pendingMetaFreeTreeRemovalList.value = head);
    }

    /**
     * write the deferred free block heads and update the root block with their
     * offsets
     */
    private DeferredPersistor writeDeferredFreeBlockHeads() {
        return new DeferredPersistor(() -> {
            var result = true;
            for (Area area : Area.values()) {
                var head = deferredFreeBlockHeads.get(area);
                if (head.offset == 0) {
                    head.offset = takeFreeBlockNoRefcount(Area.META);
                    result = false;
                }
            }
            return result;
        }, () -> {
            for (Area area : Area.values()) {
                var head = deferredFreeBlockHeads.get(area);
                writeDeferredFreeBlockListBlock(head);
                rootBlock.setDeferredFreeListHead(area, head.offset);
            }
        });
    }

    /**
     * Update the root block with the current state of handles and other references
     */
    private void flushRootBlockHandles() {
        // update root block ref handles
        {
            var ids = new ArrayList<>(rootBlock.refHandles.handleIds);
            var offsets = new ArrayList<>(rootBlock.refHandles.blockOffsets);
            for (var handle : rootRefHandles.values()) {
                int index = ids.indexOf(handle.id);
                if (index < 0) {
                    ids.add(handle.id);
                    offsets.add(handle.blockOffset);
                } else {
                    offsets.set(index, handle.blockOffset);
                }
            }
            rootBlock.refHandles.handleIds = ids;
            rootBlock.refHandles.blockOffsets = offsets;
        }

        // update long handles
        {
            var handles = rootLongHandles.values().stream().toList();
            rootBlock.longHandleIds.values = handles.stream().map(x -> x.id).toList();
            rootBlock.longHandles.values = handles.stream().map(x -> x.value).toList();
        }

        validateRootBlockSize();
    }

    private void updateAndWriteRootBlock() {
        updateRootBlock();
        // the root block has been written in this transaction, so it is overwritten in
        // place
        long offset = replaceBlock(superBlock.rootBlock, rootBlock, RefMode.TRANSFER);
        if (offset != superBlock.rootBlock)
            throw new IllegalStateException("Root block was not overwritten in place");
    }

    private void updateRootBlock() {
        for (var entry : freeSpaceTrees.entrySet())
            rootBlock.setFreeTreeRoot(entry.getKey(), entry.getValue().rootOffset);
        rootBlock.refCountTree.blockOffset = refCountTree.rootOffset;
    }

    /**
     * Waits until the operating system has written all committed data to the device, so it
     * survives a power failure.
     */
    public void force() {
        try {
            file.getFD().sync();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void commit() {
        beforeCommit.trigger(null);
        flushRootBlockHandles();

        // do an initial write of the root block, ensuring that all ref counts are
        // updated and that the corresponding block is allocated.
        {
            updateRootBlock();
            long previousRootOffset = superBlock.rootBlock;
            // Replace the previous root block in TRANSFER mode: its references move to the
            // new root block, so the roots of unchanged trees are kept, while replaced
            // tree roots and handle targets are released.
            superBlock.rootBlock = replaceBlock(previousRootOffset, rootBlock, RefMode.TRANSFER);
            incrementRefCount(new BlockRef(superBlock.rootBlock, RootBlock.getBlockType(this)));
            decrementRefCount(new BlockRef(previousRootOffset, RootBlock.getBlockType(this)));
        }

        applyRefCountUpdatesAndRemovePendingFreeTreeRemovals();

        // Now all the heavy lifting is completed. We'll only touch the meta free tree
        // when allocating space (when extending the meta area) to persist the deferred
        // lists
        var persistors = new ArrayList<DeferredPersistor>();
        persistors.add(persistPendingMetaFreeTreeRemovalList());
        persistors.add(writeDeferredFreeBlockHeads());
        while (true) {
            updateAndWriteRootBlock();
            // Allocations can modify the free space trees, dropping references to
            // exclusive tree nodes. Release them before settling.
            boolean allAllocated = refCountUpdates.isEmpty();
            applyRefCountUpdates();
            // All persistors might need new blocks allocated, but they should
            // eventually eventually settle
            for (DeferredPersistor persistor : persistors) {
                if (!persistor.blockAllocator.get()) {
                    allAllocated = false;
                }
            }
            if (allAllocated)
                break;
        }
        for (DeferredPersistor persistor : persistors)
            persistor.persist.run();

        // prepare and write the root block (already allocated)
        updateAndWriteRootBlock();
        if (!refCountUpdates.isEmpty())
            throw new IllegalStateException("Reference count updates remaining after final root block write: "
                    + refCountUpdates.entrySet());

        // perform the commit
        flushModified();
        writeSuperBlock();

        // prepare next transaction
        // ------------------------

        // clear the modified blocks
        modifiedBlocks.clear();
        referencesTransferred.clear();

        // start with fresh free blocks
        Stream.of(Area.values()).forEach(area -> freeBlocks.put(area, new TreeSet<>()));
        freeSpaceAllocationOffset.clear();

        // switch to new deferred free block heads, such that freeing blocks of the last
        // transaction will use the new heads
        initializeDeferredFreeBlockHeads();

        // add deferred free blocks to the free tree and initialize the deferred free
        // block heads
        addDeferredFreeBlocksToFreeTree();

        // add blocks of the pending meta free tree removal list to the deferred
        // free blocks
        // important: needs to be done after adding deferred free blocks of the last
        // transaction to the free tree, otherwise they would be freed right away
        addListBlocksToDeferredFreeBlocks(rootBlock.pendingMetaFreeTreeRemovalList.value, Area.META);

    }

    private void addListBlocksToDeferredFreeBlocks(long offset, Area area) {
        Set<Long> visited = new HashSet<>();
        while (offset != 0) {
            validateBlockOffset(offset, blockSize(area), "deferred list block");
            if (!visited.add(offset))
                throw new IllegalStateException("Cycle in deferred list");
            var block = ByteBuffer.wrap(readBlock(offset, area));
            addToDeferredFreeBlocks(offset, area);

            // read the offset of the next block
            offset = block.getLong();
        }
    }

    private void flushModified() {
        for (var entry : modifiedBlocks.entrySet()) {
            if (entry.getValue() != null && entry.getValue().data() != null)
                writeToDisk(entry.getKey(), entry.getValue().data());
        }
        modifiedBlocks.clear();
    }

    private void writeToDisk(long offset, byte[] data) {
        try {
            file.seek(offset);
            file.write(data);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private byte[] readFromDisk(long offset, int size) {
        try {
            byte[] buf = new byte[size];
            file.seek(offset);
            file.readFully(buf);
            return buf;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] u64(long value) {
        return ByteBuffer.allocate(8).putLong(value).array();
    }

    private static long toLong(byte[] value) {
        return ByteBuffer.wrap(value).getLong();
    }

    @Override
    public void close() {
        if (file != null) {
            try {
                file.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            file = null;
        }
    }

    public long getRefPersistedCount(long blockOffset) {
        var value = refCountTree.get(blockOffset);
        return value == null ? 0 : value;
    }
}