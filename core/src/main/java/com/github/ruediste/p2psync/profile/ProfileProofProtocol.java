package com.github.ruediste.p2psync.profile;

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

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.RequestProtocol;
import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.core.RemotePeer;
import com.github.ruediste.p2psync.libp2p.mux.MuxerSession;
import com.github.ruediste.p2psync.proto.Profile.ProfileProofProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileProofRequestProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileProofResponseProto;
import com.github.ruediste.p2psync.util.LoggedError;
import com.google.protobuf.ByteString;

/**
 * Determines which profiles a peer hosts, see {@code doc/core-concepts.md}. The
 * peer proves that it knows the private key of a profile. Proofs are bound to the
 * connection, and are remembered for it. They are shared by all other protocols
 * using the connection.
 */
public final class ProfileProofProtocol extends RequestProtocol<ProfileProofRequestProto> {
    public static final String PROTOCOL = "/p2p-sync/profile-proof/1.0.0";

    static final int MAX_PROFILES_PER_REQUEST = 100;

    private static final Logger LOG = LoggerFactory.getLogger(ProfileProofProtocol.class);
    private static final long NOT_HOSTED_TTL_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What is known about the profiles hosted at the other end of a connection. */
    private static final class HostedProfiles {
        final PeerId peer;
        final Set<ProfileId> proven = new HashSet<>();
        /**
         * Profiles which were not proven, with the time ({@link System#nanoTime()}) of the
         * challenge.
         */
        final Map<ProfileId, Long> notHosted = new HashMap<>();

        HostedProfiles(PeerId peer) {
            this.peer = peer;
        }
    }

    private final Device device;
    private final DeviceId deviceId;
    private final Map<MuxerSession, HostedProfiles> hostedProfiles = new ConcurrentHashMap<>();

    public ProfileProofProtocol(Device device) {
        super(PROTOCOL, ProfileProofRequestProto.parser());
        this.device = device;
        this.deviceId = device.deviceId();
    }

    // ------------------------------------------------------------------
    // Verifier
    // ------------------------------------------------------------------

    /**
     * Determines which of the given profiles are hosted by the device at the other end
     * of the connection, challenging it to prove the ones not known yet.
     *
     * @return the profiles proven on this connection
     */
    public Set<ProfileId> hostedProfiles(Connection connection, Collection<ProfileId> profileIds) {
        return hostedProfiles(connection.muxerSession(), connection.secureSession().getRemotePeer(), profileIds);
    }

    /**
     * Challenges the device which opened a stream to prove which of the profiles it
     * hosts. If some have been proven on the same connection before, only returns
     * those. The device is asked again even if it did not host a profile a short time
     * ago: it could have been imported since.
     */
    public Set<ProfileId> proveInitiator(P2PStream stream, Collection<ProfileId> profileIds) {
        var peer = stream.getRemotePeer()
                .orElseThrow(() -> new IllegalStateException("The connection is not secured"));
        var session = stream.getSession()
                .orElseThrow(() -> new IllegalStateException("The stream is not multiplexed"));
        HostedProfiles hosted = knownProfiles(session, peer);
        synchronized (hosted) {
            var proven = new HashSet<>(profileIds);
            proven.retainAll(hosted.proven);
            if (!proven.isEmpty())
                return proven;
            hosted.notHosted.keySet().removeAll(profileIds);
        }
        return hostedProfiles(session, peer, profileIds);
    }

    private Set<ProfileId> hostedProfiles(MuxerSession session, RemotePeer peer, Collection<ProfileId> profileIds) {
        HostedProfiles hosted = knownProfiles(session, peer);
        var unknown = new ArrayList<ProfileId>();
        synchronized (hosted) {
            long now = System.nanoTime();
            hosted.notHosted.values().removeIf(since -> now - since > NOT_HOSTED_TTL_NANOS);
            for (ProfileId profileId : new LinkedHashSet<>(profileIds)) {
                if (!hosted.proven.contains(profileId) && !hosted.notHosted.containsKey(profileId))
                    unknown.add(profileId);
            }
        }
        for (int i = 0; i < unknown.size(); i += MAX_PROFILES_PER_REQUEST) {
            var requested = unknown.subList(i, Math.min(unknown.size(), i + MAX_PROFILES_PER_REQUEST));
            var proven = requestProofs(session, peer, requested);
            synchronized (hosted) {
                hosted.proven.addAll(proven);
                for (ProfileId profileId : requested) {
                    if (!proven.contains(profileId))
                        hosted.notHosted.put(profileId, System.nanoTime());
                }
            }
            forgetNotHosted(peer.id(), proven);
        }
        synchronized (hosted) {
            var result = new HashSet<>(profileIds);
            result.retainAll(hosted.proven);
            return result;
        }
    }

    private Set<ProfileId> requestProofs(MuxerSession session, RemotePeer peer, List<ProfileId> profileIds) {
        byte[] nonce = new byte[ProfileProofs.NONCE_LENGTH];
        RANDOM.nextBytes(nonce);
        var request = ProfileProofRequestProto.newBuilder().setNonce(ByteString.copyFrom(nonce));
        profileIds.forEach(profileId -> request.addProfileIds(profileId.toProto()));
        var response = exchange(session, request.build(), ProfileProofResponseProto.parser());

        // Everything but the nonce is taken from our own end of the connection
        var context = new ProfileProofs.Context(peer.channelBinding(), deviceId,
                DeviceId.fromPublicKey(peer.publicKey()), nonce);
        var result = new HashSet<ProfileId>();
        for (ProfileProofProto proof : response.getProofsList()) {
            ProfileId profileId;
            try {
                profileId = ProfileProofs.verify(context, proof);
            } catch (IllegalArgumentException e) {
                LOG.warn("Peer {} sent an invalid profile proof: {}", peer.id(), new LoggedError(e));
                continue;
            }
            if (profileIds.contains(profileId))
                result.add(profileId);
        }
        return result;
    }

    /**
     * Whether the profile has been proven on this connection. Does not send a request.
     */
    public boolean isProven(Connection connection, ProfileId profileId) {
        HostedProfiles hosted = knownProfiles(connection);
        synchronized (hosted) {
            return hosted.proven.contains(profileId);
        }
    }

    /** Whether at least one of the profiles has been proven, see {@link #isProven}. */
    public boolean isAnyProven(Connection connection, Collection<ProfileId> profileIds) {
        return profileIds.stream().anyMatch(profileId -> isProven(connection, profileId));
    }

    /** Forgets the proof of a profile the peer does not host anymore. */
    public void forgetProof(Connection connection, ProfileId profileId) {
        HostedProfiles hosted = knownProfiles(connection);
        synchronized (hosted) {
            hosted.proven.remove(profileId);
        }
    }

    /**
     * There can be several connections to the same peer. If it has imported a profile, the
     * others would not be used for it otherwise.
     */
    private void forgetNotHosted(PeerId peer, Set<ProfileId> profileIds) {
        for (HostedProfiles hosted : hostedProfiles.values()) {
            if (hosted.peer.equals(peer)) {
                synchronized (hosted) {
                    hosted.notHosted.keySet().removeAll(profileIds);
                }
            }
        }
    }

    /** Forgets which profiles the peer does not host, so they are asked for again. */
    public void forgetNotHosted(PeerId peer) {
        for (HostedProfiles hosted : hostedProfiles.values()) {
            if (hosted.peer.equals(peer)) {
                synchronized (hosted) {
                    hosted.notHosted.clear();
                }
            }
        }
    }

    private HostedProfiles knownProfiles(Connection connection) {
        return knownProfiles(connection.muxerSession(), connection.secureSession().getRemotePeer());
    }

    private HostedProfiles knownProfiles(MuxerSession session, RemotePeer peer) {
        hostedProfiles.keySet().removeIf(MuxerSession::isClosed);
        return hostedProfiles.computeIfAbsent(session, key -> new HostedProfiles(peer.id()));
    }

    // ------------------------------------------------------------------
    // Prover
    // ------------------------------------------------------------------

    @Override
    protected ProfileProofResponseProto handle(P2PStream stream, ProfileProofRequestProto request) {
        RemotePeer verifier = stream.getRemotePeer()
                .orElseThrow(() -> new IllegalStateException("The connection is not secured"));
        if (request.getProfileIdsCount() > MAX_PROFILES_PER_REQUEST)
            throw new IllegalArgumentException("Too many profiles in the request");
        // Everything but the nonce is taken from our own end of the connection
        var context = new ProfileProofs.Context(verifier.channelBinding(),
                DeviceId.fromPublicKey(verifier.publicKey()), deviceId, request.getNonce().toByteArray());
        var profileIds = new LinkedHashSet<ProfileId>();
        request.getProfileIdsList().forEach(profileId -> profileIds.add(ProfileId.fromProto(profileId)));

        var response = ProfileProofResponseProto.newBuilder();
        for (var accessKey : device.hostedAccessKeys(profileIds))
            response.addProofs(ProfileProofs.create(context, accessKey));
        return response.build();
    }
}
