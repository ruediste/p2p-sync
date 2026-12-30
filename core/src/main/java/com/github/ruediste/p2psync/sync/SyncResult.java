package com.github.ruediste.p2psync.sync;

import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;

/**
 * The outcome of retrieving operations, or a snapshot, from another node.
 *
 * @param operations the number of operations received completely. They are kept
 *                   in any case. 0 when retrieving a snapshot.
 * @param removal    only for {@link Status#PARTICIPANT_REMOVED} and
 *                   {@link Status#USER_REMOVED} when retrieving operations,
 *                   {@code null} otherwise
 */
public record SyncResult(Status status, int operations, Removal removal) {

    public SyncResult(Status status, int operations) {
        this(status, operations, null);
    }

    /**
     * The removal of this node as reported by another one.
     *
     * @param removedBy     the operation, {@code null} if the other node does not
     *                      know this one
     * @param receivedClock the clock value of the last operation of this node the
     *                      other one has received, 0 if there is none
     * @param completed     whether the other node cannot merge operations of this
     *                      one anymore
     */
    public record Removal(TimestampP2P removedBy, long receivedClock, boolean completed) {
    }

    public enum Status {
        /** All operations of the other node are available on this node. */
        COMPLETED,
        /** The other node does not host the user. */
        NOT_HOSTED,
        /** The other node hosts the user, but its sync unit is not available there. */
        UNIT_UNAVAILABLE,
        /** The other node did not accept the proof that this node hosts the user. */
        NOT_PROVEN,
        /** This node has been removed from the unit, and has to join again. */
        PARTICIPANT_REMOVED,
        /** The users of this node may not access the unit anymore. */
        USER_REMOVED,
        /** The other node has been removed from the unit. */
        PEER_REMOVED,
        /**
         * This node is missing operations which the other one has removed from its log.
         */
        TRUNCATED,
        /**
         * The other node sent invalid data. It should not be used again for some time.
         */
        INVALID,
        /** Operations are being retrieved from another node already. */
        BUSY;

        static Status of(SyncRejectionProto rejection) throws InvalidDataException {
            return switch (rejection) {
                case SYNC_NOT_HOSTED -> NOT_HOSTED;
                case SYNC_UNIT_UNAVAILABLE -> UNIT_UNAVAILABLE;
                case SYNC_NOT_PROVEN -> NOT_PROVEN;
                case SYNC_TRUNCATED -> TRUNCATED;
                case SYNC_PARTICIPANT_REMOVED -> PARTICIPANT_REMOVED;
                case SYNC_USER_REMOVED -> USER_REMOVED;
                default -> throw new InvalidDataException("Unknown rejection");
            };
        }
    }
}
