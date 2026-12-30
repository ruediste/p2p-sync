package com.github.ruediste.p2psync.sync;

import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.profile.ProfileSignatures;
import com.github.ruediste.p2psync.proto.Unit.SignedOperationProto;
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

    /** Signs a serialized operation with the access key of a profile. */
    public static SignedOperationProto sign(TimestampP2P timestamp, ByteString data, PrivKey accessKey) {
        return SignedOperationProto.newBuilder().setData(data)
                .setSignature(DomainSignatures.sign(SignatureDomain.OPERATION, signedData(timestamp, data), accessKey))
                .setProfilePublicKey(ProfileSignatures.toProto(accessKey.publicKey())).build();
    }

    /** The profile on whose behalf an operation was authored, without verifying it. */
    public static ProfileId profile(SignedOperationProto operation) {
        return ProfileSignatures.profile(operation.getProfilePublicKey());
    }

    /**
     * Whether an operation was signed for the given timestamp by its
     * {@link #profile}.
     */
    public static boolean verify(TimestampP2P timestamp, SignedOperationProto operation) {
        try {
            ProfileSignatures.verify(SignatureDomain.OPERATION, signedData(timestamp, operation.getData()),
                    operation.getProfilePublicKey(), operation.getSignature(), profile(operation));
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
