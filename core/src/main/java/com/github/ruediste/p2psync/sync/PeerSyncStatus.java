package com.github.ruediste.p2psync.sync;

import java.util.Map;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;

/**
 * How retrieving the operations of a peer is going.
 *
 * @param participants which participants of the units the peer is, as far as it has told so
 * @param unit         the unit being transferred from it, {@code null} if nothing is
 * @param transfer     what has been received of it, {@code null} if nothing has been yet
 * @param problem      {@code null} if there is none
 */
public record PeerSyncStatus(Map<FullGuid, ParticipantId> participants, FullGuid unit, SyncStatus.Transfer transfer,
        SyncProblem problem) {
}
