package com.github.ruediste.p2psync.device;

import java.net.InetAddress;
import java.time.Duration;
import java.util.Objects;

/**
 * How a device takes part in the network.
 *
 * @param listenAddress       multiaddress to listen on; port 0 selects a free
 *                            port
 * @param discoverPeers       whether to discover other devices in the local
 *                            network using mDNS
 * @param mdnsAddress         the only local address to use for mDNS, or {@code
 *                            null} for all suitable network interfaces
 * @param syncInterval        the pause between two cycles retrieving operations
 *                            from the other devices, or {@code null} to neither
 *                            retrieve them automatically nor notify the others
 *                            of changes
 * @param logMaintenanceDelay how long to wait for further changes before
 *                            acknowledging the operations merged and removing
 *                            old
 *                            ones. Neither is done if {@code syncInterval} is
 *                            {@code null}
 */
public record NetworkConfig(String listenAddress, boolean discoverPeers, InetAddress mdnsAddress,
        Duration syncInterval, Duration logMaintenanceDelay) {
    private static final Duration DEFAULT_SYNC_INTERVAL = Duration.ofMinutes(1);
    private static final Duration DEFAULT_LOG_MAINTENANCE_DELAY = Duration.ofMinutes(1);

    public NetworkConfig {
        Objects.requireNonNull(listenAddress, "listenAddress");
        Objects.requireNonNull(logMaintenanceDelay, "logMaintenanceDelay");
    }

    /** Uses the default {@link #logMaintenanceDelay}. */
    public NetworkConfig(String listenAddress, boolean discoverPeers, InetAddress mdnsAddress,
            Duration syncInterval) {
        this(listenAddress, discoverPeers, mdnsAddress, syncInterval, DEFAULT_LOG_MAINTENANCE_DELAY);
    }

    /** Listens on all interfaces and discovers the devices of the local network. */
    public static NetworkConfig localNetwork() {
        return new NetworkConfig("/ip4/0.0.0.0/tcp/0", true, null, DEFAULT_SYNC_INTERVAL);
    }

    /** Listens on the loopback interface only, without discovery. */
    public static NetworkConfig loopback() {
        return new NetworkConfig("/ip4/127.0.0.1/tcp/0", false, null, DEFAULT_SYNC_INTERVAL);
    }

    /** The same configuration with another {@link #syncInterval}. */
    public NetworkConfig withSyncInterval(Duration interval) {
        return new NetworkConfig(listenAddress, discoverPeers, mdnsAddress, interval, logMaintenanceDelay);
    }

    /** The same configuration with another {@link #logMaintenanceDelay}. */
    public NetworkConfig withLogMaintenanceDelay(Duration delay) {
        return new NetworkConfig(listenAddress, discoverPeers, mdnsAddress, syncInterval, delay);
    }
}
