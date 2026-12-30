package com.github.ruediste.p2psync.adddevice;

import java.util.function.Consumer;

import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;

/**
 * Transfers an access key to a new device after the PIN was verified, see
 * {@code doc/add-device.md}. The application controllers of both sides decide what is
 * sent.
 */
public final class AddDeviceProtocol implements ProtocolBinding<P2PStream, Void> {
    public static final String PROTOCOL = "/p2p-sync/add-device/1.0.0";

    private final PeerId self;
    private final Consumer<AddDeviceChannel> handler;

    /**
     * @param handler called when another device wants to transfer an access key.
     *                Blocks until this has been completed.
     */
    public AddDeviceProtocol(PeerId self, Consumer<AddDeviceChannel> handler) {
        this.self = self;
        this.handler = handler;
    }

    @Override
    public ProtocolDescriptor getProtocolDescriptor() {
        return new ProtocolDescriptor(PROTOCOL);
    }

    /** Called by the existing device. */
    AddDeviceChannel open(Connection connection) {
        return new AddDeviceChannel(connection.muxerSession().createStream(this), self);
    }

    @Override
    public P2PStream initInitiator(P2PStream stream, String selectedProtocol) {
        return stream;
    }

    @Override
    public Void initResponder(P2PStream stream, String selectedProtocol) {
        try (var channel = new AddDeviceChannel(stream, self)) {
            handler.accept(channel);
        }
        return null;
    }
}
