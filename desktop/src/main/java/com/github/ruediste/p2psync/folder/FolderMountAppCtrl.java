package com.github.ruediste.p2psync.folder;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.fuse.FuseMount;
import com.github.ruediste.p2psync.node.Node;

/**
 * Mounts the shared folders of this node as a file system, if configured, see
 * {@link FolderFileSystem}. The state is protected by the lock of this object,
 * which must not be requested while holding the node lock.
 */
public final class FolderMountAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(FolderMountAppCtrl.class);
    private static final Duration IDLE = Duration.ofSeconds(1);

    private final Node node;
    /** Whether open files could have been changed by others. */
    private final AtomicBoolean changed = new AtomicBoolean();
    private final Consumer<Node> changedListener = ignored -> changed.set(true);

    private FolderFileSystem fileSystem;
    /** {@code null} if not mounted. */
    private FuseMount mount;
    /** Why mounting failed, {@code null} if it did not. */
    private String problem;
    /** Ends the thread. It must not be interrupted while accessing the storage. */
    private CountDownLatch unmounted;

    /** Unmounts the folders when the node is closed. */
    public FolderMountAppCtrl(Node node) {
        this.node = node;
        node.closing.addListener(ignored -> stop());
    }

    /**
     * Mounts the folders if this is configured. A failure is available in
     * {@link #problem()}.
     */
    public synchronized void start() {
        update();
    }

    /** Has to be called before the node is closed. */
    public synchronized void stop() {
        unmount();
    }

    /** The configured directory, empty if the folders are not mounted. */
    public Optional<Path> configuredPath() {
        String path = node.read(() -> node.folderSettings().getMountPath());
        return path.isEmpty() ? Optional.empty() : Optional.of(Path.of(path));
    }

    /** Where the folders are mounted at the moment. */
    public synchronized Optional<Path> mountedPath() {
        return mount == null || !mount.isRunning() ? Optional.empty() : Optional.of(mount.path());
    }

    public synchronized Optional<String> problem() {
        return Optional.ofNullable(problem);
    }

    /**
     * Changes the directory, which is used immediately and when the application is
     * started again.
     *
     * @param path {@code null} to not mount the folders
     */
    public synchronized void configure(Path path) {
        node.modify(() -> node.setFolderSettings(node.folderSettings().toBuilder()
                .setMountPath(path == null ? "" : path.toAbsolutePath().normalize().toString()).build()));
        unmount();
        update();
    }

    private void update() {
        problem = null;
        var path = configuredPath();
        if (path.isEmpty() || mount != null)
            return;
        fileSystem = new FolderFileSystem(node);
        try {
            mount = FuseMount.mount(path.get(), fileSystem);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not mount the folders at {}", path.get(), e);
            problem = e.getMessage() == null ? e.toString() : e.getMessage();
            return;
        }
        node.changed.addListener(changedListener);
        unmounted = new CountDownLatch(1);
        var signal = unmounted;
        var mounted = mount;
        var mountedFileSystem = fileSystem;
        Thread.ofVirtual().name("folder-mount").start(() -> run(signal, mounted, mountedFileSystem));
    }

    private void unmount() {
        if (mount == null)
            return;
        node.changed.removeListener(changedListener);
        unmounted.countDown();
        var closing = mount;
        mount = null;
        if (node.blockedBy() == null)
            fileSystem.recordAll();
        closing.close();
    }

    /** Regularly looks after the open files. */
    private void run(CountDownLatch signal, FuseMount mount, FolderFileSystem fileSystem) {
        try {
            while (!signal.await(IDLE.toMillis(), TimeUnit.MILLISECONDS)) {
                try {
                    fileSystem.storeIdle(IDLE);
                    if (changed.getAndSet(false))
                        fileSystem.changedOpenFiles().forEach(mount::invalidate);
                } catch (RuntimeException e) {
                    if (node.isClosed() || node.blockedBy() != null)
                        return;
                    LOG.warn("Updating the open files failed", e);
                }
            }
        } catch (InterruptedException e) {
            // never interrupted
        }
    }
}
