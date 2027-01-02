package com.github.ruediste.p2psync.libp2p.mux;

import java.time.Duration;
import java.util.List;

import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;

/**
 * The multiplexer session, capable of opening new streams over a single
 * underlying connection.
 */
public interface MuxerSession {
    /**
     * Initiates a new stream, negotiating one of the given protocol bindings
     * over it via multistream-select (acting as initiator).
     */
    <TInitiator> TInitiator createStream(List<ProtocolBinding<TInitiator, ?>> protocols);

    default <TInitiator> TInitiator createStream(ProtocolBinding<TInitiator, ?> protocol) {
        return createStream(List.of(protocol));
    }

    /**
     * Closes the muxer session and releases all resources.
     */
    void close();

    /** Whether at least one stream is open. */
    default boolean hasStreams() {
        return false;
    }

    /**
     * Whether the remote peer answers. Blocks until it does, or the timeout has passed.
     */
    default boolean isResponsive(Duration timeout) {
        return !isClosed();
    }

    /**
     * Whether the underlying connection/session has been closed.
     */
    default boolean isClosed() {
        return false;
    }
}