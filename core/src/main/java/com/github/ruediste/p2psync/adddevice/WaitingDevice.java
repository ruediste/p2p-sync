package com.github.ruediste.p2psync.adddevice;

import com.github.ruediste.p2psync.libp2p.core.PeerId;

/**
 * A device on which the user wants to use an existing profile.
 *
 * @param name chosen by the device, which can pretend to be another one
 */
public record WaitingDevice(PeerId id, String name) {
}
