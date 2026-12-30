package com.github.ruediste.p2psync.adddevice;

import java.util.Optional;
import java.util.function.Supplier;

import com.github.ruediste.p2psync.device.RequestProtocol;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.profile.ProfileNames;
import com.github.ruediste.p2psync.proto.AddDevice.WaitingDeviceRequestProto;
import com.github.ruediste.p2psync.proto.AddDevice.WaitingDeviceResponseProto;

/**
 * Finds the devices on which the user wants to use an existing profile, see
 * {@code doc/add-device.md}.
 */
public final class WaitingDeviceProtocol extends RequestProtocol<WaitingDeviceRequestProto> {
    public static final String PROTOCOL = "/p2p-sync/waiting-device/1.0.0";

    private final Supplier<Optional<String>> waitingName;

    /** @param waitingName the name of this device while it is waiting */
    public WaitingDeviceProtocol(Supplier<Optional<String>> waitingName) {
        super(PROTOCOL, WaitingDeviceRequestProto.parser());
        this.waitingName = waitingName;
    }

    /** Returns the name of the device at the other end if it is waiting. */
    Optional<String> request(Connection connection) {
        var response = exchange(connection.muxerSession(), WaitingDeviceRequestProto.getDefaultInstance(),
                WaitingDeviceResponseProto.parser());
        if (!response.getWaiting())
            return Optional.empty();
        String name = ProfileNames.clean(response.getDeviceName());
        return Optional.of(name.isEmpty() ? "Unnamed device" : name);
    }

    @Override
    protected WaitingDeviceResponseProto handle(P2PStream stream, WaitingDeviceRequestProto request) {
        return waitingName.get().map(name -> WaitingDeviceResponseProto.newBuilder().setWaiting(true)
                .setDeviceName(name).build()).orElse(WaitingDeviceResponseProto.getDefaultInstance());
    }
}
