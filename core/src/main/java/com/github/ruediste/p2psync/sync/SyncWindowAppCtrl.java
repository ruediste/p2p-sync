package com.github.ruediste.p2psync.sync;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkAppCtrl;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.sync.SyncWindowRules.Period;

/**
 * Synchronizes in the background for a short time, see {@link SyncWindowRules}.
 * The platform decides when a window is opened.
 */
public final class SyncWindowAppCtrl {
    /** The time as seen by this class, replaced in tests. */
    interface Clock {
        long nanoTime();

        /** Waits using the monitor of {@code lock}, which is held by the caller. */
        void await(Object lock, long nanos) throws InterruptedException;

        Clock SYSTEM = new Clock() {
            @Override
            public long nanoTime() {
                return System.nanoTime();
            }

            @Override
            public void await(Object lock, long nanos) throws InterruptedException {
                TimeUnit.NANOSECONDS.timedWait(lock, nanos);
            }
        };
    }

    /**
     * @param peers   the number of other devices met
     * @param problem why nothing could be synchronized, {@code null} if there was
     *                no
     *                problem
     */
    public record Result(Period period, int peers, String problem) {
    }

    /** Work of this device which has to be completed during the windows. */
    public interface BackgroundWork {
        /** Called before the network is started. */
        void windowOpened();

        /** Called at the end of each window. */
        void windowClosed();

        /** Whether the window has to stay open, even if nothing is transferred. */
        boolean isWorking();

        BackgroundWork NONE = new BackgroundWork() {
            @Override
            public void windowOpened() {
                // nothing to do
            }

            @Override
            public void windowClosed() {
                // nothing to do
            }

            @Override
            public boolean isWorking() {
                return false;
            }
        };
    }

    /** A window which is open, or is going to replace the open one. */
    private static final class Window {
        /** {@code null} if the window has to be short. */
        final BooleanSupplier charging;
        /** Guarded by the controller. */
        boolean cancelled;

        Window(BooleanSupplier charging) {
            this.charging = charging;
        }

        boolean isCharging() {
            return charging != null && charging.getAsBoolean();
        }
    }

    private static final long CHECK_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** For passing on the acknowledgments. */
    private static final long GRACE_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Device device;
    private final NetworkAppCtrl networkCtrl;
    private final Clock clock;
    private volatile BackgroundWork work = BackgroundWork.NONE;

    // guarded by this
    private Window open;
    /** Opened as soon as {@link #open} has been closed. */
    private Window next;
    private Period lastPeriod;

    public SyncWindowAppCtrl(Device device, NetworkAppCtrl networkCtrl) {
        this(device, networkCtrl, Clock.SYSTEM);
    }

    SyncWindowAppCtrl(Device device, NetworkAppCtrl networkCtrl, Clock clock) {
        this.device = device;
        this.networkCtrl = networkCtrl;
        this.clock = clock;
    }

    /** Has to be called before the first window. */
    public void setWork(BackgroundWork work) {
        this.work = work;
    }

    /**
     * Opens a window of at most {@link SyncWindowRules#MAX_DURATION}, and blocks until
     * it is over.
     *
     * @param history the previous windows
     * @return {@code null} if a window is open already, or the time per day has been
     *         used up
     */
    public Result runShort(List<Period> history) {
        return run(history, new Window(null));
    }

    /**
     * Opens a window which can be longer while the device is charging, and blocks until
     * it is over. Replaces a window opened by {@link #runShort}.
     *
     * @param history  the previous windows
     * @param charging whether the device is charging at the moment. Is called regularly
     * @return {@code null} if such a window is open already, or the time per day has
     *         been used up
     */
    public Result run(List<Period> history, BooleanSupplier charging) {
        return run(history, new Window(Objects.requireNonNull(charging)));
    }

    private Result run(List<Period> history, Window window) {
        Instant start;
        Duration remaining;
        synchronized (this) {
            if (next != null)
                return null;
            var previous = new ArrayList<>(history);
            if (open != null) {
                if (window.charging == null || open.charging != null)
                    return null;
                if (!replaceOpen(window))
                    return null;
                previous.add(lastPeriod);
            }
            start = Instant.now();
            remaining = SyncWindowRules.remaining(start, previous);
            if (remaining.isZero())
                return null;
            open = window;
        }
        long startNanos = clock.nanoTime();
        Period period;
        Set<PeerId> met = new HashSet<>();
        work.windowOpened();
        networkCtrl.request(this);
        try {
            var current = device.network();
            // when it was running before, peers could be waiting for the next attempt
            if (current != null && current.syncCtrl != null)
                current.syncCtrl.syncNow();
            awaitIdle(window, startNanos, remaining, met);
            var network = device.network();
            if (network != null && !isCancelled(window)) {
                network.maintainLogNow();
                pause(window, GRACE_NANOS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            networkCtrl.release(this);
            work.windowClosed();
            synchronized (this) {
                open = null;
                period = new Period(start, start.plusNanos(clock.nanoTime() - startNanos));
                lastPeriod = period;
                notifyAll();
            }
        }
        return new Result(period, met.size(), networkCtrl.problem());
    }

    /**
     * Ends the open window and waits until it is closed. The caller holds the lock.
     *
     * @return false if the new window has been cancelled in the meantime
     */
    private boolean replaceOpen(Window window) {
        next = window;
        open.cancelled = true;
        notifyAll();
        try {
            while (open != null)
                wait();
            return !window.cancelled;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            next = null;
        }
    }

    private void awaitIdle(Window window, long start, Duration remaining, Set<PeerId> met) throws InterruptedException {
        long lastTransfer = start;
        while (!isCancelled(window) && device.blockedBy() == null) {
            long now = clock.nanoTime();
            var network = device.network();
            if (work.isWorking())
                lastTransfer = now;
            if (network != null) {
                met.addAll(network.peers());
                if (network.isTransferring())
                    lastTransfer = now;
            }
            if (!SyncWindowRules.staysOpen(Duration.ofNanos(now - start), Duration.ofNanos(now - lastTransfer),
                    SyncWindowRules.limit(remaining, window.isCharging())))
                return;
            pause(window, CHECK_NANOS);
        }
    }

    private synchronized void pause(Window window, long nanos) throws InterruptedException {
        if (!window.cancelled)
            clock.await(this, nanos);
    }

    private synchronized boolean isCancelled(Window window) {
        return window.cancelled;
    }

    public synchronized boolean isOpen() {
        return open != null;
    }

    /** Ends the open window immediately. Its data is synchronized next time. */
    public synchronized void cancel() {
        if (open != null)
            open.cancelled = true;
        if (next != null)
            next.cancelled = true;
        notifyAll();
    }

    /** Like {@link #cancel}, but only for a window opened by {@link #runShort}. */
    public synchronized void cancelShort() {
        if (open != null && open.charging == null)
            open.cancelled = true;
        notifyAll();
    }
}
