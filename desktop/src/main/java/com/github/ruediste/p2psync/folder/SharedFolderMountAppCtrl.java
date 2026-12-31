package com.github.ruediste.p2psync.folder;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.fuse.FuseMount;
import com.github.ruediste.p2psync.photo.PhotoFileSystem;

/**
 * Mounts the shared folders and the photos of this device as a file system, if
 * configured, see {@link SharedFolderFileSystem} and {@link PhotoFileSystem}. The state is protected by the lock of this object,
 * which must not be requested while holding the device lock.
 */
public final class SharedFolderMountAppCtrl {
    private static final Logger LOG = LoggerFactory.getLogger(SharedFolderMountAppCtrl.class);
    private static final Duration IDLE = Duration.ofSeconds(1);

    private final Device device;
    /** Whether open files could have been changed by others. */
    private final AtomicBoolean changed = new AtomicBoolean();
    private Consumer<Device> changedListener;

    private SharedFolderFileSystem fileSystem;
    /** {@code null} if not mounted. */
    private FuseMount mount;
    /** Why mounting failed, {@code null} if it did not. */
    private String problem;
    /** Ends the thread. It must not be interrupted while accessing the storage. */
    private CountDownLatch unmounted;

    /** Unmounts the folders when the device is closed. */
    public SharedFolderMountAppCtrl(Device device) {
        this.device = device;
        device.closing.addListener(ignored -> stop());
    }

    /**
     * Mounts the folders if this is configured. A failure is available in
     * {@link #problem()}.
     */
    public synchronized void start() {
        update();
    }

    /** Has to be called before the device is closed. */
    public synchronized void stop() {
        unmount();
    }

    /** The configured directory, empty if the folders are not mounted. */
    public Optional<Path> configuredPath() {
        String path = device.read(() -> device.folderSettings().getMountPath());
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
        device.modify(() -> device.setFolderSettings(device.folderSettings().toBuilder()
                .setMountPath(path == null ? "" : path.toAbsolutePath().normalize().toString()).build()));
        unmount();
        update();
    }

    private void update() {
        problem = null;
        var path = configuredPath();
        if (path.isEmpty() || mount != null)
            return;
        fileSystem = new SharedFolderFileSystem(device, Set.of(PhotoFileSystem.DIRECTORY));
        var photos = new PhotoFileSystem(device, fileSystem);
        try {
            mount = FuseMount.mount(path.get(), photos);
        } catch (IOException | RuntimeException e) {
            LOG.warn("Could not mount the folders at {}", path.get(), e);
            problem = e.getMessage() == null ? e.toString() : e.getMessage();
            return;
        }
        changedListener = ignored -> {
            changed.set(true);
            photos.invalidate();
        };
        device.changed.addListener(changedListener);
        unmounted = new CountDownLatch(1);
        var signal = unmounted;
        var mounted = mount;
        var mountedFileSystem = fileSystem;
        Thread.ofVirtual().name("folder-mount").start(() -> run(signal, mounted, mountedFileSystem));
    }

    private void unmount() {
        if (mount == null)
            return;
        device.changed.removeListener(changedListener);
        unmounted.countDown();
        var closing = mount;
        mount = null;
        if (device.blockedBy() == null)
            fileSystem.recordAll();
        closing.close();
    }

    /** Regularly looks after the open files. */
    private void run(CountDownLatch signal, FuseMount mount, SharedFolderFileSystem fileSystem) {
        try {
            while (!signal.await(IDLE.toMillis(), TimeUnit.MILLISECONDS)) {
                try {
                    fileSystem.storeIdle(IDLE);
                    if (changed.getAndSet(false))
                        fileSystem.changedOpenFiles().forEach(mount::invalidate);
                } catch (RuntimeException e) {
                    if (device.isClosed() || device.blockedBy() != null)
                        return;
                    LOG.warn("Updating the open files failed", e);
                }
            }
        } catch (InterruptedException e) {
            // never interrupted
        }
    }
}
