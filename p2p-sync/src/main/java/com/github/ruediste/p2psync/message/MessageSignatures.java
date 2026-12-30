package com.github.ruediste.p2psync.message;

import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.user.UserSignatures;
import com.google.protobuf.ByteString;

/**
 * Signing and verification of direct messages, see {@code doc/messages.md} and
 * {@link UserSignatures}. Receipts are signed by {@link MessageReceipt}.
 */
public final class MessageSignatures {
    private MessageSignatures() {
    }

    /** The hash of the object, which contains those of the text and the files. */
    private static ByteString signedData(MessageProto object) {
        return DataPart.sha256(object.toBuilder().clearSenderPublicKey().clearSignature().clearReceipt()
                .clearReceivedAtMillis().build().toByteArray());
    }

    public static MessageProto sign(MessageProto object, PrivKey senderKey) {
        return object.toBuilder()
                .setSenderPublicKey(UserSignatures.toProto(senderKey.publicKey()))
                .setSignature(DomainSignatures.sign(SignatureDomain.MESSAGE, signedData(object), senderKey))
                .build();
    }

    /**
     * Verifies that a message was signed by its sender. The text and the files have
     * to be compared with {@link Message#dataParts()} in addition.
     *
     * @throws IllegalArgumentException if the message is malformed, or the
     *                                  signature is not valid
     */
    public static void verify(MessageProto object) {
        UserSignatures.verify(SignatureDomain.MESSAGE, signedData(object), object.getSenderPublicKey(),
                object.getSignature(), UserId.fromProto(object.getSender()));
    }
}
