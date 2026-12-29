package com.github.ruediste.p2psync.sync;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;
import com.github.ruediste.p2psync.node.MessageFraming;
import com.github.ruediste.p2psync.node.PartTransferHelper;
import com.github.ruediste.p2psync.node.TransferWatchdog;
import com.github.ruediste.p2psync.proto.Sync.SyncKeepAliveProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.user.UserProofProtocol;

/**
 * The protocol retrieving the operations of a sync unit from another node, see
 * {@code doc/core-concepts.md}. The requesting node sends what it has, and the
 * other
 * one responds with everything which is missing.
 */
public final class SyncProtocol implements ProtocolBinding<P2PStream, Void> {
    public static final String PROTOCOL = "/p2p-sync/unit-sync/1.0.0";
    private static final long KEEP_ALIVE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** Gives the requesting node access to the responses of the other node. */
    interface ResponseReader {
        /** Waits for the next response. */
        SyncResponseProto next();

        /**
         * Has to be called regularly while no responses are read, so neither of the
         * nodes aborts the transfer.
         */
        void keepAlive();
    }

    private final SyncResponseService service;
    private final UserProofProtocol userProofs;

    public SyncProtocol(SyncResponseService service, UserProofProtocol userProofs) {
        this.service = service;
        this.userProofs = userProofs;
    }

    @Override
    public ProtocolDescriptor getProtocolDescriptor() {
        return new ProtocolDescriptor(PROTOCOL);
    }

    // ------------------------------------------------------------------
    // Requesting node
    // ------------------------------------------------------------------

    @Override
    public P2PStream initInitiator(P2PStream stream, String selectedProtocol) {
        return stream;
    }

    /**
     * Sends a request to the node at the other end of the connection.
     *
     * @param owner   of the requested sync unit
     * @param handler processes the responses. The transfer ends when it returns.
     * @throws IllegalStateException if the owner has not been proven on this
     *                               connection
     *                               using {@link UserProofProtocol#hostedUsers}.
     *                               Nothing
     *                               is sent in this case.
     */
    <T> T request(Connection connection, UserId owner, SyncRequestProto request, Function<ResponseReader, T> handler) {
        if (!userProofs.isProven(connection, owner))
            throw new IllegalStateException("The peer has not proven that it hosts user " + owner);
        // Closing the connection wakes this thread, whatever it is waiting for
        try (var watchdog = new TransferWatchdog(connection::close);
                P2PStream stream = connection.muxerSession().createStream(this)) {
            MessageFraming.write(stream.getOut(), request);
            return handler.apply(new ResponseReader() {
                private long lastKeepAlive = System.nanoTime();

                @Override
                public SyncResponseProto next() {
                    var response = MessageFraming.read(stream.getIn(), SyncResponseProto.parser());
                    watchdog.progress();
                    if (response.getChunk().getData().size() > PartTransferHelper.MAX_CHUNK_BYTES)
                        throw new IllegalArgumentException("The chunk is too large");
                    return response;
                }

                @Override
                public void keepAlive() {
                    watchdog.progress();
                    if (System.nanoTime() - lastKeepAlive > KEEP_ALIVE_INTERVAL_NANOS) {
                        MessageFraming.write(stream.getOut(), SyncKeepAliveProto.getDefaultInstance());
                        lastKeepAlive = System.nanoTime();
                    }
                }
            });
        }
    }

    // ------------------------------------------------------------------
    // Responding node
    // ------------------------------------------------------------------

    /** Answers a request. An exception makes the caller reset the stream. */
    @Override
    public Void initResponder(P2PStream stream, String selectedProtocol) {
        try (var watchdog = new TransferWatchdog(stream::close)) {
            var request = MessageFraming.read(stream.getIn(), SyncRequestProto.parser());
            Thread.ofVirtual().name("sync-keep-alive").start(() -> readKeepAlives(stream, watchdog));
            service.respond(request, owner -> userProofs.proveInitiator(stream, owner), response -> {
                MessageFraming.write(stream.getOut(), response);
                watchdog.progress();
            });
        }
        stream.close();
        return null;
    }

    /**
     * Ends the transfer if the other node closes the stream, even while waiting to
     * send more data.
     */
    private static void readKeepAlives(P2PStream stream, TransferWatchdog watchdog) {
        try {
            while (true) {
                MessageFraming.read(stream.getIn(), SyncKeepAliveProto.parser());
                watchdog.progress();
            }
        } catch (RuntimeException e) {
            // closed by either side
            try {
                stream.close();
            } catch (RuntimeException e2) {
                // the connection has been closed
            }
        }
    }
}
