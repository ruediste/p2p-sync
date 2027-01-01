package com.github.ruediste.p2psync.message;

import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;

/** The outcome of receiving a message. */
sealed interface ReceiveResult {

    /**
     * The message is in the inbox, or was received before. It can also have been discarded,
     * if the sender is blocked and should not know.
     */
    record Received(MessageReceipt receipt) implements ReceiveResult {
    }

    /** The sender may try again. */
    record Rejected(DeliveryRejectionProto reason) implements ReceiveResult {
    }

    /** The sender is blocked and is told, now or when the message arrived first. */
    record FinallyRejected(MessageRejection rejection) implements ReceiveResult {
    }
}
