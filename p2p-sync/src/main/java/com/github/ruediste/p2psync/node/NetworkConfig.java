package com.github.ruediste.p2psync.node;

import java.net.InetAddress;
import java.util.Objects;

/**
 * How a node takes part in the network.
 *
 * @param listenAddress  multiaddress to listen on; port 0 selects a free port
 * @param discoverPeers  whether to discover other nodes in the local network
 *                       using mDNS
 * @param mdnsAddress    the only local address to use for mDNS, or {@code null}
 *                       for all suitable network interfaces
 */
public record NetworkConfig(String listenAddress, boolean discoverPeers, InetAddress mdnsAddress) {
    public NetworkConfig {
        Objects.requireNonNull(listenAddress, "listenAddress");
    }

    /** Listens on all interfaces and discovers the nodes of the local network. */
    public static NetworkConfig localNetwork() {
        return new NetworkConfig("/ip4/0.0.0.0/tcp/0", true, null);
    }

    /** Listens on the loopback interface only, without discovery. */
    public static NetworkConfig loopback() {
        return new NetworkConfig("/ip4/127.0.0.1/tcp/0", false, null);
    }
}
