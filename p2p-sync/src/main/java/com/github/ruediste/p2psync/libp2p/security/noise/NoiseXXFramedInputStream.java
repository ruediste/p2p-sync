package com.github.ruediste.p2psync.libp2p.security.noise;

import java.io.EOFException;
import java.io.UncheckedIOException;

import com.github.ruediste.p2psync.libp2p.core.P2PInputStream;
import com.github.ruediste.p2psync.libp2p.security.CantDecryptInboundException;

/**
 * Wraps a raw {@link P2PInputStream} so reads transparently decrypt individual
 * length-prefixed Noise transport frames (from the post-handshake direction).
 *
 * <p>
 * Frame format (per the libp2p noise spec wire format):
 * {@code noise_message_len} (2 bytes, big-endian) followed by the AEAD
 * ciphertext, which decrypts to the plaintext chunk. A single
 * {@link #read(byte[], int, int)} serves at most one frame's worth of plaintext
 * from an internal buffer, pulling the next frame from the wire only when the
 * previous one is exhausted.
 *
 * <p>
 * From the muxer's point of view this is just another
 * {@link P2PInputStream}, identical in shape to the raw TCP one
 * (see {@code doc/transport-streams-threading.md}).
 *
 * <p>
 * This stream is <b>thread-safe</b>: {@link #read(byte[], int, int)} is
 * synchronized, so a frame's wire bytes are fetched and decrypted atomically
 * with respect to the shared {@code inbound} AEAD counter. Without this,
 * concurrent readers could fetch frame N+1's ciphertext and decrypt it before
 * frame N's, desynchronizing the counter from the wire.
 */
public final class NoiseXXFramedInputStream extends P2PInputStream {

    private final P2PInputStream in;
    private final NoiseXXHandshake.CipherState inbound;

    private byte[] plaintext = new byte[0];
    private int plaintextPos = 0;
    private boolean eof = false;

    /**
     * @param inbound the {@link NoiseXXHandshake.CipherState} that decrypts the
     *                inbound direction's transport frames (the responder's
     *                second split key).
     */
    public NoiseXXFramedInputStream(P2PInputStream in, NoiseXXHandshake.CipherState inbound) {
        this.in = in;
        this.inbound = inbound;
    }

    @Override
    public synchronized int read(byte[] buf, int off, int len) {
        if (len == 0) {
            return 0;
        }
        while (plaintextPos >= plaintext.length) {
            if (eof) {
                return -1;
            }
            if (!nextFrame()) {
                eof = true;
                return -1;
            }
        }
        int n = Math.min(len, plaintext.length - plaintextPos);
        System.arraycopy(plaintext, plaintextPos, buf, off, n);
        plaintextPos += n;
        return n;
    }

    /**
     * Fills {@link #plaintext} with the decrypted contents of the next frame.
     *
     * @return {@code false} if the stream ended before a complete frame was
     *         available.
     * @throws CantDecryptInboundException if a frame fails AEAD authentication.
     */
    private boolean nextFrame() {
        int hi = in.read();
        if (hi < 0) {
            return false;
        }
        int lo = in.read();
        if (lo < 0) {
            throw new UncheckedIOException(new EOFException("Truncated Noise frame length header"));
        }
        int length = (hi << 8) | lo;
        if (length < NoiseXXHandshake.TAG_LENGTH) {
            // A frame shorter than the AEAD tag cannot be authentic and would
            // fail inside the cipher with a less precise error.
            throw new IllegalStateException("Noise transport frame too short: " + length);
        }
        byte[] ciphertext = new byte[length];
        in.readFully(ciphertext);
        plaintext = inbound.decryptWithAd(null, ciphertext);
        plaintextPos = 0;
        return true;
    }

    @Override
    public void close() {
        in.close();
    }
}