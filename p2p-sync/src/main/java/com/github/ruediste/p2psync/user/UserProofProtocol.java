package com.github.ruediste.p2psync.user;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.core.RemotePeer;
import com.github.ruediste.p2psync.libp2p.mux.MuxerSession;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.RequestProtocol;
import com.github.ruediste.p2psync.proto.Sync.UserProofProto;
import com.github.ruediste.p2psync.proto.Sync.UserProofRequestProto;
import com.github.ruediste.p2psync.proto.Sync.UserProofResponseProto;
import com.google.protobuf.ByteString;

/**
 * Determines which users a peer hosts, see {@code doc/core-concepts.md}. The
 * peer proves that it knows the private key of a user. Proofs are bound to the
 * connection, and are remembered for it. They are shared by all other protocols
 * using the connection.
 */
public final class UserProofProtocol extends RequestProtocol<UserProofRequestProto> {
    public static final String PROTOCOL = "/p2p-sync/user-proof/1.0.0";

    static final int MAX_USERS_PER_REQUEST = 100;

    private static final Logger LOG = LoggerFactory.getLogger(UserProofProtocol.class);
    private static final long NOT_HOSTED_TTL_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What is known about the users hosted at the other end of a connection. */
    private static final class HostedUsers {
        final PeerId peer;
        final Set<UserId> proven = new HashSet<>();
        /**
         * Users which were not proven, with the time ({@link System#nanoTime()}) of the
         * challenge.
         */
        final Map<UserId, Long> notHosted = new HashMap<>();

        HostedUsers(PeerId peer) {
            this.peer = peer;
        }
    }

    private final Node node;
    private final NodeId nodeId;
    private final Map<MuxerSession, HostedUsers> hostedUsers = new ConcurrentHashMap<>();

    public UserProofProtocol(Node node) {
        super(PROTOCOL, UserProofRequestProto.parser());
        this.node = node;
        this.nodeId = node.nodeId();
    }

    // ------------------------------------------------------------------
    // Verifier
    // ------------------------------------------------------------------

    /**
     * Determines which of the given users are hosted by the node at the other end
     * of the connection, challenging it to prove the ones not known yet.
     *
     * @return the users proven on this connection
     */
    public Set<UserId> hostedUsers(Connection connection, Collection<UserId> userIds) {
        return hostedUsers(connection.muxerSession(), connection.secureSession().getRemotePeer(), userIds);
    }

    /**
     * Challenges the node which opened a stream to prove that it hosts a user,
     * unless this has been proven on the same connection before. The node is asked
     * again even if it did not host the user a short time ago: it could have been
     * imported since.
     */
    public boolean proveInitiator(P2PStream stream, UserId userId) {
        var peer = stream.getRemotePeer()
                .orElseThrow(() -> new IllegalStateException("The connection is not secured"));
        var session = stream.getSession()
                .orElseThrow(() -> new IllegalStateException("The stream is not multiplexed"));
        HostedUsers hosted = knownUsers(session, peer);
        synchronized (hosted) {
            hosted.notHosted.remove(userId);
        }
        return hostedUsers(session, peer, List.of(userId)).contains(userId);
    }

    private Set<UserId> hostedUsers(MuxerSession session, RemotePeer peer, Collection<UserId> userIds) {
        HostedUsers hosted = knownUsers(session, peer);
        var unknown = new ArrayList<UserId>();
        synchronized (hosted) {
            long now = System.nanoTime();
            hosted.notHosted.values().removeIf(since -> now - since > NOT_HOSTED_TTL_NANOS);
            for (UserId userId : new LinkedHashSet<>(userIds)) {
                if (!hosted.proven.contains(userId) && !hosted.notHosted.containsKey(userId))
                    unknown.add(userId);
            }
        }
        for (int i = 0; i < unknown.size(); i += MAX_USERS_PER_REQUEST) {
            var requested = unknown.subList(i, Math.min(unknown.size(), i + MAX_USERS_PER_REQUEST));
            var proven = requestProofs(session, peer, requested);
            synchronized (hosted) {
                hosted.proven.addAll(proven);
                for (UserId userId : requested) {
                    if (!proven.contains(userId))
                        hosted.notHosted.put(userId, System.nanoTime());
                }
            }
        }
        synchronized (hosted) {
            var result = new HashSet<>(userIds);
            result.retainAll(hosted.proven);
            return result;
        }
    }

    private Set<UserId> requestProofs(MuxerSession session, RemotePeer peer, List<UserId> userIds) {
        byte[] nonce = new byte[UserProofs.NONCE_LENGTH];
        RANDOM.nextBytes(nonce);
        var request = UserProofRequestProto.newBuilder().setNonce(ByteString.copyFrom(nonce));
        userIds.forEach(userId -> request.addUserIds(userId.toProto()));
        var response = exchange(session, request.build(), UserProofResponseProto.parser());

        // Everything but the nonce is taken from our own end of the connection
        var context = new UserProofs.Context(peer.channelBinding(), nodeId,
                NodeId.fromPublicKey(peer.publicKey()), nonce);
        var result = new HashSet<UserId>();
        for (UserProofProto proof : response.getProofsList()) {
            UserId userId;
            try {
                userId = UserProofs.verify(context, proof);
            } catch (IllegalArgumentException e) {
                LOG.warn("Peer {} sent an invalid user proof: {}", peer.id(), e.getMessage());
                continue;
            }
            if (userIds.contains(userId))
                result.add(userId);
        }
        return result;
    }

    /**
     * Whether the user has been proven on this connection. Does not send a request.
     */
    public boolean isProven(Connection connection, UserId userId) {
        HostedUsers hosted = knownUsers(connection);
        synchronized (hosted) {
            return hosted.proven.contains(userId);
        }
    }

    /** Forgets the proof of a user the peer does not host anymore. */
    public void forgetProof(Connection connection, UserId userId) {
        HostedUsers hosted = knownUsers(connection);
        synchronized (hosted) {
            hosted.proven.remove(userId);
        }
    }

    /** Forgets which users the peer does not host, so they are asked for again. */
    public void forgetNotHosted(PeerId peer) {
        for (HostedUsers hosted : hostedUsers.values()) {
            if (hosted.peer.equals(peer)) {
                synchronized (hosted) {
                    hosted.notHosted.clear();
                }
            }
        }
    }

    private HostedUsers knownUsers(Connection connection) {
        return knownUsers(connection.muxerSession(), connection.secureSession().getRemotePeer());
    }

    private HostedUsers knownUsers(MuxerSession session, RemotePeer peer) {
        hostedUsers.keySet().removeIf(MuxerSession::isClosed);
        return hostedUsers.computeIfAbsent(session, key -> new HostedUsers(peer.id()));
    }

    // ------------------------------------------------------------------
    // Prover
    // ------------------------------------------------------------------

    @Override
    protected UserProofResponseProto handle(P2PStream stream, UserProofRequestProto request) {
        RemotePeer verifier = stream.getRemotePeer()
                .orElseThrow(() -> new IllegalStateException("The connection is not secured"));
        if (request.getUserIdsCount() > MAX_USERS_PER_REQUEST)
            throw new IllegalArgumentException("Too many users in the request");
        // Everything but the nonce is taken from our own end of the connection
        var context = new UserProofs.Context(verifier.channelBinding(),
                NodeId.fromPublicKey(verifier.publicKey()), nodeId, request.getNonce().toByteArray());
        var userIds = new LinkedHashSet<UserId>();
        request.getUserIdsList().forEach(userId -> userIds.add(UserId.fromProto(userId)));

        var response = UserProofResponseProto.newBuilder();
        for (var userKey : node.hostedUserKeys(userIds))
            response.addProofs(UserProofs.create(context, userKey));
        return response.build();
    }
}
