package com.github.ruediste.p2psync.sync;

import java.util.Set;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Unit.UnitRequirementProto;

/**
 * The outcome of retrieving operations, or a snapshot, from another device.
 *
 * @param operations the number of operations received completely. They are kept
 *                   in any case. 0 when retrieving a snapshot.
 * @param removal    only for {@link Status#PARTICIPANT_REMOVED} and
 *                   {@link Status#PROFILE_REMOVED} when retrieving operations,
 *                   {@code null} otherwise
 * @param requirement what this device has to support to join using the other one,
 *                   {@code null} if it is not known
 */
public record SyncResult(Status status, int operations, Removal removal, UnitRequirementProto requirement) {

    public SyncResult(Status status, int operations) {
        this(status, operations, null, null);
    }

    /**
     * The removal of this device as reported by another one.
     *
     * @param removedBy     the operation, {@code null} if the other device does not
     *                      know this one
     * @param receivedClock the clock value of the last operation of this device the
     *                      other one has received, 0 if there is none
     * @param completed     whether the other device cannot merge operations of this
     *                      one anymore
     * @param removed       all devices which have been removed according to the other
     *                      one
     */
    public record Removal(TimestampP2P removedBy, long receivedClock, boolean completed,
            Set<ParticipantId> removed) {
    }

    public enum Status {
        /** All operations of the other device are available on this device. */
        COMPLETED,
        /** The other device does not host the profile. */
        NOT_HOSTED,
        /** The other device hosts the profile, but its sync unit is not available there. */
        UNIT_UNAVAILABLE,
        /** The other device did not accept the proof that this device hosts the profile. */
        NOT_PROVEN,
        /** This device has been removed from the unit, and has to join again. */
        PARTICIPANT_REMOVED,
        /** The profiles of this device may not access the unit anymore. */
        PROFILE_REMOVED,
        /** The other device has been removed from the unit. */
        PEER_REMOVED,
        /**
         * This device is missing operations which the other one has removed from its log.
         */
        TRUNCATED,
        /**
         * The other device sent invalid data. It should not be used again for some time.
         */
        INVALID,
        /**
         * The application of this device has to be updated to receive the remaining operations,
         * or to join the unit. Not a failure of the other device.
         */
        UPDATE_REQUIRED,
        /**
         * The remaining operations can only be received after merging those received so far, as
         * they depend on whether another device has activated an unsupported unit version.
         */
        MERGE_REQUIRED,
        /** Operations are being retrieved from another device already. */
        BUSY;

        static Status of(SyncRejectionProto rejection) throws InvalidDataException {
            return switch (rejection) {
                case SYNC_NOT_HOSTED -> NOT_HOSTED;
                case SYNC_UNIT_UNAVAILABLE -> UNIT_UNAVAILABLE;
                case SYNC_NOT_PROVEN -> NOT_PROVEN;
                case SYNC_TRUNCATED -> TRUNCATED;
                case SYNC_PARTICIPANT_REMOVED -> PARTICIPANT_REMOVED;
                case SYNC_PROFILE_REMOVED -> PROFILE_REMOVED;
                case SYNC_UPDATE_REQUIRED -> UPDATE_REQUIRED;
                default -> throw new InvalidDataException("Unknown rejection");
            };
        }
    }
}
