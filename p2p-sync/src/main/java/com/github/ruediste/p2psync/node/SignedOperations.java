package com.github.ruediste.p2psync.node;

import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Libp2P.SignatureProto;
import com.github.ruediste.p2psync.proto.Sync.SignedOperationProto;
import com.google.protobuf.ByteString;

/**
 * Signing and verification of {@link SignedOperationProto}s. The signature
 * covers the bytes of the operation timestamp followed by the serialized
 * operation, so an operation cannot be moved to another position in the
 * history without invalidating the signature.
 */
public final class SignedOperations {
    private SignedOperations() {
    }

    private static byte[] signedBytes(TimestampP2P timestamp, ByteString data) {
        return ByteString.copyFrom(timestamp.bytes()).concat(data).toByteArray();
    }

    /** Signs the serialized operation data with the private key of the author. */
    public static SignedOperationProto sign(TimestampP2P timestamp, ByteString data, PrivKey authorKey) {
        return SignedOperationProto.newBuilder()
                .setData(data)
                .setSignature(SignatureProto.newBuilder()
                        .setData(ByteString.copyFrom(authorKey.sign(signedBytes(timestamp, data)))))
                .build();
    }

    /** Whether the operation was signed for the given timestamp by the given key. */
    public static boolean verify(TimestampP2P timestamp, SignedOperationProto operation, PubKey authorKey) {
        return authorKey.verify(signedBytes(timestamp, operation.getData()),
                operation.getSignature().getData().toByteArray());
    }
}
