package com.github.ruediste.p2psync.sync;

import java.time.Instant;

/**
 * How the synchronization of a user with other nodes is going, to be shown to
 * the user of the application. Not stored: it describes what happened since the
 * network was started.
 *
 * @param nodes         the number of nodes hosting the user which are known at
 *                      the moment
 * @param transfer      the running transfer, {@code null} if there is none
 * @param lastCompleted when all operations of another node have last been
 *                      retrieved, {@code null} if this has not happened yet
 * @param problem       why operations could not be retrieved from a node
 *                      hosting the user, {@code null} if there is no such node.
 *                      If no node hosting the user is known, a problem with any
 *                      other node is reported, as it could be the one hosting
 *                      the user.
 * @param lostSupplier  the node from which a unit is being joined if it cannot
 *                      be used at the moment, {@code null} otherwise. The user
 *                      can wait for it, or switch to another one.
 */
public record SyncStatus(int nodes, Transfer transfer, Instant lastCompleted, String problem,
        LostSupplier lostSupplier) {

    /**
     * @param nodeName       the name of the node
     * @param otherAvailable whether another node hosting the user is known
     */
    public record LostSupplier(String nodeName, boolean otherAvailable) {
    }

    /** What has been received during a transfer. The total amount is not known. */
    public record Transfer(int operations, long bytes) {
    }
}
