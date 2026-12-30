package com.github.ruediste.p2psync.sync;

import java.util.Set;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.UserId;

/**
 * A node taking part in a sync unit, as shown to the user.
 *
 * @param name               the name of the node
 * @param users              the users of the node who take part in the unit
 * @param local              whether it is this node
 * @param removing           whether it has been removed, but not all nodes have
 *                           confirmed it yet
 * @param acknowledgedMillis when the node last acknowledged changes of others,
 *                           0 if never
 * @param behind             whether the node has not acknowledged the latest
 *                           changes yet. The space of deleted content cannot be
 *                           reused before.
 */
public record Participant(ParticipantId id, String name, Set<UserId> users, boolean local, boolean removing,
        long acknowledgedMillis,
        boolean behind) {
}
