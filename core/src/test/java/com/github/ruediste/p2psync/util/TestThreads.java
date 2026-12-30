package com.github.ruediste.p2psync.util;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs the tests with virtual threads like the desktop, or with platform
 * threads like Android if the system property {@code p2psync.platformThreads}
 * is set.
 */
public final class TestThreads implements AppThreads.Factory {
    private static final boolean PLATFORM = Boolean.getBoolean("p2psync.platformThreads");

    @Override
    public Thread unstarted(String name, Runnable task) {
        if (PLATFORM)
            return Thread.ofPlatform().daemon().name(name).unstarted(task);
        return Thread.ofVirtual().name(name).unstarted(task);
    }

    @Override
    public ExecutorService newExecutor() {
        if (PLATFORM)
            return Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Override
    public boolean lightweight() {
        return !PLATFORM;
    }
}
