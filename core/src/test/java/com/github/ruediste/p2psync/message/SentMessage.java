package com.github.ruediste.p2psync.message;

/**
 * A delivered message sent by a profile.
 *
 * @param deliveredAtMillis when the recipient received the message according to
 *                          its receipt
 */
public record SentMessage(Message message, long deliveredAtMillis) {
}
