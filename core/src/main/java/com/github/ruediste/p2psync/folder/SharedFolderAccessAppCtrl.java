package com.github.ruediste.p2psync.folder;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * Gives other applications access to the files of the folders without mounting
 * them, as on Android. Looks after the files while they are open.
 */
public final class SharedFolderAccessAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(SharedFolderAccessAppCtrl.class);
    private static final Duration IDLE = Duration.ofSeconds(1);

    public final SharedFolderFileSystem files;
    private final Device device;
    /** Guarded by this. {@code null} while no files are open. */
    private Thread thread;

    public SharedFolderAccessAppCtrl(Device device) {
        this.device = device;
        files = new SharedFolderFileSystem(device);
        device.closing.addListener(ignored -> {
            if (device.blockedBy() == null)
                files.recordAll();
        });
    }

    /** Has to be called after opening a file. */
    public synchronized void opened() {
        if (thread == null)
            thread = AppThreads.start("open-files", this::run);
    }

    private void run() {
        while (true) {
            synchronized (this) {
                if (!files.hasOpenFiles() || device.isClosed() || device.blockedBy() != null) {
                    thread = null;
                    return;
                }
            }
            try {
                TimeUnit.NANOSECONDS.sleep(IDLE.toNanos());
                files.storeIdle(IDLE);
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                LOG.warn("Storing the open files failed", e);
            }
        }
    }
}
