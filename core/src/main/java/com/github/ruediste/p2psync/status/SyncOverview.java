package com.github.ruediste.p2psync.status;

import java.time.Instant;
import java.util.List;

import com.github.ruediste.p2psync.photo.MissingPhotos;
import com.github.ruediste.p2psync.reception.ReceptionOverview.DeviceReception;
import com.github.ruediste.p2psync.reception.ReceptionWarning;
import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.sync.SyncProblem;
import com.github.ruediste.p2psync.sync.SyncUnitType;

/**
 * What this device is doing at the moment to synchronize the data of a profile.
 *
 * @param devices          the devices of the user, this one first
 * @param transfers        the running transfers from these
 * @param lastSynchronized when all changes to the data of the profile of another device have
 *                         last been retrieved since the network was started, {@code null} if
 *                         this has not happened yet
 * @param others           the names of the other people whose devices this one is connected
 *                         to, and of the devices of other profiles on this device
 * @param unknown          the number of connected devices about which nothing is known
 * @param unknownProblems  the problems of devices which have not told yet who they are. They
 *                         could be those of strangers.
 * @param warnings         the devices which have been missing something for too long
 */
public record SyncOverview(State state, List<DeviceSync> devices, List<Transfer> transfers, Instant lastSynchronized,
        List<String> others, int unknown, List<SyncProblem> unknownProblems,
        List<ReceptionWarning> warnings) {

    /** The most important one. */
    public enum State {
        UPDATE_REQUIRED, SYNCHRONIZING, PROBLEM, CONNECTED, NOT_CONNECTED,
        /** There is no other device of the user which could be connected. */
        SINGLE_DEVICE
    }

    /**
     * A device of the user.
     *
     * @param connected whether there is a connection. Also true for this device
     * @param problem   why nothing can be retrieved from it, {@code null} if there is none
     * @param reception what it has received from the others
     * @param photos    the photos which are missing there, {@code null} if it is not known yet
     */
    public record DeviceSync(Participant device, boolean connected, SyncProblem problem, DeviceReception reception,
            MissingPhotos photos) {
    }

    /**
     * A running transfer from another device of the user.
     *
     * @param type       of the unit whose operations are transferred, {@code null} for the
     *                   files of photos
     * @param deviceName the other device
     */
    public record Transfer(SyncUnitType type, String deviceName, long bytes) {
    }

    /** The number of other devices of the user this one is connected to. */
    public long connectedDevices() {
        return devices.stream().filter(other -> other.connected() && !other.device().local()).count();
    }
}
