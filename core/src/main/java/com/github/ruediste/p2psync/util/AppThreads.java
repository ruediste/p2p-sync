package com.github.ruediste.p2psync.util;

import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Creates the threads of the application. By default, these are platform
 * threads. The desktop registers a {@link Factory} for virtual threads as a
 * service, which are not available on Android.
 */
public final class AppThreads {
    public interface Factory {
        /** Creates a daemon thread without starting it. */
        Thread unstarted(String name, Runnable task);

        /** An executor using as many threads as there are running tasks. */
        ExecutorService newExecutor();

        /** Whether thousands of threads can be used at the same time. */
        boolean lightweight();
    }

    private static final class PlatformThreads implements Factory {
        @Override
        public Thread unstarted(String name, Runnable task) {
            var thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        }

        @Override
        public ExecutorService newExecutor() {
            return Executors.newCachedThreadPool(task -> unstarted("p2p-sync-worker", task));
        }

        @Override
        public boolean lightweight() {
            return false;
        }
    }

    private static final Factory FACTORY = ServiceLoader.load(Factory.class).findFirst()
            .orElseGet(PlatformThreads::new);

    private AppThreads() {
    }

    public static Thread unstarted(String name, Runnable task) {
        return FACTORY.unstarted(name, Objects.requireNonNull(task));
    }

    public static Thread start(String name, Runnable task) {
        var thread = unstarted(name, task);
        thread.start();
        return thread;
    }

    public static ExecutorService newExecutor() {
        return FACTORY.newExecutor();
    }

    /**
     * Limits what other devices can cause.
     *
     * @param lightweight the limit if threads are cheap
     * @param platform    the limit if each thread is one of the operating system
     */
    public static int limit(int lightweight, int platform) {
        return FACTORY.lightweight() ? lightweight : platform;
    }
}
