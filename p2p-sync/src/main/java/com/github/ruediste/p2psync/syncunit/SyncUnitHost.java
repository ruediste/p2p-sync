package com.github.ruediste.p2psync.syncunit;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.storage.DataStorage;

/**
 * What a {@link SyncUnit} needs from the node that hosts it. The units know
 * nothing else about the node: not its users, its peers nor the other units.
 */
public interface SyncUnitHost {
    /** A change of the membership of a unit, recorded by a local operation. */
    enum Membership {
        INVITED, ACCEPTED, REMOVED
    }

    /** The monitor guarding all node state. Operations of a unit hold it. */
    Object lock();

    DataStorage dataStorage();

    UnitRootStore unitRoots();

    NodeId nodeId();

    boolean hostsUser(UserId userId);

    /**
     * The key of a user configured on this node.
     *
     * @throws IllegalArgumentException if the user is not configured here
     */
    PrivKey userKey(UserId userId);

    /** Writes and commits the state of the node. */
    void persistState();

    /** Raises the Lamport clock of the node to at least the given value. */
    void observeClock(long clock);

    /**
     * Called, with the node lock held, after a local operation changed who is
     * invited to or a member of a unit.
     */
    void membershipChanged(SyncUnit unit, Membership change, UserId subject);
}
