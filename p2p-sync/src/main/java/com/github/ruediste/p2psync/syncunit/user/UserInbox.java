package com.github.ruediste.p2psync.syncunit.user;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.libp2p.security.CryptoUtils;
import com.github.ruediste.p2psync.proto.Sync;
import com.github.ruediste.p2psync.storage.BlobTree;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.syncunit.OperationId;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * The direct messages a user received, kept in a {@link BlobTree} so that
 * neither a message nor its attachments are ever held in memory. A message is
 * addressed by the SHA-256 of its ID and stored as the sender's signed
 * operation together with the sender's public key; the parsed message is
 * derived whenever an entry is read.
 * <p>
 * The signature of the operation is verified by whoever adds a message, this
 * class only checks that the operation really is a direct message from the
 * given sender to the owner of the inbox.
 */
public final class UserInbox {

    /** A received direct message and the signed operation that carried it. */
    public record Message(String messageId, OperationId operationId, byte[] operationPayload, byte[] signature,
            PubKey senderPublicKey, Sync.UserMessageProto message) {
    }

    private final UserId owner;
    private final BlobTree blobs;

    public UserInbox(DataStorage dataStorage, UserId owner) {
        this(dataStorage, owner, 0);
    }

    public UserInbox(DataStorage dataStorage, UserId owner, long rootOffset) {
        this.owner = owner;
        blobs = new BlobTree(dataStorage, rootOffset);
    }

    public long rootOffset() {
        return blobs.rootOffset();
    }

    /**
     * Stores the message unless an identical one is already present.
     *
     * @return true if the message was added, false if it was already stored
     * @throws IllegalArgumentException if the operation is not a direct message
     *                                  from the sender to the owner, or a
     *                                  different message with the same ID is stored
     */
    public boolean add(OperationId operationId, byte[] operationPayload, byte[] signature, PubKey senderPublicKey) {
        var message = parse(operationId, operationPayload, signature, senderPublicKey);
        byte[] key = key(message.messageId());
        var stored = blobs.get(key);
        if (stored.isPresent()) {
            var previous = read(stored.get());
            if (!Arrays.equals(previous.operationPayload, operationPayload)
                    || !Arrays.equals(previous.signature, signature))
                throw new IllegalArgumentException("Conflicting direct messages share an ID");
            return false;
        }
        blobs.put(key, toProto(message).toByteArray());
        return true;
    }

    /** The message with the given ID, or null. */
    public Message get(String messageId) {
        return blobs.get(key(messageId)).map(this::read).orElse(null);
    }

    /** All messages in no particular order; each is read when the iteration reaches it. */
    public Iterable<Message> messages() {
        return () -> new Iterator<>() {
            private final Iterator<byte[]> keys = blobs.keys().iterator();

            @Override
            public boolean hasNext() {
                return keys.hasNext();
            }

            @Override
            public Message next() {
                return read(blobs.get(keys.next())
                        .orElseThrow(() -> new IllegalStateException("Inbox entry disappeared during iteration")));
            }
        };
    }

    private Message parse(OperationId operationId, byte[] operationPayload, byte[] signature,
            PubKey senderPublicKey) {
        Sync.UserOperationProto userOperation;
        Sync.UserMessageProto message;
        try {
            userOperation = Sync.UserOperationProto.parseFrom(operationPayload);
            if (userOperation.getKind() != Sync.UserOperationProto.Kind.DIRECT_MESSAGE)
                throw new IllegalArgumentException("Operation is not a direct message");
            message = Sync.UserMessageProto.parseFrom(userOperation.getMessagePayload());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Invalid direct message payload", e);
        }
        var senderId = UserId.fromPublicKey(senderPublicKey);
        if (message.getMessageId().isBlank() || !message.getMessageId().equals(userOperation.getMessageId())
                || !message.getSenderUserId().equals(ByteString.copyFrom(senderId.bytes()))
                || !message.getRecipientUserId().equals(ByteString.copyFrom(owner.bytes())))
            throw new IllegalArgumentException("Direct message identity does not match its signed operation");
        return new Message(message.getMessageId(), operationId, operationPayload.clone(), signature.clone(),
                senderPublicKey, message);
    }

    private Message read(byte[] blob) {
        try {
            var stored = Sync.StoredUserMessageProto.parseFrom(blob);
            var message = parse(
                    new OperationId(stored.getLamportClock(), NodeId.fromBytes(stored.getNodeId().toByteArray())),
                    stored.getOperationPayload().toByteArray(), stored.getSignature().toByteArray(),
                    PubKey.from(stored.getSenderUserPublicKey().toByteArray()));
            if (!stored.getMessageId().toStringUtf8().equals(message.messageId())
                    || !stored.getSenderUserId().equals(message.message().getSenderUserId()))
                throw new IllegalArgumentException("Stored entry does not match its signed operation");
            return message;
        } catch (InvalidProtocolBufferException | IllegalArgumentException e) {
            throw new IllegalStateException("Invalid stored inbox message", e);
        }
    }

    private static Sync.StoredUserMessageProto toProto(Message message) {
        return Sync.StoredUserMessageProto.newBuilder()
                .setMessageId(ByteString.copyFromUtf8(message.messageId()))
                .setSenderUserId(message.message().getSenderUserId())
                .setLamportClock(message.operationId().clock)
                .setNodeId(ByteString.copyFrom(message.operationId().nodeId.bytes()))
                .setOperationPayload(ByteString.copyFrom(message.operationPayload()))
                .setSignature(ByteString.copyFrom(message.signature()))
                .setSenderUserPublicKey(ByteString.copyFrom(message.senderPublicKey().bytes()))
                .build();
    }

    private static byte[] key(String messageId) {
        return CryptoUtils.sha256(messageId.getBytes(StandardCharsets.UTF_8));
    }
}
