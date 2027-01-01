package com.github.ruediste.p2psync.message;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.contact.BlockedStore.Blocked;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.ReceiveResult.FinallyRejected;
import com.github.ruediste.p2psync.message.ReceiveResult.Received;
import com.github.ruediste.p2psync.message.ReceiveResult.Rejected;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;
import com.github.ruediste.p2psync.proto.Message.DeliveryResponseProto;
import com.github.ruediste.p2psync.proto.Message.MessageChunkProto;
import com.github.ruediste.p2psync.proto.Message.MessageOfferProto;
import com.github.ruediste.p2psync.proto.Message.MessagePositionProto;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.sync.DataPartsVerifier;
import com.github.ruediste.p2psync.util.Event;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * Receives messages for the profiles of this device, see {@code doc/messages.md}:
 * collects the data in partial messages, verifies the signature, and moves the
 * messages to the inbox. None of the methods may be called while holding the
 * device lock.
 *
 * <p>
 * Used by:
 * <ul>
 * <li>{@link MessageProtocol}, when another device delivers a message. The
 * protocol is not known here, it passes callbacks to exchange data with the
 * other device.</li>
 * <li>{@link MessageService}, after sending a draft, and
 * {@link MessageDeliveryService}, for messages which are still pending: both
 * hand over the messages to profiles of this device.</li>
 * </ul>
 * Uses:
 * <ul>
 * <li>{@link PartialMessageService} to discard the data after a failure</li>
 * <li>{@link MessageStore} of the recipient to store the partial message and to
 * add the message to the inbox, and that of a sender on this device to read the
 * message and mark it as delivered</li>
 * <li>{@link MessageSignatures} and {@link DataPartsVerifier} to verify
 * messages
 * of other devices</li>
 * <li>{@link Device} for the device lock and to find the profiles</li>
 * </ul>
 */
public final class MessageReceptionService {
    private static final Logger LOG = LoggerFactory.getLogger(MessageReceptionService.class);
    /**
     * How often the sender is told that the data received before is still being
     * read.
     */
    private static final long PREPARING_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** Identifies a message being received. */
    private record Reception(ProfileId recipient, MessageKey key) {
    }

    private final Device device;
    private final PartialMessageService partialMessages;
    /** See {@link MessageService#messageRejected}. */
    final Event<Message> messageRejected = new Event<>();

    public MessageReceptionService(Device device, PartialMessageService partialMessages) {
        this.device = device;
        this.partialMessages = partialMessages;
    }

    // ------------------------------------------------------------------
    // From the same device
    // ------------------------------------------------------------------

    /**
     * Receives a pending message sent by another profile of this device, and records the
     * outcome for the sender. Does nothing if the recipient is not a profile of this device. The
     * content is shared between the two profiles, not copied. If the reception fails,
     * the message remains pending and is tried again by
     * {@link MessageDeliveryService}.
     */
    void receiveLocally(Message message) {
        MessageKey key = message.key();
        ProfileId recipient = message.recipient();
        if (message.toOneself())
            return;
        MessageReceptions receptions = device.read(() -> {
            ProfileSyncUnit unit = device.findWritableProfileSyncUnit(recipient);
            return unit == null ? null : unit.messages.partialMessages.receptions;
        });
        if (receptions == null || !receptions.start(key))
            return;
        try {
            ReceiveResult known = read(recipient, store -> store.knownResult(key));
            if (known != null) {
                recordResult(message, known);
                return;
            }
            MessageProto object = modify(recipient, store -> {
                // the message or the sender might have been removed
                ProfileSyncUnit sender = device.findWritableProfileSyncUnit(key.sender());
                return sender != null && sender.messages.copyFromOutbox(key, store.partialMessages)
                        ? store.partialMessages.object(key)
                        : null;
            });
            if (object == null)
                return;
            ByteString operation = MessageStore.receiveOperation(object, System.currentTimeMillis());
            boolean[] informed = { false };
            ReceiveResult result = device.modify(() -> {
                ReceiveResult received = device.profileSyncUnit(recipient).messages.receive(key, operation);
                informed[0] = recordLocked(key.sender(), received);
                return received;
            });
            if (informed[0])
                messageRejected.trigger(message);
            if (result instanceof Rejected rejected) {
                partialMessages.discard(recipient, key);
                LOG.warn("Message {} was rejected by profile {} of this device: {}", key.messageId(), recipient,
                        rejected.reason());
            }
        } catch (RuntimeException e) {
            partialMessages.discard(recipient, key, e);
            LOG.warn("Delivery of message {} to profile {} of this device failed", key.messageId(), recipient, e);
        } finally {
            receptions.end(key);
        }
    }

    /**
     * Records the answer of the recipient for a message sent by a profile of this device.
     * Does nothing if the message may be sent again.
     */
    void recordResult(Message message, ReceiveResult result) {
        if (device.modify(() -> recordLocked(message.sender(), result)))
            messageRejected.trigger(message);
    }

    /**
     * The caller holds the device lock.
     *
     * @return whether the sender learned that the message has been rejected
     */
    private boolean recordLocked(ProfileId senderId, ReceiveResult result) {
        // the sender might have been removed in the meantime
        ProfileSyncUnit sender = device.findWritableProfileSyncUnit(senderId);
        if (sender == null)
            return false;
        if (result instanceof Received received)
            sender.messages.markDelivered(received.receipt());
        return result instanceof FinallyRejected rejected && sender.messages.markRejected(rejected.rejection());
    }

    // ------------------------------------------------------------------
    // From another device
    // ------------------------------------------------------------------

    /**
     * Receives a message from another device. The receipt is only sent after the
     * message has been saved.
     *
     * @param chunks    waits for the next chunk sent by the other device. If it
     *                  throws an exception, the data received so far is kept.
     * @param responses sends a response to the other device
     */
    void receive(MessageOfferProto offer, Supplier<MessageChunkProto> chunks,
            Consumer<DeliveryResponseProto> responses) {
        var response = DeliveryResponseProto.newBuilder();
        var result = receiveMessage(offer, chunks, responses);
        if (result instanceof Received received)
            response.setReceipt(received.receipt().signed());
        else if (result instanceof Rejected rejected)
            response.setRejected(rejected.reason());
        else if (result instanceof FinallyRejected rejected)
            response.setFinallyRejected(rejected.rejection().signed());
        else
            throw new IllegalStateException("Unknown result");
        responses.accept(response.build());
    }

    private ReceiveResult receiveMessage(MessageOfferProto offer, Supplier<MessageChunkProto> chunks,
            Consumer<DeliveryResponseProto> responses) {
        Reception reception = parse(offer);
        if (reception == null || reception.recipient.equals(reception.key.sender()))
            return new Rejected(DeliveryRejectionProto.INVALID);
        ProfileId recipient = reception.recipient;
        MessageKey key = reception.key;
        if (device.hostedAccessKeys(List.of(recipient)).isEmpty())
            return new Rejected(DeliveryRejectionProto.NOT_HOSTED);
        MessageReceptions receptions = device.read(() -> {
            ProfileSyncUnit unit = device.findWritableProfileSyncUnit(recipient);
            return unit == null ? null : unit.messages.partialMessages.receptions;
        });
        if (receptions == null)
            return new Rejected(DeliveryRejectionProto.UNIT_UNAVAILABLE);
        if (!receptions.start(key))
            return new Rejected(DeliveryRejectionProto.BUSY);
        try {
            ReceiveResult known = read(recipient, store -> store.knownResult(key));
            if (known != null)
                return known;
            DeliveryRejectionProto rejection = new PartReceiver(reception).receive(chunks, responses);
            if (rejection == DeliveryRejectionProto.BLOCKED)
                return device.modify(() -> device.profileSyncUnit(recipient).messages.discard(key,
                        System.currentTimeMillis(), true));
            ReceiveResult result = rejection == null ? complete(reception) : new Rejected(rejection);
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
            return new Reception(ProfileId.fromProto(offer.getRecipient()),
                    new MessageKey(ProfileId.fromProto(offer.getSender()), FullGuid.fromProto(offer.getMessageId())));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Appends the received chunks to the partial message. The methods return the
     * reason if the message is rejected, {@code null} otherwise.
     */
    private final class PartReceiver {
        private final ProfileId recipient;
        private final MessageKey key;
        /** {@code null} until the message object has been received. */
        private Message message;
        private DataPartsVerifier verifier;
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
            if (part > 0) {
                if (!readObject())
                    return DeliveryRejectionProto.INVALID;
                if (isInformedSender())
                    return DeliveryRejectionProto.BLOCKED;
                if (!resume(responses))
                    return DeliveryRejectionProto.INVALID;
            }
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
            byte[] data = chunk.getData().toByteArray();
            if (part > 0) {
                try {
                    verifier.add(part, data);
                } catch (IllegalArgumentException e) {
                    return DeliveryRejectionProto.INVALID;
                }
                if (chunk.getLastOfPart() && !verifier.isPartComplete())
                    return DeliveryRejectionProto.INVALID;
            } else if (offset + buffer.size() + data.length > Message.MAX_OBJECT_BYTES)
                return DeliveryRejectionProto.TOO_LARGE;

            buffer.writeBytes(data);
            if (chunk.getLastOfPart() || buffer.size() >= PartialMessageService.CHUNK_SIZE)
                flush(chunk.getLastOfPart());
            if (part == 0 || message != null)
                return null;
            if (!readObject())
                return DeliveryRejectionProto.INVALID;
            return isInformedSender() ? DeliveryRejectionProto.BLOCKED : null;
        }

        /**
         * Whether the sender is blocked and should know, so the content is not needed. The
         * signature has to be verified before, as others must not learn about the blocking.
         * If the sender should not know, the message is received like any other, and discarded
         * at the end.
         */
        private boolean isInformedSender() {
            return device.read(() -> {
                Blocked blocked = device.profileSyncUnit(recipient).blocked.get(key.sender());
                return blocked != null && blocked.informSender();
            });
        }

        private void flush(boolean endOfPart) {
            if (buffer.size() == 0 && !endOfPart)
                return;
            byte[] data = buffer.toByteArray();
            long expectedLength = part > 0 ? message.dataParts().get(part - 1).length() : 0;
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
         * Returns false if the message object is malformed, does not match the offer or
         * is not signed by the sender.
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
            if (message == null)
                return false;
            try {
                MessageSignatures.verify(object);
            } catch (IllegalArgumentException e) {
                return false;
            }
            verifier = new DataPartsVerifier(message.dataParts());
            return true;
        }

        /**
         * Reads the data of the current part back, to continue the calculation of its
         * hash. Returns false if it is not valid.
         */
        private boolean resume(Consumer<DeliveryResponseProto> responses) {
            long[] lastResponse = { System.nanoTime() };
            try {
                verifier.resume(part, offset, (position, length) -> {
                    if (System.nanoTime() - lastResponse[0] > PREPARING_INTERVAL_NANOS) {
                        responses.accept(DeliveryResponseProto.newBuilder().setPreparing(true).build());
                        lastResponse[0] = System.nanoTime();
                    }
                    return read(recipient, store -> store.partialMessages.read(key, part, position, length));
                });
                return true;
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
    }

    /**
     * Moves a partial message, which has been verified, to the inbox, or discards it if the
     * sender is blocked.
     */
    private ReceiveResult complete(Reception reception) {
        MessageKey key = reception.key;
        return device.modify(() -> {
            MessageStore store = device.profileSyncUnit(reception.recipient).messages;
            return store.receive(key,
                    MessageStore.receiveOperation(store.partialMessages.object(key), System.currentTimeMillis()));
        });
    }

    private <T> T read(ProfileId owner, Function<MessageStore, T> reader) {
        return device.read(() -> reader.apply(device.profileSyncUnit(owner).messages));
    }

    private <T> T modify(ProfileId owner, Function<MessageStore, T> modification) {
        return device.modifySilently(() -> modification.apply(device.profileSyncUnit(owner).messages));
    }
}
