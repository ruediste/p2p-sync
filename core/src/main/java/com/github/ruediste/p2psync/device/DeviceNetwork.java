package com.github.ruediste.p2psync.device;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.adddevice.AddDeviceProtocol;
import com.github.ruediste.p2psync.adddevice.WaitingDeviceProtocol;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.core.PeerInfo;
import com.github.ruediste.p2psync.libp2p.core.PeerListener;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.host.HostBuilder;
import com.github.ruediste.p2psync.message.MessageDeliveryAppCtrl;
import com.github.ruediste.p2psync.message.MessageDeliveryService;
import com.github.ruediste.p2psync.message.MessageProtocol;
import com.github.ruediste.p2psync.photo.PhotoContentAppCtrl;
import com.github.ruediste.p2psync.photo.PhotoContentProtocol;
import com.github.ruediste.p2psync.photo.PhotoTransferService;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.reception.ReceptionProtocol;
import com.github.ruediste.p2psync.reception.ReceptionService;
import com.github.ruediste.p2psync.sync.JoinProtocol;
import com.github.ruediste.p2psync.sync.JoinResponseService;
import com.github.ruediste.p2psync.sync.JoinService;
import com.github.ruediste.p2psync.sync.LogMaintenanceAppCtrl;
import com.github.ruediste.p2psync.sync.SyncAppCtrl;
import com.github.ruediste.p2psync.sync.SyncNotificationAppCtrl;
import com.github.ruediste.p2psync.sync.SyncProtocol;
import com.github.ruediste.p2psync.sync.SyncResponseService;
import com.github.ruediste.p2psync.sync.SyncService;
import com.github.ruediste.p2psync.sync.UnitChangedProtocol;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * The networking of a running device: the libp2p host, using the device key pair as
 * its identity, the known peers, and the services exchanging data with them.
 * None of the methods may be called while holding the device lock.
 */
public final class DeviceNetwork implements AutoCloseable, PeerListener {
    private static final Logger LOG = LoggerFactory.getLogger(DeviceNetwork.class);
    private static final long START_TIMEOUT_SECONDS = 30;
    private static final long STOP_TIMEOUT_SECONDS = 10;
    private static final long CONNECT_TIMEOUT_SECONDS = 10;
    private static final long VERIFY_TIMEOUT_SECONDS = 10;
    /** Devices also answer while they are busy. */
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(5);

    public final ProfileProofProtocol profileProofs;
    public final MessageProtocol messageProtocol;
    /** Retrieving operations from other devices. */
    public final SyncService sync;
    /** Finding the devices on which the user wants to use an existing profile. */
    public final WaitingDeviceProtocol waitingDevices;
    /** Transferring an access key to one of them. */
    public final AddDeviceProtocol addDevice;
    private final UnitChangedProtocol unitChangedProtocol;
    private final ReceptionService reception;
    private final ReceptionProtocol receptionProtocol;
    /** {@code null} if operations are not retrieved automatically. */
    public final SyncAppCtrl syncCtrl;
    /** {@code null} if operations are not retrieved automatically. */
    private final SyncNotificationAppCtrl syncNotification;
    /** {@code null} if operations are not retrieved automatically. */
    private final LogMaintenanceAppCtrl logMaintenance;
    /** Retrieving photos from other devices. {@code null} like {@link #syncCtrl}. */
    public final PhotoContentAppCtrl photos;
    private final Device device;
    private final Consumer<ProfileId> profileImportedListener = this::profileImported;
    private final Consumer<Device> foldersChangedListener = ignored -> foldersChanged();
    private final Host host;
    private final boolean discoverPeers;
    final MessageDeliveryAppCtrl messageDelivery;
    /** The peers currently known by discovery. */
    private final Map<PeerId, PeerInfo> peers = new ConcurrentHashMap<>();

    DeviceNetwork(Device device, PrivKey deviceKey, NetworkConfig config) {
        this.device = device;
        discoverPeers = config.discoverPeers();
        profileProofs = new ProfileProofProtocol(device);
        messageProtocol = new MessageProtocol(device, device.messageReception, profileProofs);
        messageDelivery = new MessageDeliveryAppCtrl(device, device.messages, device.partialMessages,
                new MessageDeliveryService(device, this, device.messageReception, profileProofs, messageProtocol));
        var syncProtocol = new SyncProtocol(new SyncResponseService(device), profileProofs);
        var joinProtocol = new JoinProtocol(new JoinResponseService(device), profileProofs);
        sync = new SyncService(device, profileProofs, syncProtocol, new JoinService(device, profileProofs,
                joinProtocol));
        sync.merged.addListener(profile -> messageDelivery.messagesMerged());
        reception = new ReceptionService(device);
        receptionProtocol = new ReceptionProtocol(reception, profileProofs);
        var photoTransfers = new PhotoTransferService(device);
        var photoProtocol = new PhotoContentProtocol(photoTransfers, profileProofs);
        if (config.syncInterval() == null) {
            photos = null;
            syncCtrl = null;
            unitChangedProtocol = null;
            syncNotification = null;
            logMaintenance = null;
        } else {
            syncCtrl = new SyncAppCtrl(this, sync, config.syncInterval());
            unitChangedProtocol = new UnitChangedProtocol(syncCtrl);
            syncNotification = new SyncNotificationAppCtrl(device, this, sync, profileProofs, unitChangedProtocol);
            photos = new PhotoContentAppCtrl(device, this, profileProofs, photoProtocol, photoTransfers);
            sync.merged.addListener(photos::merged);
            logMaintenance = new LogMaintenanceAppCtrl(device, sync, config.logMaintenanceDelay());
        }
        waitingDevices = new WaitingDeviceProtocol(device.newDevice::waitingName);
        addDevice = new AddDeviceProtocol(PeerId.fromPubKey(deviceKey.publicKey()), device.newDevice::attempt);
        var builder = new HostBuilder()
                .privateKey(deviceKey)
                .listenAddress(config.listenAddress())
                .protocolHandler(profileProofs)
                .protocolHandler(messageProtocol)
                .protocolHandler(syncProtocol)
                .protocolHandler(joinProtocol)
                .protocolHandler(receptionProtocol)
                .protocolHandler(photoProtocol)
                .protocolHandler(waitingDevices)
                .protocolHandler(addDevice)
                .connectionHandler(this::connected)
                .discoveryListener(this);
        if (unitChangedProtocol != null)
            builder.protocolHandler(unitChangedProtocol);
        if (config.discoverPeers()) {
            builder.discoverMdns(true);
            if (config.mdnsAddress() != null)
                builder.discoverMdnsAddress(config.mdnsAddress());
        }
        host = builder.build();
    }

    void start() {
        try {
            await(host.start(), START_TIMEOUT_SECONDS);
            LOG.info("Network started: peer {} listening on {}, discovery enabled: {}", host.peerId(),
                    host.network().listenAddresses(), discoverPeers);
            messageDelivery.start();
            if (syncCtrl != null) {
                syncNotification.start();
                logMaintenance.start();
                syncCtrl.start();
                photos.start();
                device.profileImported.addListener(profileImportedListener);
                device.foldersChanged.addListener(foldersChangedListener);
            }
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    /** This device with the addresses it listens on. */
    public PeerInfo self() {
        return new PeerInfo(host.peerId(), host.network().listenAddresses());
    }

    @Override
    public void peerFound(PeerInfo peer) {
        if (peer.getPeerId().equals(host.peerId()))
            return;
        PeerInfo previous = peers.put(peer.getPeerId(), peer);
        // known peers are announced repeatedly
        if (previous == null || !hasSameAddresses(previous, peer)) {
            LOG.info(previous == null ? "Discovered peer {} at {}" : "Updated addresses of peer {} at {}", peer.getPeerId(),
                    peer.getAddresses());
            profileProofs.forgetNotHosted(peer.getPeerId());
            peerAvailable(peer.getPeerId(), null);
        }
    }

    private static boolean hasSameAddresses(PeerInfo a, PeerInfo b) {
        return Set.copyOf(a.getAddresses()).equals(Set.copyOf(b.getAddresses()));
    }

    private void profileImported(ProfileId profile) {
        syncCtrl.profileImported(profile);
    }

    private void foldersChanged() {
        syncCtrl.unitsAdded();
    }

    /**
     * If the other device disappeared abruptly, connections to it can remain open for a long
     * time. They must not be used after it has come back.
     *
     * @param used the connection it has just opened, {@code null} if it was discovered
     */
    private void peerAvailable(PeerId peer, Connection used) {
        if (connections(peer).stream().allMatch(connection -> connection == used))
            exchangeWith(peer);
        else
            AppThreads.start("check-connections", () -> {
                checkConnections(peer);
                exchangeWith(peer);
            });
    }

    private void exchangeWith(PeerId peer) {
        messageDelivery.peerAvailable();
        if (syncCtrl != null) {
            syncCtrl.peerAvailable(peer);
            photos.peerAvailable(peer);
        }
    }

    /**
     * Retrieves the operations and photo files of all known peers, see
     * {@link SyncAppCtrl#syncNow()}. May only be called if {@link #syncCtrl} is available.
     *
     * @return the number of peers
     */
    public int syncNow() {
        photos.syncNow();
        return syncCtrl.syncNow();
    }

    /** Exchanges how current the devices are, see {@link ReceptionService#exchange}. */
    public void exchangeReception(Connection connection) {
        reception.exchange(connection, profileProofs, receptionProtocol);
    }

    /** See {@link ReceptionService#write()}. */
    public void writeReception() {
        reception.write();
    }

    @Override
    public void peerLost(PeerInfo peer) {
        if (peers.remove(peer.getPeerId()) != null)
            LOG.info("Lost peer {}", peer.getPeerId());
    }

    private void connected(Connection connection) {
        boolean outgoing = connection.rawConnection().stream().isInitiator();
        LOG.info(outgoing ? "Connected to peer {} at {}" : "Connected from peer {} at {}", connection.secureSession().getRemoteId(),
                connection.rawConnection().remoteAddress());
        // a connection opened by this device does not make a new peer available
        if (!outgoing)
            peerAvailable(connection.secureSession().getRemoteId(), connection);
    }

    /**
     * The peers which can be contacted: those discovered and those connected to
     * this device.
     */
    public Set<PeerId> peers() {
        var result = new LinkedHashSet<>(peers.keySet());
        connections().forEach(connection -> result.add(connection.secureSession().getRemoteId()));
        result.remove(host.peerId());
        return result;
    }

    /** The open connections. There can be several to the same peer. */
    public List<Connection> connections() {
        return host.network().connections().stream().filter(connection -> !connection.muxerSession().isClosed())
                .toList();
    }

    private List<Connection> connections(PeerId peer) {
        return connections().stream().filter(connection -> connection.secureSession().getRemoteId().equals(peer))
                .toList();
    }

    /**
     * Closes the connections to a peer which does not respond anymore. Blocks for a few seconds
     * if there are such.
     *
     * @return whether there is still an open one
     */
    public boolean checkConnections(PeerId peer) {
        for (Connection connection : connections(peer)) {
            if (connection.muxerSession().isResponsive(RESPONSE_TIMEOUT))
                continue;
            LOG.info("Peer {} does not respond anymore at {}", peer, connection.rawConnection().remoteAddress());
            try {
                await(host.network().disconnect(connection), CONNECT_TIMEOUT_SECONDS);
            } catch (RuntimeException e) {
                // it is not used anymore nevertheless
                LOG.debug("Could not close the connection to peer {}", peer, e);
            }
        }
        return !connections(peer).isEmpty();
    }

    /**
     * Has to be called when connecting to a peer has succeeded after it could not be reached, so
     * its messages and photos do not have to wait longer.
     */
    public void reachableAgain(PeerId peer) {
        messageDelivery.peerAvailable();
        photos.peerAvailable(peer);
    }

    /**
     * Whether data is exchanged with another device at the moment, in any direction.
     */
    public boolean isTransferring() {
        return connections().stream().anyMatch(connection -> connection.muxerSession().hasStreams());
    }

    /**
     * Acknowledges the operations merged now, instead of waiting for further
     * changes. Does nothing if there are none. Blocks until this is done.
     */
    public void maintainLogNow() {
        if (logMaintenance != null)
            logMaintenance.runNow();
    }

    /**
     * Returns an open connection to the peer, connecting to it if necessary. If this fails, and
     * the peer does not answer discovery anymore, it is not known afterwards.
     */
    public Connection connect(PeerId id) {
        PeerInfo info = peers.get(id);
        try {
            return connect(id, info);
        } catch (RuntimeException e) {
            if (info == null)
                throw e;
            verifyDiscovered(id);
            PeerInfo current = peers.get(id);
            if (current == null || hasSameAddresses(info, current))
                throw e;
            return connect(id, current);
        }
    }

    private Connection connect(PeerId id, PeerInfo info) {
        List<Multiaddr> addresses = info == null ? List.of() : info.getAddresses();
        return await(host.network().connect(id, addresses.toArray(new Multiaddr[0])), CONNECT_TIMEOUT_SECONDS);
    }

    /** Afterwards, {@link #peerLost} or {@link #peerFound} has been called if something has changed. */
    private void verifyDiscovered(PeerId id) {
        try {
            await(host.verifyDiscovered(id), VERIFY_TIMEOUT_SECONDS);
        } catch (RuntimeException e) {
            LOG.debug("Could not verify whether peer {} is still in the network", id, e);
        }
    }

    @Override
    public void close() {
        device.profileImported.removeListener(profileImportedListener);
        device.foldersChanged.removeListener(foldersChangedListener);
        messageDelivery.stop();
        if (syncCtrl != null) {
            syncNotification.stop();
            logMaintenance.stop();
            syncCtrl.stop();
            photos.stop();
        }
        try {
            await(host.stop(), STOP_TIMEOUT_SECONDS);
        } catch (RuntimeException e) {
            // continue with closing the device
            LOG.warn("Could not stop the network cleanly", e);
        }
        messageProtocol.close();
        receptionProtocol.close();
        profileProofs.close();
        waitingDevices.close();
        messageDelivery.awaitStopped();
        if (syncCtrl != null) {
            unitChangedProtocol.close();
            syncNotification.awaitStopped();
            logMaintenance.awaitStopped();
            syncCtrl.awaitStopped();
            photos.awaitStopped();
        }
        reception.write();
    }

    private static <T> T await(CompletableFuture<T> future, long timeoutSeconds) {
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause().getMessage(), e.getCause());
        } catch (TimeoutException e) {
            throw new IllegalStateException("Network operation timed out", e);
        }
    }
}
