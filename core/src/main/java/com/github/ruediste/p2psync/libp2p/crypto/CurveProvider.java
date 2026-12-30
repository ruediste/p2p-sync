package com.github.ruediste.p2psync.libp2p.crypto;

import java.util.Optional;
import java.util.ServiceLoader;

/**
 * Computes signatures with Ed25519 and key agreements with X25519. By default,
 * the ones of the JDK are used. They are missing or incomplete on Android,
 * which
 * therefore registers an implementation as a service. Keys and signatures have
 * the encoding defined by RFC 8032 and RFC 7748.
 */
public interface CurveProvider {
    /** Empty if those of the JDK are used. */
    Optional<CurveProvider> INSTANCE = ServiceLoader.load(CurveProvider.class).findFirst();

    /** @param seed the private key */
    byte[] ed25519PublicKey(byte[] seed);

    byte[] ed25519Sign(byte[] seed, byte[] data);

    /** Returns false as well if the public key or the signature is malformed. */
    boolean ed25519Verify(byte[] publicKey, byte[] data, byte[] signature);

    byte[] x25519PublicKey(byte[] privateKey);

    /** @throws IllegalStateException if the result only consists of zeros */
    byte[] x25519(byte[] privateKey, byte[] remotePublicKey);
}
