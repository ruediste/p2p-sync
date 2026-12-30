package com.github.ruediste.p2psync.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Unit.SignedOperationProto;
import com.github.ruediste.p2psync.sync.SignedOperations;
import com.github.ruediste.p2psync.user.UserProofs.Context;
import com.google.protobuf.ByteString;

/** Verifies what the signature of a user proof covers. */
public class UserProofsTest {
    private final PrivKey bobKey = PrivKey.generate(KeyType.ED25519);
    private final UserId bob = UserId.fromPublicKey(bobKey.publicKey());

    private static DeviceId randomDevice() {
        return DeviceId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey());
    }

    /**
     * Creates a user proof and verifies it in its own context, and in contexts
     * where a single field differs. Only the former may succeed: this is what
     * prevents forwarding a challenge or replaying a proof.
     */
    @Test
    void userProofIsBoundToItsContext() {
        byte[] channel = filled(1);
        byte[] nonce = filled(2);
        DeviceId verifier = randomDevice();
        DeviceId prover = randomDevice();
        var proof = UserProofs.create(new Context(channel, verifier, prover, nonce), bobKey);

        assertEquals(bob, UserProofs.verify(new Context(channel, verifier, prover, nonce), proof));
        for (var context : List.of(
                new Context(filled(3), verifier, prover, nonce),
                new Context(channel, randomDevice(), prover, nonce),
                new Context(channel, verifier, randomDevice(), nonce),
                new Context(channel, prover, verifier, nonce),
                new Context(channel, verifier, prover, filled(3))))
            assertThrows(IllegalArgumentException.class, () -> UserProofs.verify(context, proof));

        // the user id is bound by the public key
        var otherKey = UserProofs.create(new Context(channel, verifier, prover, nonce),
                PrivKey.generate(KeyType.ED25519)).getUserPublicKey();
        assertThrows(IllegalArgumentException.class,
                () -> UserProofs.verify(new Context(channel, verifier, prover, nonce),
                        proof.toBuilder().setUserPublicKey(otherKey).build()));
        assertThrows(IllegalArgumentException.class,
                () -> new Context(channel, verifier, prover, new byte[31]));
    }

    /**
     * Reinterprets the bytes signed by a proof as an operation, by splitting them
     * at the length of a timestamp. Verifies that the signature is not accepted for
     * the operation, although the prover signs nonces chosen by others.
     */
    @Test
    void userProofIsNotAValidOperation() {
        byte[] channel = filled(1);
        byte[] nonce = filled(2);
        DeviceId verifier = randomDevice();
        DeviceId prover = randomDevice();
        var proof = UserProofs.create(new Context(channel, verifier, prover, nonce), bobKey);
        ByteString signed = ByteString.copyFromUtf8("p2p-sync:user-proof:v1:")
                .concat(ByteString.copyFrom(channel)).concat(ByteString.copyFrom(verifier.bytes()))
                .concat(ByteString.copyFrom(prover.bytes())).concat(ByteString.copyFrom(nonce))
                .concat(ByteString.copyFrom(bob.bytes()));
        // make sure these are the signed bytes
        assertTrue(bobKey.publicKey().verify(signed.toByteArray(), proof.getSignature().getData().toByteArray()));

        assertFalse(SignedOperations.verify(
                TimestampP2P.fromBytes(signed.substring(0, TimestampP2P.LENGTH).toByteArray()),
                SignedOperationProto.newBuilder().setData(signed.substring(TimestampP2P.LENGTH))
                        .setSignature(proof.getSignature()).setUserPublicKey(proof.getUserPublicKey()).build()));
    }

    private static byte[] filled(int value) {
        byte[] result = new byte[32];
        java.util.Arrays.fill(result, (byte) value);
        return result;
    }
}
