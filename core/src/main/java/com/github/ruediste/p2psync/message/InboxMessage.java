package com.github.ruediste.p2psync.message;

/** A message in the inbox of a profile. */
public record InboxMessage(Message message, long receivedAtMillis, boolean read) {
}
