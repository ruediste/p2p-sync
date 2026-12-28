package com.github.ruediste.p2psync.identity;

import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Libp2P.SignatureProto;
import com.google.protobuf.ByteString;

/**
 * Signatures covering the prefix of a {@link SignatureDomain} followed by the
 * data. The domain identifies the kind of structure which is signed, so no
 * signature can be used in place of one of another kind.
 */
public final class DomainSignatures {
    private DomainSignatures() {
    }

    public static SignatureProto sign(SignatureDomain domain, ByteString data, PrivKey key) {
        return SignatureProto.newBuilder()
                .setData(ByteString.copyFrom(key.sign(domain.prefix().concat(data).toByteArray())))
                .build();
    }

    /** Whether the data was signed for the given domain by the given key. */
    public static boolean verify(SignatureDomain domain, ByteString data, SignatureProto signature, PubKey key) {
        return key.verify(domain.prefix().concat(data).toByteArray(), signature.getData().toByteArray());
    }
}
