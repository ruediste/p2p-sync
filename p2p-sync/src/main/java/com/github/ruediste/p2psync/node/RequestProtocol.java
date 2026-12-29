package com.github.ruediste.p2psync.node;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;
import com.github.ruediste.p2psync.libp2p.mux.MuxerSession;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * Base class of the protocols with one request and one response per stream.
 * Both are protobuf messages, each preceded by its length (4 bytes, big
 * endian).
 *
 * @param <R> the type of the requests
 */
public abstract class RequestProtocol<R extends MessageLite>
        implements ProtocolBinding<P2PStream, Void>, AutoCloseable {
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

    /**
     * Sends a request to the node at the other end of the session and waits for the
     * response.
     */
    protected final <T extends MessageLite> T exchange(MuxerSession session, R request,
            Parser<T> responseParser) {
        var future = CompletableFuture.supplyAsync(() -> {
            try (P2PStream stream = session.createStream(this)) {
                MessageFraming.write(stream.getOut(), request);
                return MessageFraming.read(stream.getIn(), responseParser);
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
            session.close();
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
            MessageFraming.write(stream.getOut(), handle(stream, MessageFraming.read(stream.getIn(), requestParser)));
        } finally {
            watchdog.interrupt();
        }
        stream.close();
        return null;
    }
}
