package com.github.ruediste.p2psync.message;

import java.util.Objects;

import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.profile.ProfileSignatures;
import com.github.ruediste.p2psync.proto.Message.MessageReceiptProto;
import com.github.ruediste.p2psync.proto.Message.SignedMessageReceiptProto;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * A parsed message receipt.
 *
 * @param signed the original receipt with the signature of the recipient. It is
 *               passed on and stored as proof of the delivery, as it cannot be
 *               recreated from the other fields.
 */
public record MessageReceipt(MessageKey key, ProfileId recipient, long receivedAtMillis,
        SignedMessageReceiptProto signed) {
    public MessageReceipt {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(recipient, "recipient");
        Objects.requireNonNull(signed, "signed");
    }

    /** Whether this is the receipt for the given message by its recipient. */
    public boolean confirms(Message message) {
        return key.equals(message.key()) && recipient.equals(message.recipient());
    }

    /** Creates the receipt for a message, signed by the recipient. */
    public static MessageReceipt create(MessageKey key, long receivedAtMillis, PrivKey recipientKey) {
        ByteString data = MessageReceiptProto.newBuilder()
                .setSender(key.sender().toProto())
                .setMessageId(key.messageId().toProto())
                .setRecipient(ProfileId.fromPublicKey(recipientKey.publicKey()).toProto())
                .setReceivedAtMillis(receivedAtMillis)
                .build().toByteString();
        return parse(SignedMessageReceiptProto.newBuilder()
                .setReceipt(data)
                .setRecipientPublicKey(ProfileSignatures.toProto(recipientKey.publicKey()))
                .setSignature(DomainSignatures.sign(SignatureDomain.MESSAGE_RECEIPT, data, recipientKey))
                .build());
    }

    /**
     * Verifies that a receipt was signed by the recipient it names.
     *
     * @throws IllegalArgumentException if the receipt is malformed or the
     *                                  signature is not valid
     */
    public static MessageReceipt verify(SignedMessageReceiptProto signed) {
        MessageReceipt receipt = parse(signed);
        ProfileSignatures.verify(SignatureDomain.MESSAGE_RECEIPT, signed.getReceipt(), signed.getRecipientPublicKey(),
                signed.getSignature(), receipt.recipient());
        return receipt;
    }

    /** Parses a receipt without verifying the signature. */
    static MessageReceipt parse(SignedMessageReceiptProto signed) {
        try {
            var proto = MessageReceiptProto.parseFrom(signed.getReceipt());
            return new MessageReceipt(
                    new MessageKey(ProfileId.fromProto(proto.getSender()), FullGuid.fromProto(proto.getMessageId())),
                    ProfileId.fromProto(proto.getRecipient()), proto.getReceivedAtMillis(), signed);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed message receipt", e);
        }
    }
}
