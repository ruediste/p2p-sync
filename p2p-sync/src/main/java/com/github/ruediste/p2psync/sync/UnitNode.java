package com.github.ruediste.p2psync.sync;

import com.github.ruediste.p2psync.identity.AuthorId;

/**
 * A node of a sync unit, as shown to the user.
 *
 * @param local              whether it is this node
 * @param removing           whether it has been removed, but not all nodes have
 *                           confirmed it yet
 * @param acknowledgedMillis when the node last acknowledged changes of others,
 *                           0 if never
 * @param behind             whether the node has not acknowledged the latest
 *                           changes yet. The space of deleted content cannot be
 *                           reused before.
 */
public record UnitNode(AuthorId id, String name, boolean local, boolean removing, long acknowledgedMillis,
                boolean behind) {
}
