package com.github.ruediste.p2psync.profile;

import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Common.ProfilePublicKeyProto;
import com.github.ruediste.p2psync.proto.Libp2P.SignatureProto;
import com.google.protobuf.ByteString;

/**
 * Verification of {@link DomainSignatures} of profiles on structures carrying the
 * public key of the signer. A {@link ProfileId} is a hash of the public key, so
 * the verification checks that the key belongs to the expected profile, then the
 * signature.
 */
public final class ProfileSignatures {
    private ProfileSignatures() {
    }

    /**
     * Verifies a signature.
     *
     * @param domain the domain used for {@link DomainSignatures#sign}
     * @throws IllegalArgumentException if the key does not belong to the expected
     *                                  signer, or the signature is not valid
     */
    public static void verify(SignatureDomain domain, ByteString data, ProfilePublicKeyProto publicKey,
            SignatureProto signature, ProfileId expectedSigner) {
        PubKey key = PubKey.from(publicKey.getData().toByteArray());
        if (!ProfileId.fromPublicKey(key).equals(expectedSigner))
            throw new IllegalArgumentException("The public key does not belong to profile " + expectedSigner);
        if (!DomainSignatures.verify(domain, data, signature, key))
            throw new IllegalArgumentException("Invalid signature of profile " + expectedSigner);
    }

    /** @throws IllegalArgumentException if the key is malformed */
    public static ProfileId profile(ProfilePublicKeyProto publicKey) {
        return ProfileId.fromPublicKey(PubKey.from(publicKey.getData().toByteArray()));
    }

    public static ProfilePublicKeyProto toProto(PubKey key) {
        return ProfilePublicKeyProto.newBuilder().setData(ByteString.copyFrom(key.bytes())).build();
    }
}
