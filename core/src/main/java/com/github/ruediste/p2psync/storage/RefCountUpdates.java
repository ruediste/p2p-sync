package com.github.ruediste.p2psync.storage;

import java.util.HashMap;
import java.util.Map.Entry;
import java.util.Set;

import com.github.ruediste.p2psync.storage.BlockType.BlockRef;

public class RefCountUpdates {
    private final DataStorage storage;

    /**
     * Updates store absolute reference counts. A block allocated in the current
     * transaction is freed immediately if its count becomes 0. A previously
     * committed block that reaches zero is released at commit time and only put
     * on the deferred free list, because the previous superblock can still reach
     * it until the commit point.
     * 
     * <p>
     * References to exclusive blocks are tracked the same way, but their counts are
     * not stored in the ref count tree. Within a transaction, an exclusive block
     * can temporarily be referenced more than once (for example while a reference
     * is moved between blocks), but at the end of the transaction the count must
     * be 0 or 1.
     */
    private HashMap<Long, RefCountUpdates.RefCountUpdate> refCountUpdates = new HashMap<>();

    public RefCountUpdates(DataStorage storage) {
        this.storage = storage;
    }

    public static class RefCountUpdate {
        long initialCount;
        long count;
        public final BlockType<?> blockType;

        RefCountUpdate(BlockType<?> type, long initialCount) {
            this.blockType = type;
            this.initialCount = initialCount;
            this.count = initialCount;
        }

        public static RefCountUpdate create(BlockType<?> type) {
            return new RefCountUpdate(type, 0);
        }

        @Override
        public String toString() {
            return count +
                    "@" + blockType.area;
        }
    }

    public void clear() {
        refCountUpdates.clear();
    }

    public RefCountUpdate getOrCreate(BlockRef ref) {
        return getOrCreate(ref.blockOffset(), ref.type());
    }

    public RefCountUpdate getOrCreate(long blockOffset, BlockType<?> type) {
        return refCountUpdates.computeIfAbsent(blockOffset, k -> {
            return new RefCountUpdate(type, initialCount(blockOffset, type));
        });
    }

    private long initialCount(long blockOffset, BlockType<?> type) {
        if (type.exclusive) {
            // Exclusive blocks allocated in the current transaction get an update upon
            // allocation, which is kept until the commit. Without an update, the block
            // is committed and therefore referenced exactly once.
            return 1;
        }
        return storage.getRefPersistedCount(blockOffset);
    }

    public boolean isEmpty() {
        return refCountUpdates.isEmpty();
    }

    public RefCountUpdate create(long blockOffset, BlockType<?> type, long count) {
        var update = new RefCountUpdate(type, count);
        refCountUpdates.put(blockOffset, update);
        return update;
    }

    public RefCountUpdate get(long blockOffset) {
        return refCountUpdates.get(blockOffset);
    }

    public void remove(long blockOffset) {
        refCountUpdates.remove(blockOffset);
    }

    public boolean containsKey(long offset) {
        return refCountUpdates.containsKey(offset);
    }

    public Set<Entry<Long, RefCountUpdate>> entrySet() {
        return refCountUpdates.entrySet();
    }
}
