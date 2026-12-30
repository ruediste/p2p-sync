package com.github.ruediste.p2psync.device;

import java.util.concurrent.TimeUnit;

import com.github.ruediste.p2psync.util.AppThreads;

/** Ends a transfer which makes no progress for 30 seconds. */
public final class TransferWatchdog implements AutoCloseable {
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    private volatile long lastProgress = System.nanoTime();
    private final Thread thread;

    /**
     * @param timeoutAction has to wake the threads of the transfer, by closing the
     *                      stream or the connection
     */
    public TransferWatchdog(Runnable timeoutAction) {
        thread = AppThreads.start("transfer-timeout", () -> {
            try {
                long remaining;
                while ((remaining = lastProgress + TIMEOUT_NANOS - System.nanoTime()) > 0)
                    TimeUnit.NANOSECONDS.sleep(remaining);
                timeoutAction.run();
            } catch (InterruptedException e) {
                // the transfer has been completed
            }
        });
    }

    public void progress() {
        lastProgress = System.nanoTime();
    }

    @Override
    public void close() {
        thread.interrupt();
    }
}
