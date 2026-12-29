package com.github.ruediste.p2psync.message;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;
import com.github.ruediste.p2psync.node.MessageFraming;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.PartTransferHelper;
import com.github.ruediste.p2psync.node.TransferWatchdog;
import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;
import com.github.ruediste.p2psync.proto.Message.DeliveryResponseProto;
import com.github.ruediste.p2psync.proto.Message.MessageChunkProto;
import com.github.ruediste.p2psync.proto.Message.MessageOfferProto;
import com.github.ruediste.p2psync.proto.Message.MessagePositionProto;
import com.github.ruediste.p2psync.user.UserProofProtocol;

/**
 * The protocol handing a message over to a node hosting the recipient, see
 * {@code doc/messages.md}. The message is offered first, and then streamed in
 * chunks. An interrupted transfer continues where it ended.
 */
public final class MessageProtocol implements ProtocolBinding<P2PStream, Void>, AutoCloseable {
    public static final String PROTOCOL = "/p2p-sync/message/1.0.0";
    /** Maximum amount of data in a {@link MessageChunkProto}. */
    public static final int MAX_CHUNK_BYTES = PartTransferHelper.MAX_CHUNK_BYTES;

    /**
     * The outcome of the delivery of a message: either a valid receipt or an error.
     */
    public record Outcome(MessageReceipt receipt, String error) {
    }

    private final Node node;
    private final MessageReceptionService reception;
    private final UserProofProtocol userProofs;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public MessageProtocol(Node node, MessageReceptionService reception, UserProofProtocol userProofs) {
        this.node = node;
        this.reception = reception;
        this.userProofs = userProofs;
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
     * Hands a message of the outbox over to the node at the other end of the
     * connection. Blocks until the whole message has been transferred.
     *
     * @throws IllegalStateException            if the recipient has not been proven
     *                                          on this connection using
     *                                          {@link UserProofProtocol#hostedUsers}.
     *                                          Nothing is sent in this case.
     * @throws java.util.NoSuchElementException if the message has been deleted
     */
    public Outcome deliver(Connection connection, Message message) {
        if (!userProofs.isProven(connection, message.recipient()))
            throw new IllegalStateException("The peer has not proven that it hosts user " + message.recipient());
        // Closing the connection wakes this thread, whatever it is waiting for
        try (var watchdog = new TransferWatchdog(connection::close);
                P2PStream stream = connection.muxerSession().createStream(this)) {
            MessageFraming.write(stream.getOut(), MessageOfferProto.newBuilder()
                    .setSender(message.sender().toProto())
                    .setMessageId(message.key().messageId().toProto())
                    .setRecipient(message.recipient().toProto()).build());
            var response = MessageFraming.read(stream.getIn(), DeliveryResponseProto.parser());
            watchdog.progress();
            if (response.hasPosition())
                response = transfer(stream, message, response.getPosition(), watchdog);
            return outcome(connection, message, response);
        }
    }

    private DeliveryResponseProto transfer(P2PStream stream, Message message, MessagePositionProto start,
            TransferWatchdog watchdog) {
        // The message can be rejected at any time. Closing the stream ends the sending.
        var response = CompletableFuture.supplyAsync(() -> readFinalResponse(stream, watchdog), executor);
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

    private static DeliveryResponseProto readFinalResponse(P2PStream stream, TransferWatchdog watchdog) {
        while (true) {
            var response = MessageFraming.read(stream.getIn(), DeliveryResponseProto.parser());
            watchdog.progress();
            if (!response.getVerifying())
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
        return node.read(() -> reader.apply(node.userSyncUnit(message.sender()).messages));
    }

    private Outcome outcome(Connection connection, Message message, DeliveryResponseProto response) {
        if (response.hasReceipt()) {
            try {
                MessageReceipt receipt = MessageReceipt.verify(response.getReceipt());
                if (receipt.confirms(message))
                    return new Outcome(receipt, null);
            } catch (IllegalArgumentException e) {
                // handled below
            }
            return new Outcome(null, "The receipt of the recipient is not valid");
        }
        if (response.getRejected() == DeliveryRejectionProto.NOT_HOSTED)
            userProofs.forgetProof(connection, message.recipient());
        return new Outcome(null, switch (response.getRejected()) {
            case NOT_HOSTED -> "The node does not host the recipient anymore";
            case UNIT_UNAVAILABLE -> "The data of the recipient is not available on the node yet";
            case INVALID -> "The node of the recipient considers the message invalid";
            case TOO_LARGE -> "The node of the recipient considers the message too large";
            case BUSY -> "The node of the recipient is receiving the message already";
            default -> "The node of the recipient rejected the message";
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
