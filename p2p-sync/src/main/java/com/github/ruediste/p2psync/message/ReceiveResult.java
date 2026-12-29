package com.github.ruediste.p2psync.message;

import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;

/** The outcome of receiving a message. */
sealed interface ReceiveResult {

    /** The message is in the inbox, or was received before. */
    record Received(MessageReceipt receipt) implements ReceiveResult {
    }

    record Rejected(DeliveryRejectionProto reason) implements ReceiveResult {
    }
}
