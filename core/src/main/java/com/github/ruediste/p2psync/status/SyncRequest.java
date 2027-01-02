package com.github.ruediste.p2psync.status;

import java.util.ArrayList;
import java.util.List;

import com.github.ruediste.p2psync.status.OtherDevices.OtherDevice;

/**
 * What the user is told after asking to synchronize now.
 *
 * @param own    the other devices of the user
 * @param others the number of connected devices of contacts and other members
 */
public record SyncRequest(OtherDevices own, int others) {
    /** The devices of the user with which synchronizing is tried, also if it has failed before. */
    public List<OtherDevice> requested() {
        var result = new ArrayList<>(own.connectedDevices());
        result.addAll(own.failingDevices());
        return result;
    }
}
