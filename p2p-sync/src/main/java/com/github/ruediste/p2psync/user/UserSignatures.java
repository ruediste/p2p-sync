package com.github.ruediste.p2psync.user;

import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Common.UserPublicKeyProto;
import com.github.ruediste.p2psync.proto.Libp2P.SignatureProto;
import com.google.protobuf.ByteString;

/**
 * Verification of {@link DomainSignatures} of users on structures carrying the
 * public key of the signer. A {@link UserId} is a hash of the public key, so
 * the verification checks that the key belongs to the expected user, then the
 * signature.
 */
public final class UserSignatures {
    private UserSignatures() {
    }

    /**
     * Verifies a signature.
     *
     * @param domain the domain used for {@link DomainSignatures#sign}
     * @throws IllegalArgumentException if the key does not belong to the expected
     *                                  signer, or the signature is not valid
     */
    public static void verify(SignatureDomain domain, ByteString data, UserPublicKeyProto publicKey,
            SignatureProto signature, UserId expectedSigner) {
        PubKey key = PubKey.from(publicKey.getData().toByteArray());
        if (!UserId.fromPublicKey(key).equals(expectedSigner))
            throw new IllegalArgumentException("The public key does not belong to user " + expectedSigner);
        if (!DomainSignatures.verify(domain, data, signature, key))
            throw new IllegalArgumentException("Invalid signature of user " + expectedSigner);
    }

    /** @throws IllegalArgumentException if the key is malformed */
    public static UserId user(UserPublicKeyProto publicKey) {
        return UserId.fromPublicKey(PubKey.from(publicKey.getData().toByteArray()));
    }

    public static UserPublicKeyProto toProto(PubKey key) {
        return UserPublicKeyProto.newBuilder().setData(ByteString.copyFrom(key.bytes())).build();
    }
}
