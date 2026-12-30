package com.github.ruediste.p2psync.profile;

import java.util.Objects;

import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Profile.ProfileProofProto;
import com.google.protobuf.ByteString;

/**
 * Creation and verification of the proofs by which a device shows that it hosts a
 * profile, see {@code doc/core-concepts.md}. They are exchanged by the
 * {@link ProfileProofProtocol}.
 */
public final class ProfileProofs {
    public static final int NONCE_LENGTH = 32;

    private ProfileProofs() {
    }

    /**
     * What a profile proof is bound to, besides the profile: the connection, the two
     * devices and the challenge. Each side has to fill in the channel binding
     * and the device ids from its own end of the connection, never from received
     * data: this is what makes a proof worthless on any other connection.
     */
    public record Context(byte[] channelBinding, DeviceId verifier, DeviceId prover, byte[] nonce) {
        public Context {
            Objects.requireNonNull(verifier, "verifier");
            Objects.requireNonNull(prover, "prover");
            if (channelBinding.length != 32)
                throw new IllegalArgumentException("The channel binding must contain 32 bytes");
            if (nonce.length != NONCE_LENGTH)
                throw new IllegalArgumentException("The nonce must contain " + NONCE_LENGTH + " bytes");
        }

        /**
         * The signed data without the domain. All fields have a fixed length, so the
         * encoding is unambiguous.
         */
        private ByteString signedData(ProfileId profileId) {
            return ByteString.copyFrom(channelBinding)
                    .concat(ByteString.copyFrom(verifier.bytes()))
                    .concat(ByteString.copyFrom(prover.bytes()))
                    .concat(ByteString.copyFrom(nonce))
                    .concat(ByteString.copyFrom(profileId.bytes()));
        }
    }

    /** Proves knowledge of the private key of a profile. */
    public static ProfileProofProto create(Context context, PrivKey accessKey) {
        return ProfileProofProto.newBuilder()
                .setProfilePublicKey(ProfileSignatures.toProto(accessKey.publicKey()))
                .setSignature(DomainSignatures.sign(SignatureDomain.PROFILE_PROOF,
                        context.signedData(ProfileId.fromPublicKey(accessKey.publicKey())), accessKey))
                .build();
    }

    /**
     * Verifies a profile proof.
     *
     * @return the profile whose private key the prover knows
     * @throws IllegalArgumentException if the proof is not valid in this context
     */
    public static ProfileId verify(Context context, ProfileProofProto proof) {
        ProfileId profileId = ProfileId.fromPublicKey(PubKey.from(proof.getProfilePublicKey().getData().toByteArray()));
        ProfileSignatures.verify(SignatureDomain.PROFILE_PROOF, context.signedData(profileId),
                proof.getProfilePublicKey(), proof.getSignature(),
                profileId);
        return profileId;
    }
}
