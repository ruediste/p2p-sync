package com.github.ruediste.p2psync.reception;

import java.util.List;
import java.util.Set;

import com.github.ruediste.p2psync.device.RequestProtocol;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.proto.Reception.ReceptionExchangeProto;
import com.github.ruediste.p2psync.proto.Reception.ReceptionExchangeResponseProto;
import com.github.ruediste.p2psync.proto.Reception.ReceptionTableProto;

/**
 * The protocol exchanging the {@link ReceptionTables} of a profile, see
 * {@code doc/core-concepts.md}. Both devices have to prove that they host the profile.
 */
public final class ReceptionProtocol extends RequestProtocol<ReceptionExchangeProto> {
    public static final String PROTOCOL = "/p2p-sync/reception/1.0.0";

    private final ReceptionService service;
    private final ProfileProofProtocol profileProofs;

    public ReceptionProtocol(ReceptionService service, ProfileProofProtocol profileProofs) {
        super(PROTOCOL, ReceptionExchangeProto.parser());
        this.service = service;
        this.profileProofs = profileProofs;
    }

    /**
     * Sends the tables of a profile to the device at the other end of the connection, and
     * returns those it has.
     *
     * @throws IllegalStateException if the other device has not proven the profile. Nothing is
     *                               sent in this case
     */
    List<ReceptionTableProto> exchange(Connection connection, ProfileId profile, List<ReceptionTableProto> tables) {
        if (!profileProofs.isProven(connection, profile))
            throw new IllegalStateException("The peer has not proven that it hosts profile " + profile);
        return exchange(connection.muxerSession(), ReceptionExchangeProto.newBuilder().setProfileId(profile.toProto())
                .addAllTables(tables).build(), ReceptionExchangeResponseProto.parser()).getTablesList();
    }

    @Override
    protected ReceptionExchangeResponseProto handle(P2PStream stream, ReceptionExchangeProto request) {
        var profile = ProfileId.fromProto(request.getProfileId());
        if (!service.isAvailable(profile) || profileProofs.proveInitiator(stream, Set.of(profile)).isEmpty())
            throw new IllegalStateException("The peer has not proven that it hosts profile " + profile);
        return ReceptionExchangeResponseProto.newBuilder()
                .addAllTables(service.merge(profile, request.getTablesList())).build();
    }
}
