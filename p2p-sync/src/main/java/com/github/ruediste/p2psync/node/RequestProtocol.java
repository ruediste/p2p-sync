package com.github.ruediste.p2psync.node;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PInputStream;
import com.github.ruediste.p2psync.libp2p.core.P2POutputStream;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * Base class of the protocols with one request and one response per stream. Both
 * are protobuf messages, each preceded by its length (4 bytes, big endian).
 *
 * @param <R> the type of the requests
 */
public abstract class RequestProtocol<R extends MessageLite> implements ProtocolBinding<P2PStream, Void>, AutoCloseable {
    static final int MAX_FRAME_BYTES = 1024 * 1024 + 16 * 1024;
    private static final long TIMEOUT_SECONDS = 30;

    private final ProtocolDescriptor descriptor;
    private final Parser<R> requestParser;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    protected RequestProtocol(String protocol, Parser<R> requestParser) {
        this.descriptor = new ProtocolDescriptor(protocol);
        this.requestParser = requestParser;
    }

    /**
     * Handles a request of another node. An exception ends the stream without a
     * response.
     */
    protected abstract MessageLite handle(P2PStream stream, R request);

    @Override
    public final ProtocolDescriptor getProtocolDescriptor() {
        return descriptor;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    @Override
    public final P2PStream initInitiator(P2PStream stream, String selectedProtocol) {
        return stream;
    }

    /** Sends a request to the node at the other end of the connection and waits for the response. */
    protected final <T extends MessageLite> T exchange(Connection connection, R request,
            Parser<T> responseParser) {
        var future = CompletableFuture.supplyAsync(() -> {
            try (P2PStream stream = connection.muxerSession().createStream(this)) {
                writeFrame(stream.getOut(), request);
                return readFrame(stream.getIn(), responseParser);
            }
        }, executor);
        try {
            return future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Request to peer failed: " + e.getCause().getMessage(), e.getCause());
        } catch (TimeoutException e) {
            // The peer is gone or stuck. Closing the connection also ends the request.
            connection.close();
            throw new IllegalStateException("The peer did not respond", e);
        }
    }

    /** Handles a request. An exception makes the caller reset the stream. */
    @Override
    public final Void initResponder(P2PStream stream, String selectedProtocol) {
        Thread watchdog = Thread.ofVirtual().name("request-timeout").start(() -> {
            try {
                Thread.sleep(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
                stream.close();
            } catch (InterruptedException e) {
                // the request has been completed
            }
        });
        try {
            writeFrame(stream.getOut(), handle(stream, readFrame(stream.getIn(), requestParser)));
        } finally {
            watchdog.interrupt();
        }
        stream.close();
        return null;
    }

    // ------------------------------------------------------------------
    // Framing
    // ------------------------------------------------------------------

    public static void writeFrame(P2POutputStream out, MessageLite message) {
        byte[] data = message.toByteArray();
        if (data.length > MAX_FRAME_BYTES)
            throw new IllegalArgumentException("The frame is too large");
        byte[] frame = ByteBuffer.allocate(Integer.BYTES + data.length).putInt(data.length).put(data).array();
        out.write(frame);
        out.flush();
    }

    public static <T extends MessageLite> T readFrame(P2PInputStream in, Parser<T> parser) {
        byte[] header = new byte[Integer.BYTES];
        in.readFully(header);
        int length = ByteBuffer.wrap(header).getInt();
        if (length < 0 || length > MAX_FRAME_BYTES)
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
