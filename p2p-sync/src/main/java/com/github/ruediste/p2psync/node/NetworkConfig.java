package com.github.ruediste.p2psync.node;

import java.net.InetAddress;
import java.time.Duration;
import java.util.Objects;

/**
 * How a node takes part in the network.
 *
 * @param listenAddress  multiaddress to listen on; port 0 selects a free port
 * @param discoverPeers  whether to discover other nodes in the local network
 *                       using mDNS
 * @param mdnsAddress    the only local address to use for mDNS, or {@code null}
 *                       for all suitable network interfaces
 * @param syncInterval   the pause between two cycles retrieving operations from the
 *                       other nodes, or {@code null} to neither retrieve them
 *                       automatically nor notify the others of changes
 */
public record NetworkConfig(String listenAddress, boolean discoverPeers, InetAddress mdnsAddress,
        Duration syncInterval) {
    private static final Duration DEFAULT_SYNC_INTERVAL = Duration.ofMinutes(1);

    public NetworkConfig {
        Objects.requireNonNull(listenAddress, "listenAddress");
    }

    /** Listens on all interfaces and discovers the nodes of the local network. */
    public static NetworkConfig localNetwork() {
        return new NetworkConfig("/ip4/0.0.0.0/tcp/0", true, null, DEFAULT_SYNC_INTERVAL);
    }

    /** Listens on the loopback interface only, without discovery. */
    public static NetworkConfig loopback() {
        return new NetworkConfig("/ip4/127.0.0.1/tcp/0", false, null, DEFAULT_SYNC_INTERVAL);
    }

    /** The same configuration with another {@link #syncInterval}. */
    public NetworkConfig withSyncInterval(Duration interval) {
        return new NetworkConfig(listenAddress, discoverPeers, mdnsAddress, interval);
    }
}
