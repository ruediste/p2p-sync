package com.github.ruediste.p2psync.sync;

import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.proto.Join.JoinRequestProto;
import com.github.ruediste.p2psync.proto.Join.JoinResponseProto;

/**
 * The protocol joining a sync unit, see {@code doc/core-concepts.md}. The other
 * device adds the requesting one to the unit, and sends a snapshot.
 */
public final class JoinProtocol extends UnitTransferProtocol<JoinRequestProto, JoinResponseProto> {
    public static final String PROTOCOL = "/p2p-sync/unit-join/1.0.0";

    public JoinProtocol(JoinResponseService service, ProfileProofProtocol profileProofs) {
        super(PROTOCOL, JoinRequestProto.parser(), JoinResponseProto.parser(), service::respond, profileProofs);
    }
}
