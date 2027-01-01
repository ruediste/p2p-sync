package com.github.ruediste.p2psync.message;

import java.util.HashSet;
import java.util.Set;

/**
 * The messages a profile is receiving at the moment. Ensures that the partial
 * message of each is only written by one thread at a time. Kept in memory only.
 * Thread safe, the device lock is not required.
 */
final class MessageReceptions {
    private final Set<MessageKey> active = new HashSet<>();

    /**
     * Has to be followed by {@link #end(MessageKey)} if successful.
     *
     * @return false if the message is being received already
     */
    synchronized boolean start(MessageKey key) {
        return active.add(key);
    }

    synchronized boolean isActive(MessageKey key) {
        return active.contains(key);
    }

    synchronized void end(MessageKey key) {
        active.remove(key);
    }
}
