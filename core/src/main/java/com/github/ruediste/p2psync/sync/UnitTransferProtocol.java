package com.github.ruediste.p2psync.sync;

import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

import com.github.ruediste.p2psync.device.MessageFraming;
import com.github.ruediste.p2psync.device.TransferWatchdog;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.proto.Sync.SyncKeepAliveProto;
import com.github.ruediste.p2psync.util.AppThreads;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * Base class of the protocols retrieving the data of a sync unit from another
 * device: a single request is answered by any number of responses. The requesting
 * device keeps the transfer alive while it is processing them.
 *
 * @param <Q> the type of the request
 * @param <R> the type of the responses
 */
public abstract class UnitTransferProtocol<Q extends MessageLite, R extends MessageLite>
        implements ProtocolBinding<P2PStream, Void> {
    private static final long KEEP_ALIVE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** Gives the requesting device access to the responses of the other device. */
    public interface ResponseReader<R> {
        /** Waits for the next response. */
        R next();

        /**
         * Has to be called regularly while no responses are read, so neither of the
         * devices aborts the transfer.
         */
        void keepAlive();
    }

    /** Answers the requests of other devices. */
    public interface Responder<Q, R> {
        /**
         * @param provenProfiles challenges the requesting device to prove which of the
         *                       profiles it hosts. If some have been proven before, only
         *                       returns those.
         * @param responseSender sends a response to the requesting device
         */
        void respond(Q request, Function<Set<ProfileId>, Set<ProfileId>> provenProfiles, Consumer<R> responseSender);
    }

    private final ProtocolDescriptor descriptor;
    private final Parser<Q> requestParser;
    private final Parser<R> responseParser;
    private final Responder<Q, R> responder;
    private final ProfileProofProtocol profileProofs;

    protected UnitTransferProtocol(String protocol, Parser<Q> requestParser, Parser<R> responseParser,
            Responder<Q, R> responder, ProfileProofProtocol profileProofs) {
        descriptor = new ProtocolDescriptor(protocol);
        this.requestParser = requestParser;
        this.responseParser = responseParser;
        this.responder = responder;
        this.profileProofs = profileProofs;
    }

    @Override
    public final ProtocolDescriptor getProtocolDescriptor() {
        return descriptor;
    }

    // ------------------------------------------------------------------
    // Requesting device
    // ------------------------------------------------------------------

    @Override
    public final P2PStream initInitiator(P2PStream stream, String selectedProtocol) {
        return stream;
    }

    /**
     * Sends a request to the device at the other end of the connection.
     *
     * @param profiles those which may access the requested sync unit
     * @param handler  processes the responses. The transfer ends when it returns.
     * @throws IllegalStateException if none of them has been proven on this
     *                               connection using
     *                               {@link ProfileProofProtocol#hostedProfiles}. Nothing
     *                               is sent in this case.
     */
    public final <T> T request(Connection connection,
            Set<ProfileId> profiles, Q request, Function<ResponseReader<R>, T> handler) {
        if (!profileProofs.isAnyProven(connection, profiles))
            throw new IllegalStateException("The peer has not proven that it hosts one of the profiles " + profiles);
        // Closing the connection wakes this thread, whatever it is waiting for
        try (var watchdog = new TransferWatchdog(connection::close);
                P2PStream stream = connection.muxerSession().createStream(this)) {
            MessageFraming.write(stream.getOut(), request);
            return handler.apply(new ResponseReader<>() {
                private long lastKeepAlive = System.nanoTime();

                @Override
                public R next() {
                    var response = MessageFraming.read(stream.getIn(), responseParser);
                    watchdog.progress();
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
    // Responding device
    // ------------------------------------------------------------------

    /** Answers a request. An exception makes the caller reset the stream. */
    @Override
    public final Void initResponder(P2PStream stream, String selectedProtocol) {
        try (var watchdog = new TransferWatchdog(stream::close)) {
            var request = MessageFraming.read(stream.getIn(), requestParser);
            AppThreads.start("sync-keep-alive", () -> readKeepAlives(stream, watchdog));
            responder.respond(request, profiles -> profileProofs.proveInitiator(stream, profiles), response -> {
                MessageFraming.write(stream.getOut(), response);
                watchdog.progress();
            });
        }
        stream.close();
        return null;
    }

    /**
     * Ends the transfer if the other device closes the stream, even while waiting to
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
