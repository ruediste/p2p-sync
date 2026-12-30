package com.github.ruediste.p2psync.message;

import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.util.AppThreads;
import com.github.ruediste.p2psync.util.RetryDelayHelper;

/**
 * Decides when the pending messages of the profiles of the device are delivered, see
 * {@code doc/messages.md}, and knows the outcome. A single thread calls the
 * {@link MessageDeliveryService} whenever a message is sent, a peer becomes
 * available, or a retry is due. Active while the network is running.
 */
public final class MessageDeliveryAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(MessageDeliveryAppCtrl.class);
    private static final long MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final long CLEANUP_INTERVAL_NANOS = TimeUnit.HOURS.toNanos(1);
    private static final int MAX_FAILURES = 1000;
    private static final String NOT_FOUND = "No reachable device hosts the recipient";

    /** @param retryAt in terms of {@link System#nanoTime()} */
    private record Backoff(int attempts, long retryAt) {
    }

    private record Failure(ProfileId recipient, String reason) {
    }

    private final Device device;
    private final MessageService messages;
    private final PartialMessageService partialMessages;
    private final MessageDeliveryService service;
    private final Consumer<Message> messageSentListener = this::messageSent;
    /**
     * The outcome of the last attempt for the recipients which have pending
     * messages.
     */
    private final Map<ProfileId, DeliveryStatus> statuses = new ConcurrentHashMap<>();
    /**
     * Why messages were not delivered although a device hosting the recipient was
     * found. Limited, as there can be any number of pending messages.
     */
    private final Map<MessageKey, Failure> failures = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<MessageKey, Failure> eldest) {
            return size() > MAX_FAILURES;
        }
    });
    private final MessageDeliveryService.Progress progress = new MessageDeliveryService.Progress() {
        @Override
        public boolean isStopped() {
            return MessageDeliveryAppCtrl.this.isStopped();
        }

        @Override
        public void delivered(Message message) {
            failures.remove(message.key());
        }

        @Override
        public void failed(Message message, String reason) {
            failures.put(message.key(), new Failure(message.recipient(), reason));
        }
    };
    private final Thread thread;

    // guarded by this
    private final Map<ProfileId, Backoff> backoffs = new HashMap<>();
    private boolean woken = true;
    private boolean stopped;
    /** Incremented by each event which makes a retry worthwhile. */
    private long events;

    public MessageDeliveryAppCtrl(Device device, MessageService messages, PartialMessageService partialMessages,
            MessageDeliveryService service) {
        this.device = device;
        this.messages = messages;
        this.partialMessages = partialMessages;
        this.service = service;
        thread = AppThreads.unstarted("message-delivery", this::run);
    }

    public void start() {
        messages.messageSent.addListener(messageSentListener);
        thread.start();
    }

    public synchronized void stop() {
        messages.messageSent.removeListener(messageSentListener);
        stopped = true;
        notifyAll();
    }

    /**
     * Waits a moment for the thread to end. It does not access the device after the
     * device was closed.
     */
    public void awaitStopped() {
        try {
            thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Attempts to deliver to the recipient immediately. */
    private synchronized void messageSent(Message message) {
        backoffs.remove(message.recipient());
        statuses.remove(message.recipient());
        wake();
    }

    /**
     * Attempts to deliver all pending messages immediately, as a new peer might
     * host the recipients.
     */
    public synchronized void peerAvailable() {
        backoffs.clear();
        wake();
    }

    /**
     * Has to be called after merging operations of other devices: they can contain
     * messages sent there, which are delivered by any device hosting the sender.
     */
    public synchronized void messagesMerged() {
        wake();
    }

    private void wake() {
        events++;
        woken = true;
        notifyAll();
    }

    /**
     * The status of a pending message, or {@code null} if no delivery has been
     * attempted since the network was started.
     */
    public DeliveryStatus status(Message message) {
        DeliveryStatus status = statuses.get(message.recipient());
        Failure failure = failures.get(message.key());
        return status == null || failure == null ? status
                : new DeliveryStatus(status.lastAttempt(), status.nextAttempt(), failure.reason());
    }

    private void run() {
        long lastCleanup = System.nanoTime();
        while (awaitWork()) {
            try {
                if (System.nanoTime() - lastCleanup > CLEANUP_INTERVAL_NANOS) {
                    partialMessages.removeAbandoned(false);
                    lastCleanup = System.nanoTime();
                }
                deliverPending();
            } catch (RuntimeException e) {
                if (!isStopped())
                    LOG.warn("Message delivery failed", e);
            }
        }
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    /**
     * Waits until an event occurs or a retry is due. Returns false if the delivery
     * was stopped.
     */
    private synchronized boolean awaitWork() {
        long now = System.nanoTime();
        long wakeAt = now + MAX_WAIT_NANOS;
        for (Backoff backoff : backoffs.values()) {
            if (backoff.retryAt - wakeAt < 0)
                wakeAt = backoff.retryAt;
        }
        while (!woken && !stopped) {
            long remaining = wakeAt - System.nanoTime();
            if (remaining <= 0)
                break;
            try {
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            } catch (InterruptedException e) {
                return false;
            }
        }
        woken = false;
        return !stopped;
    }

    private void deliverPending() {
        long eventsBefore;
        synchronized (this) {
            eventsBefore = events;
        }
        Set<ProfileId> recipients = service.pendingRecipients(progress);
        if (isStopped())
            return;
        statuses.keySet().retainAll(recipients);
        var due = new HashSet<ProfileId>();
        synchronized (this) {
            backoffs.keySet().retainAll(recipients);
            long now = System.nanoTime();
            for (ProfileId recipient : recipients) {
                Backoff backoff = backoffs.get(recipient);
                if (backoff == null || backoff.retryAt - now <= 0)
                    due.add(recipient);
            }
        }
        if (due.isEmpty())
            return;

        // the reasons of the previous attempt do not apply anymore
        failures.values().removeIf(failure -> due.contains(failure.recipient()));
        Set<ProfileId> remaining = service.deliver(due, progress);
        if (isStopped())
            return;

        synchronized (this) {
            for (ProfileId recipient : due) {
                Backoff previous = backoffs.remove(recipient);
                // after an event during the attempt, try again immediately
                if (remaining.contains(recipient) && events == eventsBefore) {
                    int attempts = previous == null ? 1 : previous.attempts + 1;
                    long delay = RetryDelayHelper.after(attempts).toNanos();
                    backoffs.put(recipient, new Backoff(attempts, System.nanoTime() + delay));
                }
            }
            Instant now = Instant.now();
            for (ProfileId recipient : remaining) {
                Backoff backoff = backoffs.get(recipient);
                Instant next = backoff == null ? now : now.plusNanos(backoff.retryAt - System.nanoTime());
                LOG.info("Not all messages to profile {} delivered, next attempt at {}", recipient, next);
                statuses.put(recipient, new DeliveryStatus(now, next, NOT_FOUND));
            }
        }
        device.changed.trigger(device);
    }
}
