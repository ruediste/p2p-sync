package com.github.ruediste.p2psync.reception;

import java.time.Instant;

import com.github.ruediste.p2psync.photo.MissingPhotos;

/**
 * A device has been missing something for longer than the user has configured, see
 * {@link ReceptionOverviewService}.
 */
public sealed interface ReceptionWarning {
    /** The device which is missing something. */
    String device();

    /** Since when. */
    Instant since();

    /**
     * Another device is missing the changes of all others. It can also just be switched off.
     *
     * @param since when it was last up to date
     */
    record OutdatedDevice(String device, Instant since) implements ReceptionWarning {
    }

    /**
     * A device is missing the changes of another one, although it has received those of others.
     *
     * @param local  whether it is this device
     * @param author the device whose changes are missing
     */
    record MissingChanges(String device, boolean local, String author, Instant since) implements ReceptionWarning {
    }

    /**
     * A device which keeps all photos is missing some of them.
     *
     * @param local whether it is this device
     * @param files the number of files which have been missing for too long
     */
    record MissingFiles(String device, boolean local, int files, MissingPhotos.Reason reason, Instant since)
            implements ReceptionWarning {
    }
}
