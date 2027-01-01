package com.github.ruediste.p2psync.message;

import java.util.Objects;

import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.profile.ProfileSignatures;
import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;
import com.github.ruediste.p2psync.proto.Message.MessageRejectionProto;
import com.github.ruediste.p2psync.proto.Message.SignedMessageRejectionProto;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * The counterpart of a {@link MessageReceipt}: the recipient has blocked the sender, so
 * the message is never going to be delivered. It is final, and therefore signed by the
 * recipient, as for a receipt.
 *
 * @param signed the original with the signature
 */
public record MessageRejection(MessageKey key, ProfileId recipient, SignedMessageRejectionProto signed) {
    public MessageRejection {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(recipient, "recipient");
        Objects.requireNonNull(signed, "signed");
    }

    /** Whether this concerns the given message, and comes from its recipient. */
    public boolean concerns(Message message) {
        return key.equals(message.key()) && recipient.equals(message.recipient());
    }

    /** Rejects a message of a blocked person, signed by the recipient. */
    public static MessageRejection create(MessageKey key, PrivKey recipientKey) {
        ByteString data = MessageRejectionProto.newBuilder()
                .setSender(key.sender().toProto())
                .setMessageId(key.messageId().toProto())
                .setRecipient(ProfileId.fromPublicKey(recipientKey.publicKey()).toProto())
                .setReason(DeliveryRejectionProto.BLOCKED)
                .build().toByteString();
        return parse(SignedMessageRejectionProto.newBuilder()
                .setRejection(data)
                .setRecipientPublicKey(ProfileSignatures.toProto(recipientKey.publicKey()))
                .setSignature(DomainSignatures.sign(SignatureDomain.MESSAGE_REJECTION, data, recipientKey))
                .build());
    }

    /**
     * Verifies that a rejection was signed by the recipient it names.
     *
     * @throws IllegalArgumentException if it is malformed or the signature is not valid
     */
    public static MessageRejection verify(SignedMessageRejectionProto signed) {
        MessageRejection rejection = parse(signed);
        ProfileSignatures.verify(SignatureDomain.MESSAGE_REJECTION, signed.getRejection(),
                signed.getRecipientPublicKey(), signed.getSignature(), rejection.recipient());
        return rejection;
    }

    /** Parses a rejection without verifying the signature. */
    static MessageRejection parse(SignedMessageRejectionProto signed) {
        try {
            var proto = MessageRejectionProto.parseFrom(signed.getRejection());
            if (proto.getReason() != DeliveryRejectionProto.BLOCKED)
                throw new IllegalArgumentException("The reason is not final");
            return new MessageRejection(
                    new MessageKey(ProfileId.fromProto(proto.getSender()), FullGuid.fromProto(proto.getMessageId())),
                    ProfileId.fromProto(proto.getRecipient()), signed);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed message rejection", e);
        }
    }
}
