package com.github.ruediste.p2psync.storage;

/**
 * Controls how reference counts are updated when writing a new version of a
 * block in the copy-on-write graph.
 *
 * <p>
 * When a new version of a block is created, the reference counts of the blocks
 * it references must be maintained. The mode determines what is known about the
 * old version of the block and therefore which updates are necessary. See
 * {@code doc/data-storage.md} for details.
 */
public enum RefMode {
    /**
     * There is exactly one path from the root to the block, so the old version
     * is no longer referenced as soon as the current transaction is committed.
     * No reference counting is required, as it adds no value. On the flip side,
     * the block cannot be referenced from multiple other blocks or snapshots.
     */
    EXCLUSIVE,

    /**
     * There is exactly one existing reference to the old version, which is
     * moved to the new version upon commit. Reference counting is still
     * necessary, as additional references may be created in the future.
     *
     * <p>
     * Children referenced by both the old and the new version keep their
     * reference count, so their counts need not be updated or even read. The
     * ref count of children only referenced by the old version must be decremented,
     * the ref count of children newly referenced by the new version must be
     * incremented.
     *
     * <p>
     * When traversing downwards, encountering a child with a reference count
     * greater than one switches to {@link #RETAIN}, as the old version of that
     * child remains referenced after the commit.
     */
    TRANSFER,

    /**
     * The old version of the block remains referenced after the commit, so the
     * reference count of every block referenced by the new version must be
     * incremented. This mode is transitive: all descendants remain referenced
     * as well, since the old version of the block stays reachable.
     */
    RETAIN
}
