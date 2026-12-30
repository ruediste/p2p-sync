package com.github.ruediste.p2psync.sync;

import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Unit.SignedOperationProto;
import com.github.ruediste.p2psync.user.UserSignatures;
import com.google.protobuf.ByteString;

/**
 * Signing and verification of operations. The signature covers a domain prefix,
 * the bytes of the operation timestamp and the hash of the serialized
 * operation,
 * so an operation cannot be moved to another position in the history without
 * invalidating the signature. The operation contains the hashes of its data
 * parts, see {@link DataPart}.
 */
public final class SignedOperations {
    private SignedOperations() {
    }

    /** The signed data without the domain. */
    private static ByteString signedData(TimestampP2P timestamp, ByteString data) {
        return ByteString.copyFrom(timestamp.bytes()).concat(DataPart.sha256(data.toByteArray()));
    }

    /** Signs a serialized operation with the private key of a user. */
    public static SignedOperationProto sign(TimestampP2P timestamp, ByteString data, PrivKey userKey) {
        return SignedOperationProto.newBuilder().setData(data)
                .setSignature(DomainSignatures.sign(SignatureDomain.OPERATION, signedData(timestamp, data), userKey))
                .setUserPublicKey(UserSignatures.toProto(userKey.publicKey())).build();
    }

    /** The user on whose behalf an operation was authored, without verifying it. */
    public static UserId user(SignedOperationProto operation) {
        return UserSignatures.user(operation.getUserPublicKey());
    }

    /**
     * Whether an operation was signed for the given timestamp by its
     * {@link #user}.
     */
    public static boolean verify(TimestampP2P timestamp, SignedOperationProto operation) {
        try {
            UserSignatures.verify(SignatureDomain.OPERATION, signedData(timestamp, operation.getData()),
                    operation.getUserPublicKey(), operation.getSignature(), user(operation));
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
