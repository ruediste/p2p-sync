package com.github.ruediste.p2psync.device;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.util.AppThreads;
import com.github.ruediste.p2psync.util.Event;

/**
 * Runs the network of a device only while it is needed. Everything which needs it
 * requests it, and releases it afterwards. The network is started and stopped
 * by
 * a thread of this class, which ends when it is not needed anymore.
 */
public final class NetworkAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(NetworkAppCtrl.class);

    public enum State {
        STOPPED, STARTING, RUNNING, FAILED
    }

    /** Triggered on any thread when {@link #state()} has changed. */
    public final Event<NetworkAppCtrl> changed = new Event<>();

    private final Device device;
    private final Supplier<NetworkConfig> config;
    private final long lingerNanos;

    // guarded by this
    private final Set<Object> requests = new HashSet<>();
    private State state = State.STOPPED;
    /** Why starting failed, {@code null} if it did not. */
    private String problem;
    private boolean restart;
    /** When the last request was released. */
    private long releasedAt;
    /** {@code null} if it is not running. */
    private Thread thread;

    /**
     * @param config used each time the network is started
     * @param linger how long the network keeps running when it is not needed
     *               anymore, so it is not restarted for short interruptions
     */
    public NetworkAppCtrl(Device device, Supplier<NetworkConfig> config, Duration linger) {
        this.device = device;
        this.config = config;
        lingerNanos = linger.toNanos();
        device.closing.addListener(ignored -> releaseAll());
    }

    /**
     * Starts the network if it is not running. Does not wait for it.
     *
     * @param request identifies the request, using {@code equals}
     */
    public synchronized void request(Object request) {
        if (!requests.add(request) || device.isClosed())
            return;
        if (state == State.FAILED)
            restart = true;
        ensureThread();
    }

    /** Stops the network after a moment if nothing else needs it. */
    public synchronized void release(Object request) {
        if (requests.remove(request) && requests.isEmpty()) {
            releasedAt = System.nanoTime();
            notifyAll();
        }
    }

    /** The device stops the network itself when it is closed. */
    private synchronized void releaseAll() {
        requests.clear();
        releasedAt = System.nanoTime() - lingerNanos;
        notifyAll();
    }

    /**
     * Starts the network again if it is needed, for example because the addresses
     * of
     * this device have changed.
     */
    public synchronized void restart() {
        if (requests.isEmpty() && thread == null)
            return;
        restart = true;
        ensureThread();
    }

    private void ensureThread() {
        if (thread == null)
            thread = AppThreads.start("network-control", this::run);
        notifyAll();
    }

    public synchronized State state() {
        return state;
    }

    /** Why the network could not be started, {@code null} if it could. */
    public synchronized String problem() {
        return problem;
    }

    private void run() {
        while (true) {
            boolean start;
            synchronized (this) {
                start = awaitAction();
                restart = false;
            }
            // cannot be done while holding the lock, as it takes a while
            device.stopNetwork();
            if (!start) {
                synchronized (this) {
                    // could have been requested in the meantime
                    if (requests.isEmpty()) {
                        thread = null;
                        set(State.STOPPED, null);
                    } else
                        restart = true;
                }
                if (state() == State.STOPPED) {
                    changed.trigger(this);
                    return;
                }
                continue;
            }
            set(State.STARTING, null);
            changed.trigger(this);
            try {
                device.startNetwork(config.get());
                set(State.RUNNING, null);
            } catch (RuntimeException e) {
                LOG.warn("Could not start the network", e);
                set(State.FAILED, e.getMessage() == null ? e.toString() : e.getMessage());
            }
            changed.trigger(this);
        }
    }

    private synchronized void set(State state, String problem) {
        this.state = state;
        this.problem = problem;
    }

    /** Returns true to (re)start the network, false to stop it. */
    private boolean awaitAction() {
        try {
            while (true) {
                if (requests.isEmpty()) {
                    long remaining = releasedAt + lingerNanos - System.nanoTime();
                    if (remaining <= 0)
                        return false;
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                } else if (restart || state == State.STOPPED)
                    return true;
                else
                    wait();
            }
        } catch (InterruptedException e) {
            return false;
        }
    }
}
