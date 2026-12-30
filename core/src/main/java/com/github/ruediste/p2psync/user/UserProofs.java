package com.github.ruediste.p2psync.user;

import java.util.Objects;

import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.DomainSignatures;
import com.github.ruediste.p2psync.identity.SignatureDomain;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.User.UserProofProto;
import com.google.protobuf.ByteString;

/**
 * Creation and verification of the proofs by which a device shows that it hosts a
 * user, see {@code doc/core-concepts.md}. They are exchanged by the
 * {@link UserProofProtocol}.
 */
public final class UserProofs {
    public static final int NONCE_LENGTH = 32;

    private UserProofs() {
    }

    /**
     * What a user proof is bound to, besides the user: the connection, the two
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
        private ByteString signedData(UserId userId) {
            return ByteString.copyFrom(channelBinding)
                    .concat(ByteString.copyFrom(verifier.bytes()))
                    .concat(ByteString.copyFrom(prover.bytes()))
                    .concat(ByteString.copyFrom(nonce))
                    .concat(ByteString.copyFrom(userId.bytes()));
        }
    }

    /** Proves knowledge of the private key of a user. */
    public static UserProofProto create(Context context, PrivKey userKey) {
        return UserProofProto.newBuilder()
                .setUserPublicKey(UserSignatures.toProto(userKey.publicKey()))
                .setSignature(DomainSignatures.sign(SignatureDomain.USER_PROOF,
                        context.signedData(UserId.fromPublicKey(userKey.publicKey())), userKey))
                .build();
    }

    /**
     * Verifies a user proof.
     *
     * @return the user whose private key the prover knows
     * @throws IllegalArgumentException if the proof is not valid in this context
     */
    public static UserId verify(Context context, UserProofProto proof) {
        UserId userId = UserId.fromPublicKey(PubKey.from(proof.getUserPublicKey().getData().toByteArray()));
        UserSignatures.verify(SignatureDomain.USER_PROOF, context.signedData(userId), proof.getUserPublicKey(),
                proof.getSignature(),
                userId);
        return userId;
    }
}
