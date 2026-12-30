package com.github.ruediste.p2psync.device;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;

import com.github.ruediste.p2psync.libp2p.core.P2PInputStream;
import com.github.ruediste.p2psync.libp2p.core.P2POutputStream;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * Transfers protobuf messages over a stream, each preceded by its length (4
 * bytes, big endian). Used by all protocols exchanging data between devices.
 */
public final class MessageFraming {
    static final int MAX_MESSAGE_BYTES = 1024 * 1024 + 16 * 1024;

    private MessageFraming() {
    }

    /** @throws IllegalArgumentException if the message is too large */
    public static void write(P2POutputStream out, MessageLite message) {
        byte[] data = message.toByteArray();
        if (data.length > MAX_MESSAGE_BYTES)
            throw new IllegalArgumentException("The frame is too large");
        byte[] frame = ByteBuffer.allocate(Integer.BYTES + data.length).putInt(data.length).put(data).array();
        out.write(frame);
        out.flush();
    }

    /**
     * Waits for the next message.
     *
     * @throws UncheckedIOException     if the stream ends before
     * @throws IllegalArgumentException if the message is too large or malformed
     */
    public static <T extends MessageLite> T read(P2PInputStream in, Parser<T> parser) {
        byte[] header = new byte[Integer.BYTES];
        in.readFully(header);
        int length = ByteBuffer.wrap(header).getInt();
        if (length < 0 || length > MAX_MESSAGE_BYTES)
            throw new IllegalArgumentException("Invalid frame length " + length);
        // read in chunks, so memory is only allocated for data actually received
        var data = new ByteArrayOutputStream();
        byte[] chunk = new byte[16 * 1024];
        while (data.size() < length) {
            int n = in.read(chunk, 0, Math.min(chunk.length, length - data.size()));
            if (n < 0)
                throw new UncheckedIOException(new EOFException("Unexpected end of stream"));
            data.write(chunk, 0, n);
        }
        try {
            return parser.parseFrom(data.toByteArray());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed frame", e);
        }
    }
}
