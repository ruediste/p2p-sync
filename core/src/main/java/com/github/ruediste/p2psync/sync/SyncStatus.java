package com.github.ruediste.p2psync.sync;

import java.time.Instant;

/**
 * How the synchronization of a profile with other devices is going, to be shown to
 * the user of the application. Not stored: it describes what happened since the
 * network was started.
 *
 * @param devices       the number of devices hosting the profile which are known at
 *                      the moment
 * @param transfer      the running transfer, {@code null} if there is none
 * @param lastCompleted when all operations of another device have last been
 *                      retrieved, {@code null} if this has not happened yet
 * @param problem       why operations could not be retrieved from a device
 *                      hosting the profile, {@code null} if there is no such device.
 *                      If no device hosting the profile is known, a problem with any
 *                      other device is reported, as it could be the one hosting
 *                      the profile.
 * @param lostSupplier  the device from which a unit is being joined if it cannot
 *                      be used at the moment, {@code null} otherwise. The profile
 *                      can wait for it, or switch to another one.
 * @param joinOutdated  whether another device has rejected to add this one, as the application
 *                      has to be updated before. See also
 *                      {@link OperationBasedSyncUnit#isUpdateRequired()}.
 */
public record SyncStatus(int devices, Transfer transfer, Instant lastCompleted, String problem,
        LostSupplier lostSupplier, boolean joinOutdated) {

    /**
     * @param deviceName     the name of the device
     * @param otherAvailable whether another device hosting the profile is known
     */
    public record LostSupplier(String deviceName, boolean otherAvailable) {
    }

    /** What has been received during a transfer. The total amount is not known. */
    public record Transfer(int operations, long bytes) {
    }
}
