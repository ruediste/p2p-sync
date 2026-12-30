package com.github.ruediste.p2psync.sync;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * Decides when the operations of other devices are acknowledged, and when old
 * operations are removed from the log, see {@code doc/core-concepts.md}. After
 * a change, it waits for some time, so many changes are handled at once. The
 * {@link SyncService} determines what has to be done.
 *
 * <p>
 * An acknowledgment tells the other devices which operations this device has
 * received. Once all active devices have acknowledged an operation, nobody has to
 * retrieve it anymore, and no operation authored without knowing it can arrive.
 * Therefore it can be removed, which also frees the content of deleted messages
 * and drafts.
 */
public final class LogMaintenanceAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(LogMaintenanceAppCtrl.class);

    private final SyncService service;
    private final long delayNanos;
    private final Device device;
    private final Consumer<Device> changedListener = ignored -> changed();
    private final Thread thread;

    // guarded by this
    /**
     * Whether there were changes since the last maintenance, local ones or those of
     * other devices. Initially true, as the application could have been closed before
     * handling them.
     */
    private boolean changed = true;
    private boolean stopped;

    /** @param delay between a change and the maintenance */
    public LogMaintenanceAppCtrl(Device device, SyncService service, Duration delay) {
        this.device = device;
        this.service = service;
        delayNanos = delay.toNanos();
        thread = AppThreads.unstarted("log-maintenance", this::run);
    }

    public void start() {
        device.changed.addListener(changedListener);
        thread.start();
    }

    public synchronized void stop() {
        device.changed.removeListener(changedListener);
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

    private synchronized void changed() {
        changed = true;
        notifyAll();
    }

    private synchronized boolean isStopped() {
        return stopped;
    }

    private void run() {
        while (awaitChange())
            maintain();
    }

    /** Maintains the log on the calling thread if there were changes. */
    public void runNow() {
        synchronized (this) {
            if (!changed || stopped)
                return;
            changed = false;
        }
        maintain();
    }

    private void maintain() {
        try {
            service.acknowledgeAll();
            service.truncateAll();
        } catch (RuntimeException e) {
            if (!isStopped())
                LOG.warn("Maintaining the operation log failed", e);
        }
    }

    /**
     * Waits until there is a change, and then for the delay. Returns false if
     * stopped.
     */
    private synchronized boolean awaitChange() {
        try {
            while (!changed && !stopped)
                wait();
            long end = System.nanoTime() + delayNanos;
            long remaining;
            while (!stopped && (remaining = end - System.nanoTime()) > 0)
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
        } catch (InterruptedException e) {
            return false;
        }
        changed = false;
        return !stopped;
    }
}
