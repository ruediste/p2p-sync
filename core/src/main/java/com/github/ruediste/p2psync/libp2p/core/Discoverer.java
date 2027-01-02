package com.github.ruediste.p2psync.libp2p.core;

import java.util.concurrent.CompletableFuture;

/**
 * A peer discovery mechanism, e.g. LAN mDNS.
 *
 * <p>
 * Ported from {@code io.libp2p.discovery.Discoverer} (jvm-libp2p).
 */
public interface Discoverer {

    CompletableFuture<Void> start(PeerListener newPeerFoundListener);

    CompletableFuture<Void> stop();

    /**
     * Has to be called if a discovered peer could not be reached, as it can disappear without
     * saying goodbye. Asks it to announce itself. If it does not answer, {@link
     * PeerListener#peerLost} is called. If it answers with another address, {@link
     * PeerListener#peerFound} is called.
     *
     * @return completed afterwards
     */
    CompletableFuture<Void> verify(PeerId peer);

}
