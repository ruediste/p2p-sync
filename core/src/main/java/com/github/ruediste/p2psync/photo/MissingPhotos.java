package com.github.ruediste.p2psync.photo;

import java.time.Instant;

/**
 * The full files which are not where they belong, in the library and the albums of a profile.
 * According to what the device has recorded, so it also works for devices which never connect to
 * this one.
 *
 * @param files        those missing on a device which keeps all photos, including the recycle bin.
 *                     0 for other devices
 * @param bytes        the size of these
 * @param overdue      how many of them have been missing for longer than the user has configured
 * @param since        when the first of the missing files should have arrived, {@code null} if
 *                     none is missing
 * @param reason       {@code null} if none is missing
 * @param waiting      the files the device only stores until enough others keep them
 * @param waitingBytes the size of these
 * @param asOf         up to when the changes of the device are known, {@code null} if nothing is
 *                     known yet
 */
public record MissingPhotos(int files, long bytes, int overdue, Instant since, Reason reason, int waiting,
        long waitingBytes, Instant asOf) {
    /** Why files are missing. */
    public enum Reason {
        /** The device does not accept further files. */
        NO_SPACE,
        /** No device has the files anymore. */
        NOT_AVAILABLE,
        NOT_TRANSFERRED
    }
}
