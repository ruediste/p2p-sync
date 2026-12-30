package com.github.ruediste.p2psync.sync;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.proto.Unit.AuthorClockProto;
import com.google.protobuf.ByteString;

/**
 * Conversion of {@link OperationBasedSyncUnit#receivedClocks()} from and to
 * protobuf.
 */
final class AuthorClocksHelper {
    private AuthorClocksHelper() {
    }

    static List<AuthorClockProto> toProto(Map<ParticipantId, Long> clocks) {
        return clocks.entrySet().stream().map(entry -> AuthorClockProto.newBuilder()
                .setParticipantId(ByteString.copyFrom(entry.getKey().bytes())).setClock(entry.getValue()).build())
                .toList();
    }

    /** @throws IllegalArgumentException if an participant id is malformed */
    static Map<ParticipantId, Long> fromProto(List<AuthorClockProto> protos) {
        var result = new HashMap<ParticipantId, Long>();
        for (var proto : protos)
            result.put(ParticipantId.fromBytes(proto.getParticipantId().toByteArray()), proto.getClock());
        return result;
    }
}
