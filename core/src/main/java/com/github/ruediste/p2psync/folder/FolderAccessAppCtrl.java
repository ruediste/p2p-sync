package com.github.ruediste.p2psync.folder;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * Gives other applications access to the files of the folders without mounting
 * them, as on Android. Looks after the files while they are open.
 */
public final class FolderAccessAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(FolderAccessAppCtrl.class);
    private static final Duration IDLE = Duration.ofSeconds(1);

    public final FolderFileSystem files;
    private final Node node;
    /** Guarded by this. {@code null} while no files are open. */
    private Thread thread;

    public FolderAccessAppCtrl(Node node) {
        this.node = node;
        files = new FolderFileSystem(node);
        node.closing.addListener(ignored -> {
            if (node.blockedBy() == null)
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
                if (!files.hasOpenFiles() || node.isClosed() || node.blockedBy() != null) {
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
