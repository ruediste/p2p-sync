package com.github.ruediste.p2psync.message;

/** Where a message is stored. */
public enum MessageBox {
    INBOX,
    /** The outbox or the sent messages, wherever the message is. */
    OUTGOING
}
