package com.github.ruediste.p2psync.libp2p.security.noise;

import java.nio.ByteBuffer;

import com.github.ruediste.p2psync.libp2p.core.P2POutputStream;

/**
 * Wraps a raw {@link P2POutputStream} so writes transparently encrypt data into
 * one or more length-prefixed Noise transport frames.
 *
 * <p>
 * Frame format (per the libp2p noise spec wire format):
 * {@code noise_message_len} (2 bytes, big-endian) followed by the AEAD
 * ciphertext (length-prefix + plaintext + 16-byte tag). A single
 * {@link #write(byte[], int, int)} of more than
 * {@link NoiseXXHandshake#SPLIT_MAX} plaintext bytes is split into multiple
 * frames so each stays within the 65535-byte Noise message limit (this mirrors
 * upstream's {@code SplitEncoder}).
 *
 * <p>
 * This stream is <b>thread-safe</b>: the whole {@code encrypt -> emit frame ->
 * flush} sequence is performed under an exclusive lock. The lock covers wire
 * emission as well as nonce allocation, so the order frames hit the wire always
 * matches the AEAD counter order and concurrently-written frames can never be
 * observed (by the remote decryptor) with their counters out of order.
 *
 * <p>
 * From the muxer's point of view this is just another
 * {@link P2POutputStream}, identical in shape to the raw TCP one
 * (see {@code doc/transport-streams-threading.md}).
 */
public final class NoiseXXFramedOutputStream extends P2POutputStream {

    private final P2POutputStream out;
    private final NoiseXXHandshake.CipherState outbound;

    /**
     * @param outbound the {@link NoiseXXHandshake.CipherState} that encrypts the
     *                 outbound direction's transport frames (the initiator's
     *                 first split key).
     */
    public NoiseXXFramedOutputStream(P2POutputStream out, NoiseXXHandshake.CipherState outbound) {
        this.out = out;
        this.outbound = outbound;
    }

    @Override
    public synchronized void write(byte[] buf, int off, int len) {
        int written = 0;
        while (written < len) {
            int chunk = Math.min(len - written, NoiseXXHandshake.SPLIT_MAX);
            writeFrame(buf, off + written, chunk);
            written += chunk;
        }
    }

    @Override
    public synchronized void write(int b) {
        writeFrame(new byte[] { (byte) b }, 0, 1);
    }

    private void writeFrame(byte[] plaintext, int off, int len) {
        byte[] chunk = new byte[len];
        System.arraycopy(plaintext, off, chunk, 0, len);
        byte[] ciphertext = outbound.encryptWithAd(null, chunk);
        // a single write, as each one can result in a separate TCP packet
        out.write(ByteBuffer.allocate(Short.BYTES + ciphertext.length).putShort((short) ciphertext.length)
                .put(ciphertext).array());
        // each transport frame is an independent unit the remote decrypts as
        // soon as it completes; flush so a buffered peer doesn't stall waiting
        // for the frame that never arrived.
        out.flush();
    }

    @Override
    public void close() {
        out.close();
    }
}