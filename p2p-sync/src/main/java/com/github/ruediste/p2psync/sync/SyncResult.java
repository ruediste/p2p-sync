package com.github.ruediste.p2psync.sync;

/**
 * The outcome of retrieving operations from another node.
 *
 * @param operations the number of operations received completely. They are kept
 *                   in any case.
 */
public record SyncResult(Status status, int operations) {

    public enum Status {
        /** All operations of the other node are available on this node. */
        COMPLETED,
        /** The other node does not host the user. */
        NOT_HOSTED,
        /** The other node hosts the user, but its sync unit is not available there. */
        UNIT_UNAVAILABLE,
        /** The other node did not accept the proof that this node hosts the user. */
        NOT_PROVEN,
        /**
         * The other node sent invalid data. It should not be used again for some time.
         */
        INVALID,
        /** Operations are being retrieved from another node already. */
        BUSY
    }
}
