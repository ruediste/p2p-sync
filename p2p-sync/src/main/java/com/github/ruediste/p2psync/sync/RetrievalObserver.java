package com.github.ruediste.p2psync.sync;

import java.util.Set;

import com.github.ruediste.p2psync.identity.UserId;

/**
 * Is told by the {@link SyncService} how retrieving the operations from a node
 * is going. All methods are called by the retrieving thread, without holding
 * the node lock.
 */
interface RetrievalObserver {
    /** Whether to end as soon as possible. */
    boolean isStopped();

    /**
     * @param users the users of this node which are hosted by the other node as
     *              well
     */
    default void hosted(Set<UserId> users) {
    }

    /**
     * Called whenever some of the operations of a user have been stored.
     *
     * @param operations the number of operations received completely in this
     *                   transfer
     * @param bytes      the amount of data received in this transfer
     */
    default void received(UserId user, int operations, long bytes) {
    }

    /**
     * Called after merging the operations received. Not called if the transfer was
     * interrupted.
     */
    default void finished(UserId user, SyncResult result) {
    }
}
