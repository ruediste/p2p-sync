package com.github.ruediste.p2psync.message;

/**
 * The outcome of sending a draft. If it was rejected, the draft is kept
 * unchanged.
 */
public sealed interface SendResult {

    /** @param message without the beginning of the text */
    record Sent(Message message) implements SendResult {
    }

    record Rejected(Reason reason) implements SendResult {
    }

    enum Reason {
        DRAFT_MISSING("The draft does not exist anymore"),
        /** Another device has removed it while the draft was being sent. */
        ATTACHMENT_MISSING("An attachment has been removed on another device"),
        SENT_ALREADY("The draft has been sent already"),
        NO_RECIPIENT("The message has no recipient"),
        EMPTY("The message is empty"),
        TOO_MANY_ATTACHMENTS("A message can have at most " + Message.MAX_ATTACHMENTS + " attachments"),
        ATTACHMENTS_TOO_LARGE("The descriptions of the attachments are too large"),
        INVALID("The message does not match the draft");

        /** For the profile. */
        public final String text;

        Reason(String text) {
            this.text = text;
        }
    }
}
