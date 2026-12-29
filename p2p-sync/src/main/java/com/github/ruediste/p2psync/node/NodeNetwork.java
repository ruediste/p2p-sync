package com.github.ruediste.p2psync.node;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
import com.github.ruediste.p2psync.sync.SyncProtocol;
import com.github.ruediste.p2psync.sync.SyncResponseService;
import com.github.ruediste.p2psync.sync.SyncService;
import com.github.ruediste.p2psync.user.UserProofProtocol;

/**
 * The networking of a running node: the libp2p host, using the node key pair as
 * its identity, the known peers, and the services exchanging data with them.
 * None of the methods may be called while holding the node lock.
 */
public final class NodeNetwork implements AutoCloseable, PeerListener {
    private static final Logger LOG = LoggerFactory.getLogger(NodeNetwork.class);
    private static final long START_TIMEOUT_SECONDS = 30;
    private static final long STOP_TIMEOUT_SECONDS = 10;
    private static final long CONNECT_TIMEOUT_SECONDS = 10;

    public final UserProofProtocol userProofs;
    public final MessageProtocol messageProtocol;
    /** Retrieving operations from other nodes. */
    public final SyncService sync;
    private final Host host;
    private final boolean discoverPeers;
    final MessageDeliveryAppCtrl messageDelivery;
    /** The peers currently known by discovery. */
    private final Map<PeerId, PeerInfo> peers = new ConcurrentHashMap<>();

    NodeNetwork(Node node, PrivKey nodeKey, NetworkConfig config) {
        discoverPeers = config.discoverPeers();
        userProofs = new UserProofProtocol(node);
        messageProtocol = new MessageProtocol(node, node.messageReception, userProofs);
        messageDelivery = new MessageDeliveryAppCtrl(node, node.messages, node.partialMessages,
                new MessageDeliveryService(node, this, node.messageReception, userProofs, messageProtocol));
        var syncProtocol = new SyncProtocol(new SyncResponseService(node), userProofs);
        sync = new SyncService(node, userProofs, syncProtocol);
        var builder = new HostBuilder()
                .privateKey(nodeKey)
                .listenAddress(config.listenAddress())
                .protocolHandler(userProofs)
                .protocolHandler(messageProtocol)
                .protocolHandler(syncProtocol)
                .connectionHandler(this::connected)
                .discoveryListener(this);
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
            LOG.info("Network started: peer {} listening on {}, discovery {}", host.peerId(),
                    host.network().listenAddresses(), discoverPeers ? "enabled" : "disabled");
            messageDelivery.start();
        } catch (RuntimeException e) {
            close();
            throw e;
        }
    }

    /** This node with the addresses it listens on. */
    public PeerInfo self() {
        return new PeerInfo(host.peerId(), host.network().listenAddresses());
    }

    @Override
    public void peerFound(PeerInfo peer) {
        if (peer.getPeerId().equals(host.peerId()))
            return;
        PeerInfo previous = peers.put(peer.getPeerId(), peer);
        // known peers are announced repeatedly
        if (previous == null || !Set.copyOf(previous.getAddresses()).equals(Set.copyOf(peer.getAddresses()))) {
            LOG.info("{} peer {} at {}", previous == null ? "Discovered" : "Updated addresses of", peer.getPeerId(),
                    peer.getAddresses());
            userProofs.forgetNotHosted(peer.getPeerId());
            messageDelivery.peerAvailable();
        }
    }

    @Override
    public void peerLost(PeerInfo peer) {
        if (peers.remove(peer.getPeerId()) != null)
            LOG.info("Lost peer {}", peer.getPeerId());
    }

    private void connected(Connection connection) {
        boolean outgoing = connection.rawConnection().stream().isInitiator();
        LOG.info("Connected {} peer {} at {}", outgoing ? "to" : "from", connection.secureSession().getRemoteId(),
                connection.rawConnection().remoteAddress());
        // a connection opened by this node does not make a new peer available
        if (!outgoing)
            messageDelivery.peerAvailable();
    }

    /** The peers which can be contacted: those discovered and those connected to this node. */
    public Set<PeerId> peers() {
        var result = new LinkedHashSet<>(peers.keySet());
        for (Connection connection : host.network().connections()) {
            if (!connection.muxerSession().isClosed())
                result.add(connection.secureSession().getRemoteId());
        }
        result.remove(host.peerId());
        return result;
    }

    /** Returns an open connection to the peer, connecting to it if necessary. */
    public Connection connect(PeerId id) {
        PeerInfo info = peers.get(id);
        List<Multiaddr> addresses = info == null ? List.of() : info.getAddresses();
        return await(host.network().connect(id, addresses.toArray(new Multiaddr[0])), CONNECT_TIMEOUT_SECONDS);
    }

    @Override
    public void close() {
        messageDelivery.stop();
        try {
            await(host.stop(), STOP_TIMEOUT_SECONDS);
        } catch (RuntimeException e) {
            // continue with closing the node
            LOG.warn("Could not stop the network cleanly", e);
        }
        messageProtocol.close();
        userProofs.close();
        messageDelivery.awaitStopped();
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
