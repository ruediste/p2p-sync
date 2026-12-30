package io.github.ruediste.p2psync.platform

import com.github.ruediste.p2psync.libp2p.crypto.CurveProvider
import org.bouncycastle.math.ec.rfc7748.X25519
import org.bouncycastle.math.ec.rfc8032.Ed25519

/**
 * Android 14 does not support Ed25519 at all, and later versions cannot create keys from the raw
 * bytes in the same way as the JDK.
 */
class BouncyCastleCurves : CurveProvider {
    override fun ed25519PublicKey(seed: ByteArray) =
        ByteArray(Ed25519.PUBLIC_KEY_SIZE).also { Ed25519.generatePublicKey(seed, 0, it, 0) }

    override fun ed25519Sign(seed: ByteArray, data: ByteArray) =
        ByteArray(Ed25519.SIGNATURE_SIZE).also { Ed25519.sign(seed, 0, data, 0, data.size, it, 0) }

    override fun ed25519Verify(publicKey: ByteArray, data: ByteArray, signature: ByteArray) =
        publicKey.size == Ed25519.PUBLIC_KEY_SIZE && signature.size == Ed25519.SIGNATURE_SIZE &&
                Ed25519.verify(signature, 0, publicKey, 0, data, 0, data.size)

    override fun x25519PublicKey(privateKey: ByteArray) =
        ByteArray(X25519.POINT_SIZE).also { X25519.generatePublicKey(privateKey, 0, it, 0) }

    override fun x25519(privateKey: ByteArray, remotePublicKey: ByteArray): ByteArray {
        check(privateKey.size == X25519.SCALAR_SIZE && remotePublicKey.size == X25519.POINT_SIZE) { "Invalid X25519 key" }
        val result = ByteArray(X25519.POINT_SIZE)
        check(X25519.calculateAgreement(privateKey, 0, remotePublicKey, 0, result, 0)) { "All-zero X25519 shared secret" }
        return result
    }
}
