package com.github.ruediste.p2psync.libp2p.core;

import java.util.Objects;

import com.github.ruediste.p2psync.libp2p.crypto.PubKey;

/**
 * The authenticated peer at the other end of a secured connection, together
 * with the channel binding of that connection.
 *
 * <p>
 * The channel binding is the final hash of the security handshake. Both ends of
 * a connection see the same value, and it is different for every connection. A
 * signature which includes it is therefore only valid on this connection and
 * cannot be forwarded to another one.
 */
public final class RemotePeer {
    private final PubKey publicKey;
    private final PeerId id;
    private final byte[] channelBinding;

    public RemotePeer(PubKey publicKey, byte[] channelBinding) {
        this.publicKey = Objects.requireNonNull(publicKey, "publicKey");
        this.id = PeerId.fromPubKey(publicKey);
        this.channelBinding = channelBinding.clone();
    }

    public PeerId id() {
        return id;
    }

    public PubKey publicKey() {
        return publicKey;
    }

    /** The final handshake hash of the connection. */
    public byte[] channelBinding() {
        return channelBinding.clone();
    }
}
