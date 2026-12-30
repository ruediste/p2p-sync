package com.github.ruediste.p2psync.message;

import com.github.ruediste.p2psync.identity.ProfileId;

/**
 * All messages exchanged with a person, see {@code doc/messages.md}. The messages
 * are read using {@link MessageStore#messages}.
 *
 * @param person       can be the owner, for notes
 * @param latestMillis the time of the latest message or draft
 * @param unreadCount  the number of unread messages
 * @param latest       the latest message, {@code null} if there is only a draft
 * @param draft        the message being written, {@code null} if there is none
 */
public record Conversation(ProfileId person, long latestMillis, int unreadCount, ConversationMessage latest,
        Draft draft) {
}
