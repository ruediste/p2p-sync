package com.github.ruediste.p2psync.sync;

import java.util.Set;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;

/**
 * Is told by the {@link SyncService} how retrieving the operations from a device
 * is going. All methods are called by the retrieving thread, without holding
 * the device lock.
 */
interface RetrievalObserver {
    /** Whether to end as soon as possible. */
    boolean isStopped();

    /**
     * Whether to interrupt the transfer of a unit which is not urgent, as something
     * else has to be transferred first. The data received so far is kept.
     */
    default boolean hasToYield() {
        return false;
    }

    /**
     * @param units the units of this device with a profile hosted by the other device,
     *              which
     *              is therefore asked for them
     */
    default void hosted(Set<FullGuid> units) {
    }

    /** Called when the other device has told which participant of a unit it is. */
    default void participant(FullGuid unit, ParticipantId participant) {
    }

    /**
     * Called whenever some of the operations of a unit have been stored.
     *
     * @param operations the number of operations received completely in this
     *                   transfer
     * @param bytes      the amount of data received in this transfer
     */
    default void received(FullGuid unit, int operations, long bytes) {
    }

    /**
     * Called after merging the operations received. Not called if the transfer was
     * interrupted.
     */
    default void finished(FullGuid unit, SyncResult result) {
    }
}
