package com.github.ruediste.p2psync.message;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.ReceiveResult.Received;
import com.github.ruediste.p2psync.message.ReceiveResult.Rejected;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;
import com.github.ruediste.p2psync.proto.Message.DeliveryResponseProto;
import com.github.ruediste.p2psync.proto.Message.MessageChunkProto;
import com.github.ruediste.p2psync.proto.Message.MessageOfferProto;
import com.github.ruediste.p2psync.proto.Message.MessagePositionProto;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.sync.PartsHasher;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * Receives messages for the users of this node, see {@code doc/messages.md}:
 * collects the data in partial messages, verifies the signature, and moves the
 * messages to the inbox. None of the methods may be called while holding the
 * node lock.
 *
 * <p>
 * Used by:
 * <ul>
 * <li>{@link MessageProtocol}, when another node delivers a message. The
 * protocol is not known here, it passes callbacks to exchange data with the
 * other node.</li>
 * <li>{@link MessageService}, after sending a draft, and
 * {@link MessageDeliveryService}, for messages which are still pending: both
 * hand over the messages to users of this node.</li>
 * </ul>
 * Uses:
 * <ul>
 * <li>{@link PartialMessageService} to hash the data and to discard it after a
 * failure</li>
 * <li>{@link MessageStore} of the recipient to store the partial message and to
 * add the message to the inbox, and that of a sender on this node to read the
 * message and mark it as delivered</li>
 * <li>{@link MessageSignatures} to verify messages of other nodes</li>
 * <li>{@link Node} for the node lock and to find the users</li>
 * </ul>
 */
public final class MessageReceptionService {
    private static final Logger LOG = LoggerFactory.getLogger(MessageReceptionService.class);
    /** How often the sender is told that its message is still being verified. */
    private static final long VERIFYING_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** Identifies a message being received. */
    private record Reception(UserId recipient, MessageKey key) {
    }

    private final Node node;
    private final PartialMessageService partialMessages;

    public MessageReceptionService(Node node, PartialMessageService partialMessages) {
        this.node = node;
        this.partialMessages = partialMessages;
    }

    // ------------------------------------------------------------------
    // From the same node
    // ------------------------------------------------------------------

    /**
     * Receives a pending message sent by another user of this node, and marks it as
     * delivered. Does nothing if the recipient is not a user of this node. The
     * content is shared between the two users, not copied. If the reception fails,
     * the message remains pending and is tried again by
     * {@link MessageDeliveryService}.
     */
    void receiveLocally(Message message) {
        MessageKey key = message.key();
        UserId recipient = message.recipient();
        if (message.toOneself())
            return;
        MessageReceptions receptions = node.read(() -> {
            UserSyncUnit unit = node.findUserSyncUnit(recipient);
            return unit == null ? null : unit.messages.partialMessages.receptions;
        });
        if (receptions == null || !receptions.start(key))
            return;
        try {
            MessageReceipt known = read(recipient, store -> store.receipt(key));
            if (known != null) {
                node.modify(() -> markDelivered(known));
                return;
            }
            MessageProto object = modify(recipient, store -> {
                // the message or the sender might have been removed
                UserSyncUnit sender = node.findUserSyncUnit(key.sender());
                return sender != null && sender.messages.copyFromOutbox(key, store.partialMessages)
                        ? store.partialMessages.object(key)
                        : null;
            });
            if (object == null)
                return;
            ByteString operation = MessageStore.receiveOperation(object, System.currentTimeMillis());
            byte[] operationHash = partialMessages.operationHash(operation, recipient, key, message.lastPart());
            ReceiveResult result = node.modify(() -> {
                ReceiveResult received = node.userSyncUnit(recipient).messages.receive(key, operation,
                        operationHash);
                if (received instanceof Received(MessageReceipt receipt))
                    markDelivered(receipt);
                return received;
            });
            if (result instanceof Rejected(DeliveryRejectionProto reason)) {
                partialMessages.discard(recipient, key);
                LOG.warn("Message {} was rejected by user {} of this node: {}", key.messageId(), recipient, reason);
            }
        } catch (RuntimeException e) {
            partialMessages.discard(recipient, key, e);
            LOG.warn("Delivery of message {} to user {} of this node failed", key.messageId(), recipient, e);
        } finally {
            receptions.end(key);
        }
    }

    /** The caller holds the node lock. */
    private void markDelivered(MessageReceipt receipt) {
        // the sender might have been removed in the meantime
        UserSyncUnit sender = node.findUserSyncUnit(receipt.key().sender());
        if (sender != null)
            sender.messages.markDelivered(receipt);
    }

    // ------------------------------------------------------------------
    // From another node
    // ------------------------------------------------------------------

    /**
     * Receives a message from another node. The receipt is only sent after the
     * message has been saved.
     *
     * @param chunks    waits for the next chunk sent by the other node. If it
     *                  throws an exception, the data received so far is kept.
     * @param responses sends a response to the other node
     */
    void receive(MessageOfferProto offer, Supplier<MessageChunkProto> chunks,
            Consumer<DeliveryResponseProto> responses) {
        var response = DeliveryResponseProto.newBuilder();
        switch (receiveMessage(offer, chunks, responses)) {
            case Received(MessageReceipt receipt) -> response.setReceipt(receipt.signed());
            case Rejected(DeliveryRejectionProto reason) -> response.setRejected(reason);
        }
        responses.accept(response.build());
    }

    private ReceiveResult receiveMessage(MessageOfferProto offer, Supplier<MessageChunkProto> chunks,
            Consumer<DeliveryResponseProto> responses) {
        Reception reception = parse(offer);
        if (reception == null || reception.recipient.equals(reception.key.sender()))
            return new Rejected(DeliveryRejectionProto.INVALID);
        UserId recipient = reception.recipient;
        MessageKey key = reception.key;
        if (node.hostedUserKeys(List.of(recipient)).isEmpty())
            return new Rejected(DeliveryRejectionProto.NOT_HOSTED);
        MessageReceptions receptions = node.read(() -> {
            UserSyncUnit unit = node.findUserSyncUnit(recipient);
            return unit == null ? null : unit.messages.partialMessages.receptions;
        });
        if (receptions == null)
            return new Rejected(DeliveryRejectionProto.UNIT_UNAVAILABLE);
        if (!receptions.start(key))
            return new Rejected(DeliveryRejectionProto.BUSY);
        try {
            MessageReceipt known = read(recipient, store -> store.receipt(key));
            if (known != null)
                return new Received(known);
            DeliveryRejectionProto rejection = new PartReceiver(reception).receive(chunks, responses);
            ReceiveResult result = rejection == null ? complete(reception, responses) : new Rejected(rejection);
            if (result instanceof Rejected)
                // the data is of no use, start from the beginning the next time
                partialMessages.discard(recipient, key);
            return result;
        } finally {
            receptions.end(key);
        }
    }

    /** Returns {@code null} if the offer is malformed. */
    private static Reception parse(MessageOfferProto offer) {
        try {
            return new Reception(UserId.fromProto(offer.getRecipient()),
                    new MessageKey(UserId.fromProto(offer.getSender()), FullGuid.fromProto(offer.getMessageId())));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Appends the received chunks to the partial message. The methods return the
     * reason if the message is rejected, {@code null} otherwise.
     */
    private final class PartReceiver {
        private final UserId recipient;
        private final MessageKey key;
        /** {@code null} until the message object has been received. */
        private Message message;
        /** The position up to which the message has been saved. */
        private int part;
        private long offset;
        /** Received data following that position. */
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        PartReceiver(Reception reception) {
            recipient = reception.recipient;
            key = reception.key;
            var state = read(recipient, store -> store.partialMessages.state(key));
            if (state != null) {
                part = state.getPart();
                offset = state.getOffset();
            }
        }

        DeliveryRejectionProto receive(Supplier<MessageChunkProto> chunks, Consumer<DeliveryResponseProto> responses) {
            if (part > 0 && !readObject())
                return DeliveryRejectionProto.INVALID;
            responses.accept(DeliveryResponseProto.newBuilder()
                    .setPosition(MessagePositionProto.newBuilder().setPart(part).setOffset(offset)).build());
            while (message == null || part <= message.lastPart()) {
                MessageChunkProto chunk;
                try {
                    chunk = chunks.get();
                } catch (RuntimeException e) {
                    try {
                        flush(false);
                    } catch (RuntimeException e2) {
                        e.addSuppressed(e2);
                    }
                    throw e;
                }
                DeliveryRejectionProto rejection = add(chunk);
                if (rejection != null)
                    return rejection;
            }
            return null;
        }

        private DeliveryRejectionProto add(MessageChunkProto chunk) {
            if (chunk.getPart() != part || chunk.getData().isEmpty() && !chunk.getLastOfPart())
                return DeliveryRejectionProto.INVALID;
            long length = offset + buffer.size() + chunk.getData().size();
            FileAttachment file = part <= Message.TEXT_PART ? null
                    : message.files().get(part - Message.TEXT_PART - 1);
            if (part == 0 && length > Message.MAX_OBJECT_BYTES)
                return DeliveryRejectionProto.TOO_LARGE;
            if (file != null && (length > file.size() || chunk.getLastOfPart() && length != file.size()))
                return DeliveryRejectionProto.INVALID;

            buffer.writeBytes(chunk.getData().toByteArray());
            if (chunk.getLastOfPart() || buffer.size() >= PartialMessageService.CHUNK_SIZE)
                flush(chunk.getLastOfPart());
            return part > 0 && message == null && !readObject() ? DeliveryRejectionProto.INVALID : null;
        }

        private void flush(boolean endOfPart) {
            if (buffer.size() == 0 && !endOfPart)
                return;
            byte[] data = buffer.toByteArray();
            long expectedLength = part > Message.TEXT_PART
                    ? message.files().get(part - Message.TEXT_PART - 1).size()
                    : 0;
            int nextPart = endOfPart ? part + 1 : part;
            long nextOffset = endOfPart ? 0 : offset + data.length;
            modify(recipient, store -> {
                store.partialMessages.write(key, part, offset, data, expectedLength);
                store.partialMessages.setState(key, nextPart, nextOffset, System.currentTimeMillis());
                return null;
            });
            part = nextPart;
            offset = nextOffset;
            buffer.reset();
        }

        /**
         * Returns false if the message object is malformed or does not match the offer.
         */
        private boolean readObject() {
            byte[] data = read(recipient, store -> store.partialMessages.read(key, 0, 0, Message.MAX_OBJECT_BYTES));
            MessageProto object;
            try {
                object = MessageProto.parseFrom(data);
            } catch (InvalidProtocolBufferException e) {
                return false;
            }
            message = Message.parse(object)
                    .filter(parsed -> parsed.recipient().equals(recipient) && parsed.key().equals(key)).orElse(null);
            return message != null;
        }
    }

    /** Verifies the signature of a partial message and moves it to the inbox. */
    private ReceiveResult complete(Reception reception, Consumer<DeliveryResponseProto> responses) {
        MessageKey key = reception.key;
        MessageProto object = read(reception.recipient, store -> store.partialMessages.object(key));
        ByteString operation = MessageStore.receiveOperation(object, System.currentTimeMillis());
        var messageHasher = MessageSignatures.startContentHash(object);
        var operationHasher = new PartsHasher().addPart(operation.toByteArray());
        long[] lastResponse = { System.nanoTime() };
        partialMessages.hashParts(reception.recipient, key, Message.fromProto(object, "").lastPart(), () -> {
            if (System.nanoTime() - lastResponse[0] > VERIFYING_INTERVAL_NANOS) {
                responses.accept(DeliveryResponseProto.newBuilder().setVerifying(true).build());
                lastResponse[0] = System.nanoTime();
            }
        }, messageHasher, operationHasher);
        if (!MessageSignatures.isValid(object, messageHasher.finish()))
            return new Rejected(DeliveryRejectionProto.INVALID);
        return node.modify(() -> node.userSyncUnit(reception.recipient).messages.receive(key, operation,
                operationHasher.finish()));
    }

    private <T> T read(UserId owner, Function<MessageStore, T> reader) {
        return node.read(() -> reader.apply(node.userSyncUnit(owner).messages));
    }

    private <T> T modify(UserId owner, Function<MessageStore, T> modification) {
        return node.modifySilently(() -> modification.apply(node.userSyncUnit(owner).messages));
    }
}
