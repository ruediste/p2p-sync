package com.github.ruediste.p2psync.message;

import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.message.MessageDeliveryAppCtrl;
import com.github.ruediste.p2psync.message.MessageDeliveryService;
import com.github.ruediste.p2psync.message.MessageProtocol;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.NodeNetwork;
import com.github.ruediste.p2psync.user.UserProofProtocol;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * Delivers pending messages to nodes hosting the recipients, see
 * {@code doc/messages.md}. {@link MessageDeliveryAppCtrl} decides when this
 * happens. None of the methods may be called while holding the node lock.
 */
public final class MessageDeliveryService {
    private static final Logger LOG = LoggerFactory.getLogger(MessageDeliveryService.class);
    static final int PENDING_PAGE_SIZE = 50;
    private static final Duration MIN_RETRY_DELAY = Duration.ofMinutes(1);
    private static final Duration MAX_RETRY_DELAY = Duration.ofHours(1);

    /** Follows a delivery. The methods are called by the delivering thread. */
    interface Progress {
        /** Whether to end the delivery as soon as possible. */
        boolean isStopped();

        void delivered(Message message);

        /** The message could not be handed over to a node hosting the recipient. */
        void failed(Message message, String reason);
    }

    private final Node node;
    private final NodeNetwork network;
    private final MessageReceptionService reception;
    private final UserProofProtocol userProofs;
    private final MessageProtocol protocol;

    public MessageDeliveryService(Node node, NodeNetwork network, MessageReceptionService reception,
            UserProofProtocol userProofs, MessageProtocol protocol) {
        this.node = node;
        this.network = network;
        this.reception = reception;
        this.userProofs = userProofs;
        this.protocol = protocol;
    }

    /** How long to wait after the given number of failed attempts to reach a recipient. */
    static Duration retryDelay(int attempts) {
        // limits the exponent to avoid an overflow
        Duration delay = MIN_RETRY_DELAY.multipliedBy(1L << Math.min(attempts - 1, 10));
        return delay.compareTo(MAX_RETRY_DELAY) < 0 ? delay : MAX_RETRY_DELAY;
    }

    /**
     * The recipients of the pending messages of all users of the node. Only they
     * are kept in memory, the messages are processed one by one. Messages to users
     * of this node are delivered at once instead.
     */
    Set<UserId> pendingRecipients(Progress progress) {
        var result = new HashSet<UserId>();
        forEachPendingMessage(message -> {
            result.add(message.recipient());
            return !progress.isStopped();
        });
        return result;
    }

    /**
     * Delivers the pending messages to the given recipients, using all known peers
     * until everything has been delivered.
     *
     * @return the recipients for which not all messages have been delivered
     */
    Set<UserId> deliver(Collection<UserId> recipients, Progress progress) {
        var remaining = new HashSet<>(recipients);
        Set<PeerId> peers = network.peers();
        LOG.info("Attempting to deliver messages to {} recipient(s), {} peer(s) known", remaining.size(),
                peers.size());
        for (PeerId peer : peers) {
            if (remaining.isEmpty() || progress.isStopped())
                break;
            try {
                remaining.removeAll(deliverTo(peer, remaining, progress));
            } catch (RuntimeException e) {
                if (progress.isStopped())
                    break;
                LOG.info("Delivery using peer {} failed: {}", peer, e.getMessage());
                LOG.debug("Delivery using peer {} failed", peer, e);
            }
        }
        return remaining;
    }

    /**
     * Delivers the messages whose recipient is hosted by the peer.
     *
     * @return the recipients for which all messages have been delivered
     */
    private Set<UserId> deliverTo(PeerId peer, Set<UserId> recipients, Progress progress) {
        Connection connection = network.connect(peer);
        Set<UserId> hosted = userProofs.hostedUsers(connection, recipients);
        LOG.info("Peer {} hosts {} of {} recipient(s)", peer, hosted.size(), recipients.size());
        if (hosted.isEmpty())
            return Set.of();
        var delivered = new HashSet<>(hosted);
        forEachPendingMessage(message -> {
            UserId recipient = message.recipient();
            if (progress.isStopped())
                return false;
            if (hosted.contains(recipient) && !(userProofs.isProven(connection, recipient)
                    && deliver(connection, peer, message, progress)))
                delivered.remove(recipient);
            return true;
        });
        return progress.isStopped() ? Set.of() : delivered;
    }

    /**
     * Returns false if the message was not delivered. This does not affect the other
     * messages.
     *
     * @throws RuntimeException if the connection was closed
     */
    private boolean deliver(Connection connection, PeerId peer, Message message, Progress progress) {
        var id = message.key().messageId();
        MessageProtocol.Outcome outcome;
        try {
            outcome = protocol.deliver(connection, message);
        } catch (NoSuchElementException e) {
            LOG.info("Message {} was deleted before it was delivered", id);
            return true;
        } catch (RuntimeException e) {
            if (progress.isStopped())
                throw e;
            progress.failed(message, "The transfer failed: " + e.getMessage());
            if (connection.muxerSession().isClosed())
                throw e;
            LOG.info("Transfer of message {} to user {} using peer {} failed", id, message.recipient(), peer, e);
            return false;
        }
        if (outcome.receipt() == null) {
            LOG.info("Message {} to user {} not accepted by peer {}: {}", id, message.recipient(), peer,
                    outcome.error());
            progress.failed(message, outcome.error());
            return false;
        }
        LOG.info("Delivered message {} to user {} using peer {}", id, message.recipient(), peer);
        markDelivered(outcome.receipt());
        progress.delivered(message);
        return true;
    }

    /**
     * Processes the messages which have to be delivered to other nodes, of all
     * users. The oldest messages of each user come first. Those to users of this node
     * are delivered at once instead. The node lock is not held while calling the
     * action, so messages can be modified, and might have been deleted already.
     *
     * @param action returns false to stop
     */
    void forEachPendingMessage(Predicate<Message> action) {
        for (UserId user : node.read(() -> node.userSyncUnits().map(unit -> unit.owner).toList())) {
            MessageCursor last = null;
            List<Message> page;
            do {
                MessageCursor after = last;
                page = node.read(() -> {
                    UserSyncUnit unit = node.findUserSyncUnit(user);
                    // the user might have been removed
                    return unit == null ? List.of() : unit.messages.oldestOutbox(after, PENDING_PAGE_SIZE);
                });
                for (Message message : page) {
                    last = MessageCursor.of(message);
                    if (node.read(() -> node.findUserSyncUnit(message.recipient()) == null)) {
                        if (!action.test(message))
                            return;
                        continue;
                    }
                    reception.receiveLocally(message);
                }
            } while (page.size() == PENDING_PAGE_SIZE);
        }
    }

    /** Records the receipt for a message sent by a user of this node. */
    private void markDelivered(MessageReceipt receipt) {
        node.modify(() -> {
            UserSyncUnit unit = node.findUserSyncUnit(receipt.key().sender());
            if (unit != null)
                unit.messages.markDelivered(receipt);
        });
    }
}
