package com.github.ruediste.p2psync.status;

import java.util.List;

import com.github.ruediste.p2psync.profile.PersonNames.PersonName;
import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.sync.SyncProblem;

/**
 * Which other devices have the data of a profile, a folder or an album, and whether they can be
 * reached at the moment. "There is no other device" must not be confused with "none can be
 * reached", as the data is only on this device in the first case.
 *
 * @param devices   those of the user first. Empty if they are not known, as the data is not
 *                  available on this device. Then, there can nevertheless be some connected ones
 * @param connected the number of devices this one is connected to
 */
public record OtherDevices(State state, List<OtherDevice> devices, int connected) {
    /** More devices are only counted instead of naming them. */
    private static final int MAX_NAMED = 3;

    public enum State {
        /** The data is only on this device, which is the only one of the user. */
        SINGLE_DEVICE,
        /** The user has other devices, but none of them, and nobody else, has the folder or album. */
        ONLY_HERE,
        /**
         * The data is not available on this device, so it is not known which others have it. None
         * has been found.
         */
        UNKNOWN,
        /** This device is not connected to the network. */
        NO_NETWORK,
        /** None can be found in the network. They are switched off or somewhere else. */
        NOT_REACHABLE,
        /** There is no working connection, but at least one has been found and cannot be used. */
        FAILING,
        /** At least one is connected. */
        CONNECTED
    }

    /**
     * @param owner     who the device belongs to, {@code null} if it is one of the user
     * @param connected whether there is a connection, and no problem
     * @param problem   why nothing can be retrieved from it although it has been found in the
     *                  network, {@code null} if there is none
     */
    public record OtherDevice(Participant device, PersonName owner, boolean connected, SyncProblem problem) {
        public boolean failing() {
            return problem != null;
        }
    }

    public List<OtherDevice> connectedDevices() {
        return devices.stream().filter(OtherDevice::connected).toList();
    }

    public List<OtherDevice> failingDevices() {
        return devices.stream().filter(OtherDevice::failing).toList();
    }

    /** Whether the devices should be named. Otherwise, there are too many or they are not known. */
    public static boolean canBeNamed(List<OtherDevice> devices) {
        return !devices.isEmpty() && devices.size() <= MAX_NAMED;
    }
}
