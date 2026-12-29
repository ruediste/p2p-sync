package com.github.ruediste.p2psync.message;

import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.sync.PartsHasher;
import com.github.ruediste.p2psync.user.UserSignatures;
import com.google.protobuf.ByteString;

/**
 * Signing and verification of direct messages, see {@code doc/messages.md} and
 * {@link UserSignatures}. Receipts are signed by {@link MessageReceipt}.
 */
public final class MessageSignatures {
    private MessageSignatures() {
    }

    /**
     * Starts the calculation of the hash which is signed by the sender. The other
     * parts of the message have to be added.
     */
    public static PartsHasher startContentHash(MessageProto object) {
        return new PartsHasher().addPart(object.toBuilder().clearSenderPublicKey().clearSignature().clearReceipt()
                .clearReceivedAtMillis().build().toByteArray());
    }

    /** @param contentHash see {@link #startContentHash(MessageProto)} */
    public static MessageProto sign(MessageProto object, byte[] contentHash, PrivKey senderKey) {
        return object.toBuilder()
                .setSenderPublicKey(UserSignatures.toProto(senderKey.publicKey()))
                .setSignature(
                        DomainSignatures.sign(SignatureDomain.MESSAGE, ByteString.copyFrom(contentHash), senderKey))
                .build();
    }

    /**
     * Verifies that a message was signed by its sender.
     *
     * @param contentHash see {@link #startContentHash(MessageProto)}
     * @throws IllegalArgumentException if the message is malformed, or the
     *                                  signature is not valid
     */
    public static void verify(MessageProto object, byte[] contentHash) {
        UserSignatures.verify(SignatureDomain.MESSAGE, ByteString.copyFrom(contentHash), object.getSenderPublicKey(),
                object.getSignature(), UserId.fromProto(object.getSender()));
    }

    /** Like {@link #verify}, but returns whether the message is valid. */
    static boolean isValid(MessageProto object, byte[] contentHash) {
        try {
            verify(object, contentHash);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
