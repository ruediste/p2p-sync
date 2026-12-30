package com.github.ruediste.p2psync.message;

/**
 * A message in a {@link Conversation}.
 *
 * @param timeMillis when it was received or sent, by the clock of the devices of the
 *                   owner
 * @param state      what is shown to the user
 */
public record ConversationMessage(Message message, long timeMillis, State state) {
    public enum State {
        /** Received, but not read yet. */
        UNREAD,
        /** Received and read. */
        READ,
        /** Sent, but not delivered yet. */
        WAITING,
        /** Delivered to a device of the recipient. */
        DELIVERED
    }

    /** Whether it was sent by the owner. */
    public boolean isOutgoing() {
        return state == State.WAITING || state == State.DELIVERED;
    }

    public MessageKey key() {
        return message.key();
    }

    /** Where the content is stored. */
    public MessageBox box() {
        return isOutgoing() ? MessageBox.OUTGOING : MessageBox.INBOX;
    }
}
