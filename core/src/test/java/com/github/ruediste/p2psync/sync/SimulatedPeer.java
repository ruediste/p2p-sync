package com.github.ruediste.p2psync.sync;

import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import com.github.ruediste.p2psync.device.MessageFraming;
import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.PeerInfo;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.host.HostBuilder;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.profile.ProfileProofs;
import com.github.ruediste.p2psync.proto.Profile.ProfileProofRequestProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileProofResponseProto;

/**
 * A host which is not a device, but can prove that it hosts a profile. Its behavior
 * is defined by the test.
 */
final class SimulatedPeer {
    private SimulatedPeer() {
    }

    /** Gives access to the streams of a protocol. */
    record RawProtocol(String protocol, Consumer<P2PStream> responder) implements ProtocolBinding<P2PStream, Void> {
        @Override
        public ProtocolDescriptor getProtocolDescriptor() {
            return new ProtocolDescriptor(protocol);
        }

        @Override
        public P2PStream initInitiator(P2PStream stream, String selectedProtocol) {
            return stream;
        }

        @Override
        public Void initResponder(P2PStream stream, String selectedProtocol) {
            responder.accept(stream);
            return null;
        }
    }

    /**
     * Starts a peer. The caller has to stop it.
     *
     * @param accessKey used to prove a profile, {@code null} to return no proofs
     * @param context   modifies what the proofs are bound to
     * @param protocols handle requests of devices
     */
    static Host start(PrivKey accessKey, Function<ProfileProofs.Context, ProfileProofs.Context> context,
            RawProtocol... protocols) throws Exception {
        PrivKey hostKey = PrivKey.generate(KeyType.ED25519);
        var builder = new HostBuilder().privateKey(hostKey).listenAddress("/ip4/127.0.0.1/tcp/0")
                .protocolHandler(new RawProtocol(ProfileProofProtocol.PROTOCOL, stream -> {
                    var request = MessageFraming.read(stream.getIn(), ProfileProofRequestProto.parser());
                    var verifier = stream.getRemotePeer().get();
                    var response = ProfileProofResponseProto.newBuilder();
                    if (accessKey != null)
                        response.addProofs(ProfileProofs.create(context.apply(new ProfileProofs.Context(
                                verifier.channelBinding(), DeviceId.fromPublicKey(verifier.publicKey()),
                                DeviceId.fromPublicKey(hostKey.publicKey()), request.getNonce().toByteArray())),
                                accessKey));
                    MessageFraming.write(stream.getOut(), response.build());
                    stream.close();
                }));
        for (var protocol : protocols)
            builder.protocolHandler(protocol);
        Host host = builder.build();
        host.start().get(10, TimeUnit.SECONDS);
        return host;
    }

    static PeerInfo info(Host host) {
        return new PeerInfo(host.peerId(), host.network().listenAddresses());
    }
}
