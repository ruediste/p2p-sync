package com.github.ruediste.p2psync.sync;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.identity.UserId;

/**
 * Decides when the operations of other nodes are acknowledged, see
 * {@code doc/core-concepts.md}. After operations have been merged, it waits for
 * some time, so many changes cause a single acknowledgment. The
 * {@link SyncService} determines what has to be acknowledged.
 *
 * <p>
 * An acknowledgment tells the other nodes which operations this node has
 * received. Once all active nodes have acknowledged an operation, nobody has to
 * retrieve it anymore, and no operation authored without knowing it can arrive.
 * This will be used to remove old operations from the log, and the content of
 * deleted messages and drafts with them. Neither is implemented yet.
 */
public final class AcknowledgmentAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(AcknowledgmentAppCtrl.class);

    private final SyncService service;
    private final long delayNanos;
    private final Consumer<UserId> mergedListener = ignored -> merged();
    private final Thread thread;

    // guarded by this
    /**
     * Whether operations could have been merged since the last acknowledgment.
     * Initially true, as the application could have been closed before
     * acknowledging them.
     */
    private boolean merged = true;
    private boolean stopped;

    /** @param delay between merging operations and acknowledging them */
    public AcknowledgmentAppCtrl(SyncService service, Duration delay) {
        this.service = service;
        delayNanos = delay.toNanos();
        thread = Thread.ofVirtual().name("acknowledgment").unstarted(this::run);
    }

    public void start() {
        service.merged.addListener(mergedListener);
        thread.start();
    }

    public synchronized void stop() {
        service.merged.removeListener(mergedListener);
        stopped = true;
        notifyAll();
    }

    /**
     * Waits a moment for the thread to end. It does not access the node after the
     * node was closed.
     */
    public void awaitStopped() {
        try {
            thread.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized void merged() {
        merged = true;
        notifyAll();
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    private void run() {
        while (awaitMerged()) {
            try {
                service.acknowledgeAll();
            } catch (RuntimeException e) {
                if (!isStopped())
                    LOG.warn("Acknowledging operations failed", e);
            }
        }
    }

    /**
     * Waits until operations have been merged, and then for the delay. Returns
     * false if stopped.
     */
    private synchronized boolean awaitMerged() {
        try {
            while (!merged && !stopped)
                wait();
            long end = System.nanoTime() + delayNanos;
            long remaining;
            while (!stopped && (remaining = end - System.nanoTime()) > 0)
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
        } catch (InterruptedException e) {
            return false;
        }
        merged = false;
        return !stopped;
    }
}
