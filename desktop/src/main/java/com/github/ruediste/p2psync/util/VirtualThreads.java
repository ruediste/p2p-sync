package com.github.ruediste.p2psync.util;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Uses virtual threads on the desktop, registered as a service. */
public final class VirtualThreads implements AppThreads.Factory {
    @Override
    public Thread unstarted(String name, Runnable task) {
        return Thread.ofVirtual().name(name).unstarted(task);
    }

    @Override
    public ExecutorService newExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }

    @Override
    public boolean lightweight() {
        return true;
    }
}
