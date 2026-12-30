package com.github.ruediste.p2psync.libp2p.crypto.keys;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.EdECPoint;
import java.security.spec.EdECPublicKeySpec;
import java.security.spec.NamedParameterSpec;
import java.util.Arrays;

import com.github.ruediste.p2psync.libp2p.crypto.CurveProvider;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Libp2P;

/**
 * Ed25519 public key, backed by the JDK's built-in {@code "Ed25519"}
 * {@link java.security.KeyFactory}/{@link Signature} providers (JEP 339,
 * available since JDK 15) — no external crypto library. If there is a
 * {@link CurveProvider}, it is used instead.
 *
 * <p>
 * Ported from {@code io.libp2p.crypto.keys.Ed25519PublicKey} (jvm-libp2p),
 * which wraps BouncyCastle's {@code Ed25519PublicKeyParameters} instead.
 */
public final class Ed25519PublicKey extends PubKey {

    static final String ALGORITHM = "Ed25519";
    static final NamedParameterSpec PARAMS = new NamedParameterSpec(ALGORITHM);

    /** Only used by the {@link CurveProvider}, {@code null} otherwise. */
    private final byte[] raw;
    /** {@code null} if there is a {@link CurveProvider}. */
    private final PublicKey pub;

    private Ed25519PublicKey(byte[] raw, PublicKey pub) {
        super(Libp2P.KeyType.Ed25519);
        this.raw = raw;
        this.pub = pub;
    }

    /**
     * The raw 32-byte Ed25519 public key point, matching {@code Data} in
     * {@code crypto.proto}.
     *
     * <p>
     * The JDK's X.509 ({@code SubjectPublicKeyInfo}) encoding of an Ed25519 public
     * key is a fixed 12-byte DER header followed by the 32 raw key bytes — see RFC
     * 8410 §4 — so the raw point is simply the encoding's last 32 bytes.
     */
    @Override
    public byte[] raw() {
        if (raw != null)
            return raw.clone();
        byte[] encoded = pub.getEncoded();
        return Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
    }

    @Override
    public boolean verify(byte[] data, byte[] signature) {
        if (signature == null || signature.length != 64) {
            // A malformed signature is a failed verification, not an internal
            // error.
            return false;
        }
        if (raw != null)
            return CurveProvider.INSTANCE.orElseThrow().ed25519Verify(raw, data, signature);
        try {
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(pub);
            verifier.update(data);
            return verifier.verify(signature);
        } catch (SignatureException | InvalidKeyException e) {
            // The provider rejects the signature encoding, or the key is not a
            // point on the curve; treat it as an invalid signature so callers
            // can surface InvalidRemotePubKey.
            return false;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 verification failed", e);
        }
    }

    /**
     * Unmarshals a raw 32-byte Ed25519 public key point (as produced by
     * {@link #raw()}) back into an {@link Ed25519PublicKey}.
     *
     * <p>
     * Per RFC 8032 §5.1.2, the 32-byte encoding is the little-endian {@code y}
     * coordinate with the sign of {@code x} folded into the most-significant bit of
     * the last byte; this is exactly what {@link EdECPoint} represents, so decoding
     * is a direct (standard JCA API) translation, no hand-rolled curve arithmetic
     * needed.
     */
    public static Ed25519PublicKey unmarshal(byte[] raw) {
        if (raw.length != 32) {
            throw new IllegalArgumentException("Invalid Ed25519 public key length: " + raw.length);
        }
        if (CurveProvider.INSTANCE.isPresent())
            return new Ed25519PublicKey(raw.clone(), null);
        byte[] littleEndianY = raw.clone();
        boolean xOdd = (littleEndianY[31] & 0x80) != 0;
        littleEndianY[31] &= 0x7f;
        byte[] bigEndianY = new byte[32];
        for (int i = 0; i < 32; i++) {
            bigEndianY[i] = littleEndianY[31 - i];
        }
        EdECPoint point = new EdECPoint(xOdd, new BigInteger(1, bigEndianY));
        try {
            KeyFactory keyFactory = KeyFactory.getInstance(ALGORITHM);
            PublicKey pub = keyFactory.generatePublic(new EdECPublicKeySpec(PARAMS, point));
            return new Ed25519PublicKey(null, pub);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid Ed25519 public key", e);
        }
    }

    static Ed25519PublicKey fromJdkKey(PublicKey pub) {
        return new Ed25519PublicKey(null, pub);
    }
}
