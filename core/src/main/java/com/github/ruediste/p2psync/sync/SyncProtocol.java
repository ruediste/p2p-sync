package com.github.ruediste.p2psync.sync;

import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;

/**
 * The protocol retrieving the operations of a sync unit from another device, see
 * {@code doc/core-concepts.md}. The requesting device sends what it has, and the
 * other one responds with everything which is missing.
 */
public final class SyncProtocol extends UnitTransferProtocol<SyncRequestProto, SyncResponseProto> {
    public static final String PROTOCOL = "/p2p-sync/unit-sync/1.0.0";

    public SyncProtocol(SyncResponseService service, ProfileProofProtocol profileProofs) {
        super(PROTOCOL, SyncRequestProto.parser(), SyncResponseProto.parser(), service::respond, profileProofs);
    }
}
