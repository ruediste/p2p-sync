package com.github.ruediste.p2psync.message;

/**
 * The position of a message in the inbox, the outbox, the sent messages or the
 * drafts, used to read these page by page. The message does not have to exist
 * anymore.
 *
 * @param timeMillis the receive time in the inbox, the time of the last change
 *                   for drafts, the send time otherwise
 */
public record MessageCursor(long timeMillis, MessageKey key) {
    /** The position in the outbox or the sent messages. */
    public static MessageCursor of(Message message) {
        return new MessageCursor(message.sentAtMillis(), message.key());
    }

    public static MessageCursor of(InboxMessage message) {
        return new MessageCursor(message.receivedAtMillis(), message.message().key());
    }
}
