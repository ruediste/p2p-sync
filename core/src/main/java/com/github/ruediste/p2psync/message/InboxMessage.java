package com.github.ruediste.p2psync.message;

/** A message in the inbox of a user. */
public record InboxMessage(Message message, long receivedAtMillis, boolean read) {
}
