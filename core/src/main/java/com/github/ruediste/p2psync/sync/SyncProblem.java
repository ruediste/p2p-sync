package com.github.ruediste.p2psync.sync;

import java.time.Instant;

/**
 * Why nothing can be retrieved from another device at the moment. It remains until this has
 * succeeded, also while trying again. Not stored.
 *
 * @param photoFiles  whether it concerns the full files of photos, otherwise the operations
 * @param since       when it occurred first
 * @param nextAttempt when the device is used again, {@code null} if this happens in the next
 *                    cycle
 * @param details     the technical message
 */
public record SyncProblem(Kind kind, boolean photoFiles, Instant since, Instant nextAttempt, String details) {

    public enum Kind {
        /** The device has been found, but connecting to it fails. */
        UNREACHABLE,
        /** The transfer was interrupted. */
        TRANSFER_FAILED,
        /** The other device sent invalid data. */
        INVALID_DATA,
        /** The other device did not accept the proof that this one hosts the profile. */
        NOT_ACCEPTED,
        /** This device is missing changes which the other one does not have anymore. */
        MISSING_CHANGES,
        /** This device has been removed from the unit. */
        THIS_DEVICE_REMOVED,
        /** The other device has been removed from the unit. */
        OTHER_DEVICE_REMOVED,
        /** The profile may not access the unit anymore. */
        NO_ACCESS
    }

    /** The same problem when it occurs again. */
    SyncProblem repeatedAfter(SyncProblem previous) {
        return previous == null || previous.kind != kind ? this
                : new SyncProblem(kind, photoFiles, previous.since, nextAttempt, details);
    }
}
