package com.github.ruediste.p2psync.message;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.MessageFraming;
import com.github.ruediste.p2psync.device.PartTransferHelper;
import com.github.ruediste.p2psync.device.TransferWatchdog;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;
import com.github.ruediste.p2psync.proto.Message.DeliveryResponseProto;
import com.github.ruediste.p2psync.proto.Message.MessageChunkProto;
import com.github.ruediste.p2psync.proto.Message.MessageOfferProto;
import com.github.ruediste.p2psync.proto.Message.MessagePositionProto;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * The protocol handing a message over to a device hosting the recipient, see
 * {@code doc/messages.md}. The message is offered first, and then streamed in
 * chunks. An interrupted transfer continues where it ended.
 */
public final class MessageProtocol implements ProtocolBinding<P2PStream, Void>, AutoCloseable {
    public static final String PROTOCOL = "/p2p-sync/message/1.0.0";
    /** Maximum amount of data in a {@link MessageChunkProto}. */
    public static final int MAX_CHUNK_BYTES = PartTransferHelper.MAX_CHUNK_BYTES;

    /**
     * The outcome of the delivery of a message: either an answer which is final and has been
     * verified, or an error.
     */
    record Outcome(ReceiveResult result, String error) {
    }

    private final Device device;
    private final MessageReceptionService reception;
    private final ProfileProofProtocol profileProofs;
    private final ExecutorService executor = AppThreads.newExecutor();

    public MessageProtocol(Device device, MessageReceptionService reception, ProfileProofProtocol profileProofs) {
        this.device = device;
        this.reception = reception;
        this.profileProofs = profileProofs;
    }

    @Override
    public ProtocolDescriptor getProtocolDescriptor() {
        return new ProtocolDescriptor(PROTOCOL);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------
    // Sender
    // ------------------------------------------------------------------

    @Override
    public P2PStream initInitiator(P2PStream stream, String selectedProtocol) {
        return stream;
    }

    /**
     * Hands a message of the outbox over to the device at the other end of the
     * connection. Blocks until the whole message has been transferred.
     *
     * @throws IllegalStateException            if the recipient has not been proven
     *                                          on this connection using
     *                                          {@link ProfileProofProtocol#hostedProfiles}.
     *                                          Nothing is sent in this case.
     * @throws java.util.NoSuchElementException if the message has been deleted
     */
    Outcome deliver(Connection connection, Message message) {
        if (!profileProofs.isProven(connection, message.recipient()))
            throw new IllegalStateException("The peer has not proven that it hosts profile " + message.recipient());
        // Closing the connection wakes this thread, whatever it is waiting for
        try (var watchdog = new TransferWatchdog(connection::close);
                P2PStream stream = connection.muxerSession().createStream(this)) {
            MessageFraming.write(stream.getOut(), MessageOfferProto.newBuilder()
                    .setSender(message.sender().toProto())
                    .setMessageId(message.key().messageId().toProto())
                    .setRecipient(message.recipient().toProto()).build());
            var response = readResponse(stream, watchdog);
            if (response.hasPosition())
                response = transfer(stream, message, response.getPosition(), watchdog);
            return outcome(connection, message, response);
        }
    }

    private DeliveryResponseProto transfer(P2PStream stream, Message message, MessagePositionProto start,
            TransferWatchdog watchdog) {
        // The message can be rejected at any time. Closing the stream ends the sending.
        var response = CompletableFuture.supplyAsync(() -> readResponse(stream, watchdog), executor);
        response.whenComplete((result, error) -> stream.close());
        try {
            sendParts(stream, message, start, watchdog);
        } catch (RuntimeException e) {
            if (!response.isDone())
                throw e;
        }
        try {
            return response.join();
        } catch (CompletionException e) {
            throw new IllegalStateException("The transfer was interrupted: " + e.getCause().getMessage(),
                    e.getCause());
        }
    }

    private static DeliveryResponseProto readResponse(P2PStream stream, TransferWatchdog watchdog) {
        while (true) {
            var response = MessageFraming.read(stream.getIn(), DeliveryResponseProto.parser());
            watchdog.progress();
            if (!response.getPreparing())
                return response;
        }
    }

    private void sendParts(P2PStream stream, Message message, MessagePositionProto start, TransferWatchdog watchdog) {
        long offset = start.getOffset();
        for (int part = start.getPart(); part <= message.lastPart(); part++) {
            int currentPart = part;
            long length = read(message, store -> store.contentLength(MessageBox.OUTGOING, message.key(), currentPart));
            if (offset < 0 || offset > length)
                throw new IllegalStateException("The peer requested an invalid position");
            PartTransferHelper.send(offset, length,
                    position -> read(message, store -> store.readContent(MessageBox.OUTGOING, message.key(),
                            currentPart, position, PartTransferHelper.READ_BYTES)),
                    (position, data, lastOfPart) -> {
                        MessageFraming.write(stream.getOut(), MessageChunkProto.newBuilder().setPart(currentPart)
                                .setData(data).setLastOfPart(lastOfPart).build());
                        watchdog.progress();
                    });
            offset = 0;
        }
    }

    private <T> T read(Message message, Function<MessageStore, T> reader) {
        return device.read(() -> reader.apply(device.profileSyncUnit(message.sender()).messages));
    }

    private Outcome outcome(Connection connection, Message message, DeliveryResponseProto response) {
        if (response.hasReceipt()) {
            try {
                MessageReceipt receipt = MessageReceipt.verify(response.getReceipt());
                if (receipt.confirms(message))
                    return new Outcome(new ReceiveResult.Received(receipt), null);
            } catch (IllegalArgumentException e) {
                // handled below
            }
            return new Outcome(null, "The receipt of the recipient is not valid");
        }
        if (response.hasFinallyRejected()) {
            try {
                MessageRejection rejection = MessageRejection.verify(response.getFinallyRejected());
                if (rejection.concerns(message))
                    return new Outcome(new ReceiveResult.FinallyRejected(rejection), null);
            } catch (IllegalArgumentException e) {
                // handled below
            }
            return new Outcome(null, "The rejection of the recipient is not valid");
        }
        if (response.getRejected() == DeliveryRejectionProto.NOT_HOSTED)
            profileProofs.forgetProof(connection, message.recipient());
        return new Outcome(null, switch (response.getRejected()) {
            case NOT_HOSTED -> "The device does not host the recipient anymore";
            case UNIT_UNAVAILABLE -> "The data of the recipient is not available on the device yet";
            case INVALID -> "The device of the recipient considers the message invalid";
            case TOO_LARGE -> "The device of the recipient considers the message too large";
            case BUSY -> "The device of the recipient is receiving the message already";
            default -> "The device of the recipient rejected the message";
        });
    }

    // ------------------------------------------------------------------
    // Receiver
    // ------------------------------------------------------------------

    /** Receives a message. An exception makes the caller reset the stream. */
    @Override
    public Void initResponder(P2PStream stream, String selectedProtocol) {
        try (var watchdog = new TransferWatchdog(stream::close)) {
            var offer = MessageFraming.read(stream.getIn(), MessageOfferProto.parser());
            reception.receive(offer, () -> {
                var chunk = MessageFraming.read(stream.getIn(), MessageChunkProto.parser());
                watchdog.progress();
                if (chunk.getData().size() > MAX_CHUNK_BYTES)
                    throw new IllegalArgumentException("The chunk is too large");
                return chunk;
            }, response -> {
                MessageFraming.write(stream.getOut(), response);
                watchdog.progress();
            });
        }
        stream.close();
        return null;
    }
}
