package com.github.ruediste.p2psync.sync;

import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Libp2P.SignatureProto;
import com.google.protobuf.ByteString;

/**
 * Signing and verification of operations. The signature covers a domain prefix,
 * the bytes of the operation timestamp and the hash of the serialized operation
 * and its data parts (see {@link PartsHasher}), so an operation cannot be moved
 * to another position in the history without invalidating the signature.
 */
public final class SignedOperations {
    private SignedOperations() {
    }

    /** The signed data without the domain. */
    private static ByteString signedData(TimestampP2P timestamp, byte[] contentHash) {
        return ByteString.copyFrom(timestamp.bytes()).concat(ByteString.copyFrom(contentHash));
    }

    /** Signs the content of an operation with the private key of the author. */
    public static SignatureProto sign(TimestampP2P timestamp, byte[] contentHash, PrivKey authorKey) {
        return DomainSignatures.sign(SignatureDomain.OPERATION, signedData(timestamp, contentHash), authorKey);
    }

    /** Whether the content was signed for the given timestamp by the given key. */
    public static boolean verify(TimestampP2P timestamp, byte[] contentHash, SignatureProto signature,
            PubKey authorKey) {
        return DomainSignatures.verify(SignatureDomain.OPERATION, signedData(timestamp, contentHash), signature,
                authorKey);
    }
}
