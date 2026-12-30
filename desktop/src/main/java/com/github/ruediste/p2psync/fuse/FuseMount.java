package com.github.ruediste.p2psync.fuse;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.filesystem.VirtualFileSystem;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystemException;

/**
 * A mounted {@link VirtualFileSystem}. Uses {@code libfuse3} by the foreign
 * function API, see {@code doc/shared-folder-storage.md}. The structures are
 * those of Linux on x86-64.
 */
public final class FuseMount implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(FuseMount.class);
    private static final String LIBRARY = "libfuse3.so.3";
    private static final String TYPE = "p2p-sync";
    private static final long STOP_TIMEOUT_MILLIS = 5000;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

    private static final int OPERATION_COUNT = 42;
    private static final int STAT_SIZE = 144;
    private static final int STATVFS_SIZE = 112;
    /** Offset of the handle within {@code fuse_file_info}. */
    private static final int HANDLE_OFFSET = 16;

    private static final int DIRECTORY_MODE = 0040000;
    private static final int FILE_MODE = 0100000;
    private static final int ACCESS_MODE_MASK = 3;
    private static final int O_TRUNC = 01000;
    private static final int RENAME_NOREPLACE = 1;
    private static final long UTIME_NOW = (1L << 30) - 1;
    private static final long UTIME_OMIT = (1L << 30) - 2;

    private final Path path;
    private final VirtualFileSystem fileSystem;
    /** Not closed if a callback could still be running. */
    private final Arena arena = Arena.ofShared();
    private final SymbolLookup library;
    private final MethodHandle directoryFiller = LINKER
            .downcallHandle(FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, JAVA_INT));
    private final MemorySegment fuse;
    private final Thread thread;
    private final int userId;
    private final int groupId;
    private boolean closed;

    // ------------------------------------------------------------------
    // Mounting
    // ------------------------------------------------------------------

    /** Why file systems cannot be mounted on this computer, empty if they can. */
    public static Optional<String> unavailableReason() {
        if (!System.getProperty("os.name").equals("Linux") || !System.getProperty("os.arch").equals("amd64"))
            return Optional.of("Mounting is only supported on Linux with an x86-64 processor");
        if (!Files.isWritable(Path.of("/dev/fuse")))
            return Optional.of("The FUSE device is not available");
        try (var arena = Arena.ofConfined()) {
            SymbolLookup.libraryLookup(LIBRARY, arena);
        } catch (IllegalArgumentException e) {
            return Optional.of("The library " + LIBRARY + " is not installed");
        }
        return Optional.empty();
    }

    /**
     * Mounts a file system.
     *
     * @param path an empty directory. If a previous run ended without unmounting
     *             it,
     *             this is done first.
     * @throws IOException if this is not possible, with a message for the user
     */
    public static FuseMount mount(Path path, VirtualFileSystem fileSystem) throws IOException {
        var reason = unavailableReason();
        if (reason.isPresent())
            throw new IOException(reason.get());
        removeStaleMount(path);
        Files.createDirectories(path);
        try (var children = Files.newDirectoryStream(path)) {
            if (children.iterator().hasNext())
                throw new IOException("The directory " + path + " is not empty");
        }
        if (isMounted(path))
            throw new IOException("Another file system is mounted at " + path);
        return new FuseMount(path, fileSystem);
    }

    private static boolean isMounted(Path path) throws IOException {
        // spaces are escaped as octal number
        String escaped = path.toAbsolutePath().normalize().toString().replace("\\", "\\134").replace(" ", "\\040")
                .replace("\t", "\\011").replace("\n", "\\012");
        return Files.readAllLines(Path.of("/proc/self/mounts"), StandardCharsets.ISO_8859_1).stream()
                .anyMatch(line -> line.split(" ")[1].equals(
                        new String(escaped.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)));
    }

    /**
     * After a crash, the directory remains mounted, but each access fails. A file
     * system which works is not touched, as it belongs to another process.
     */
    private static void removeStaleMount(Path path) throws IOException {
        if (!isMounted(path))
            return;
        try {
            Files.readAttributes(path, BasicFileAttributes.class);
            return;
        } catch (IOException e) {
            LOG.info("Unmounting {}, which has not been unmounted by the previous run", path);
        }
        try {
            var process = new ProcessBuilder("fusermount3", "-u", "-z", path.toString()).redirectErrorStream(true)
                    .start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (process.waitFor() != 0)
                throw new IOException("Could not unmount " + path + ": " + output.strip());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    private FuseMount(Path path, VirtualFileSystem fileSystem) throws IOException {
        this.path = path;
        this.fileSystem = fileSystem;
        library = SymbolLookup.libraryLookup(LIBRARY, arena);
        try {
            userId = (int) systemFunction("getuid").invokeExact();
            groupId = (int) systemFunction("getgid").invokeExact();
            fuse = (MemorySegment) function("fuse_new", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_LONG,
                    ADDRESS)).invokeExact(arguments(), operations(), OPERATION_COUNT * ADDRESS.byteSize(),
                            MemorySegment.NULL);
            if (fuse.address() == 0)
                throw new IOException("Could not initialize FUSE");
            int result = (int) function("fuse_mount", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
                    .invokeExact(fuse, arena.allocateFrom(path.toString()));
            if (result != 0) {
                function("fuse_destroy", FunctionDescriptor.ofVoid(ADDRESS)).invokeExact(fuse);
                throw new IOException("Could not mount " + path);
            }
        } catch (Throwable e) {
            arena.close();
            throw rethrow(e);
        }
        thread = Thread.ofPlatform().daemon().name("fuse").start(this::run);
        LOG.info("Mounted {}", path);
    }

    private static IOException rethrow(Throwable e) {
        return switch (e) {
            case IOException io -> io;
            case RuntimeException runtime -> throw runtime;
            case java.lang.Error error -> throw error;
            default -> new IOException(e);
        };
    }

    private static MethodHandle systemFunction(String name) {
        return LINKER.downcallHandle(LINKER.defaultLookup().find(name).orElseThrow(),
                FunctionDescriptor.of(JAVA_INT));
    }

    private MethodHandle function(String name, FunctionDescriptor descriptor) {
        return LINKER.downcallHandle(library.find(name)
                .orElseThrow(() -> new IllegalStateException("The installed version of libfuse has no " + name)),
                descriptor);
    }

    /** The {@code fuse_args} structure. */
    private MemorySegment arguments() {
        // auto_cache: discards cached content if a file has changed when opening it.
        var arguments = List.of(TYPE, "-o",
                "default_permissions,auto_cache,fsname=" + TYPE + ",subtype=" + TYPE);
        var values = arena.allocate(ADDRESS, arguments.size() + 1);
        for (int i = 0; i < arguments.size(); i++)
            values.setAtIndex(ADDRESS, i, arena.allocateFrom(arguments.get(i)));
        var result = arena.allocate(24, 8);
        result.set(JAVA_INT, 0, arguments.size());
        result.set(ADDRESS, 8, values);
        return result;
    }

    /** Processes requests until the file system is unmounted. */
    private void run() {
        try {
            // passed by pointer. Created by a function in newer versions only
            var create = library.find("fuse_loop_cfg_create");
            MemorySegment config;
            if (create.isPresent())
                config = (MemorySegment) LINKER.downcallHandle(create.get(), FunctionDescriptor.of(ADDRESS))
                        .invokeExact();
            else {
                config = arena.allocate(8, 4);
                config.set(JAVA_INT, 4, 10); // max_idle_threads
            }
            int result = (int) function("fuse_loop_mt", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
                    .invokeExact(fuse, config);
            if (create.isPresent())
                function("fuse_loop_cfg_destroy", FunctionDescriptor.ofVoid(ADDRESS)).invokeExact(config);
            LOG.debug("FUSE loop ended: {}", result);
        } catch (Throwable e) {
            LOG.error("FUSE failed", e);
        }
    }

    public Path path() {
        return path;
    }

    /** Whether requests are processed, thus nobody else has unmounted it. */
    public boolean isRunning() {
        return thread.isAlive();
    }

    /**
     * Tells the operating system to discard the cached content of a file. Must not
     * be called while holding a lock needed by the file system.
     */
    public synchronized void invalidate(String file) {
        if (closed || !isRunning())
            return;
        try (var local = Arena.ofConfined()) {
            // fails if nothing is cached
            int _ = (int) function("fuse_invalidate_path", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS))
                    .invokeExact(fuse, local.allocateFrom(file));
        } catch (Throwable e) {
            LOG.warn("Could not discard the cached content", e);
        }
    }

    /**
     * Unmounts the file system. Applications which have files open cannot access
     * them anymore.
     */
    @Override
    public synchronized void close() {
        if (closed)
            return;
        closed = true;
        try {
            function("fuse_exit", FunctionDescriptor.ofVoid(ADDRESS)).invokeExact(fuse);
            function("fuse_unmount", FunctionDescriptor.ofVoid(ADDRESS)).invokeExact(fuse);
            thread.join(STOP_TIMEOUT_MILLIS);
            if (thread.isAlive()) {
                LOG.warn("The file system at {} is still in use", path);
                return;
            }
            function("fuse_destroy", FunctionDescriptor.ofVoid(ADDRESS)).invokeExact(fuse);
            arena.close();
            LOG.info("Unmounted {}", path);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable e) {
            LOG.warn("Could not unmount {}", path, e);
        }
    }

    // ------------------------------------------------------------------
    // Callbacks
    // ------------------------------------------------------------------

    /** The {@code fuse_operations} structure. The others are not supported. */
    private MemorySegment operations() throws ReflectiveOperationException {
        var result = arena.allocate(ADDRESS, OPERATION_COUNT);
        var pathOnly = List.<MemoryLayout>of(ADDRESS);
        var pathAndInfo = List.<MemoryLayout>of(ADDRESS, ADDRESS);
        set(result, 0, "getattr", List.of(ADDRESS, ADDRESS, ADDRESS));
        set(result, 2, "mknod", List.of(ADDRESS, JAVA_INT, JAVA_LONG));
        set(result, 3, "mkdir", List.of(ADDRESS, JAVA_INT));
        set(result, 4, "unlink", pathOnly);
        set(result, 5, "rmdir", pathOnly);
        set(result, 6, "link", pathAndInfo); // symbolic link
        set(result, 7, "rename", List.of(ADDRESS, ADDRESS, JAVA_INT));
        set(result, 8, "link", pathAndInfo);
        set(result, 9, "chmod", List.of(ADDRESS, JAVA_INT, ADDRESS));
        set(result, 10, "chown", List.of(ADDRESS, JAVA_INT, JAVA_INT, ADDRESS));
        set(result, 11, "truncate", List.of(ADDRESS, JAVA_LONG, ADDRESS));
        set(result, 12, "open", pathAndInfo);
        set(result, 13, "read", List.of(ADDRESS, ADDRESS, JAVA_LONG, JAVA_LONG, ADDRESS));
        set(result, 14, "write", List.of(ADDRESS, ADDRESS, JAVA_LONG, JAVA_LONG, ADDRESS));
        set(result, 15, "statfs", pathAndInfo);
        set(result, 16, "flush", pathAndInfo);
        set(result, 17, "release", pathAndInfo);
        set(result, 18, "fsync", List.of(ADDRESS, JAVA_INT, ADDRESS));
        set(result, 24, "readdir", List.of(ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_INT));
        result.setAtIndex(ADDRESS, 27, LINKER.upcallStub(LOOKUP.bind(this, "init",
                MethodType.methodType(MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS), arena));
        set(result, 30, "create", List.of(ADDRESS, JAVA_INT, ADDRESS));
        set(result, 32, "utimens", List.of(ADDRESS, ADDRESS, ADDRESS));
        return result;
    }

    private void set(MemorySegment operations, int index, String name, List<MemoryLayout> parameters)
            throws ReflectiveOperationException {
        var descriptor = FunctionDescriptor.of(JAVA_INT, parameters.toArray(MemoryLayout[]::new));
        MethodHandle handler = LOOKUP.bind(this, name, descriptor.toMethodType());
        // an exception leaving a callback would terminate the whole process
        var guarded = MethodHandles.catchException(handler, Throwable.class,
                LOOKUP.findStatic(FuseMount.class, "errorCode", MethodType.methodType(int.class, Throwable.class)));
        operations.setAtIndex(ADDRESS, index, LINKER.upcallStub(guarded, descriptor, arena));
    }

    @SuppressWarnings("unused")
    private static int errorCode(Throwable e) {
        if (e instanceof VirtualFileSystemException fuse)
            return -fuse.error.code;
        try {
            LOG.warn("Accessing a file failed", e);
        } catch (Throwable ignored) {
            // for example if there is no memory left
        }
        return -VirtualFileSystemException.Error.IO.code;
    }

    private static String string(MemorySegment pointer) {
        return pointer.reinterpret(Long.MAX_VALUE).getString(0);
    }

    private static long handle(MemorySegment info) {
        return info.reinterpret(HANDLE_OFFSET + Long.BYTES).get(JAVA_LONG, HANDLE_OFFSET);
    }

    private static void setHandle(MemorySegment info, long handle) {
        info.reinterpret(HANDLE_OFFSET + Long.BYTES).set(JAVA_LONG, HANDLE_OFFSET, handle);
    }

    private static boolean isNull(MemorySegment pointer) {
        return pointer.address() == 0;
    }

    /** @param config the {@code fuse_config} structure */
    @SuppressWarnings("unused")
    private MemorySegment init(MemorySegment connection, MemorySegment config) {
        var target = config.reinterpret(68);
        // hard_remove: otherwise, deleting or replacing an open file would rename it
        target.set(JAVA_INT, 60, 1);
        // use_ino: the file system defines the inode numbers
        target.set(JAVA_INT, 64, 1);
        return MemorySegment.NULL;
    }

    @SuppressWarnings("unused")
    private int getattr(MemorySegment file, MemorySegment stat, MemorySegment info) {
        var attributes = isNull(info) ? fileSystem.attributes(string(file)) : fileSystem.attributes(handle(info));
        var target = stat.reinterpret(STAT_SIZE);
        target.fill((byte) 0);
        target.set(JAVA_LONG, 8, attributes.inode());
        target.set(JAVA_LONG, 16, attributes.directory() ? 2 : 1); // links
        target.set(JAVA_INT, 24, (attributes.directory() ? DIRECTORY_MODE : FILE_MODE) | attributes.mode());
        target.set(JAVA_INT, 28, userId);
        target.set(JAVA_INT, 32, groupId);
        target.set(JAVA_LONG, 48, attributes.size());
        target.set(JAVA_LONG, 56, 4096); // preferred block size
        target.set(JAVA_LONG, 64, (attributes.size() + 511) / 512);
        setTime(target, 72, attributes.modificationNanos()); // last access
        setTime(target, 88, attributes.modificationNanos());
        // the time of the last change of the attributes is not known
        setTime(target, 104, Math.max(attributes.creationNanos(), attributes.modificationNanos()));
        return 0;
    }

    private static void setTime(MemorySegment target, long offset, long nanos) {
        target.set(JAVA_LONG, offset, Math.floorDiv(nanos, 1_000_000_000L));
        target.set(JAVA_LONG, offset + 8, Math.floorMod(nanos, 1_000_000_000L));
    }

    @SuppressWarnings("unused")
    private int readdir(MemorySegment directory, MemorySegment buffer, MemorySegment filler, long offset,
            MemorySegment info, int flags) {
        try (var local = Arena.ofConfined()) {
            var stat = local.allocate(STAT_SIZE, 8);
            fileSystem.list(string(directory), offset, (name, inode, isDirectory, nextOffset) -> {
                stat.set(JAVA_LONG, 8, inode);
                stat.set(JAVA_INT, 24, isDirectory ? DIRECTORY_MODE : FILE_MODE);
                try {
                    return (int) directoryFiller.invokeExact(filler, buffer, local.allocateFrom(name), stat, nextOffset,
                            0) == 0;
                } catch (Throwable e) {
                    throw new IllegalStateException(e);
                }
            });
        }
        return 0;
    }

    @SuppressWarnings("unused")
    private int open(MemorySegment file, MemorySegment info) {
        int flags = info.reinterpret(4).get(JAVA_INT, 0);
        setHandle(info, fileSystem.open(string(file), (flags & ACCESS_MODE_MASK) != 0, (flags & O_TRUNC) != 0));
        return 0;
    }

    @SuppressWarnings("unused")
    private int create(MemorySegment file, int mode, MemorySegment info) {
        setHandle(info, fileSystem.create(string(file), mode));
        return 0;
    }

    @SuppressWarnings("unused")
    private int read(MemorySegment file, MemorySegment buffer, long size, long offset, MemorySegment info) {
        byte[] data = fileSystem.read(handle(info), offset, Math.toIntExact(size));
        MemorySegment.copy(data, 0, buffer.reinterpret(size), ValueLayout.JAVA_BYTE, 0, data.length);
        return data.length;
    }

    @SuppressWarnings("unused")
    private int write(MemorySegment file, MemorySegment buffer, long size, long offset, MemorySegment info) {
        fileSystem.write(handle(info), offset, buffer.reinterpret(size).asByteBuffer());
        return Math.toIntExact(size);
    }

    @SuppressWarnings("unused")
    private int truncate(MemorySegment file, long size, MemorySegment info) {
        if (isNull(info))
            fileSystem.truncate(string(file), size);
        else
            fileSystem.truncate(handle(info), size);
        return 0;
    }

    @SuppressWarnings("unused")
    private int flush(MemorySegment file, MemorySegment info) {
        fileSystem.flush(handle(info));
        return 0;
    }

    @SuppressWarnings("unused")
    private int fsync(MemorySegment file, int onlyData, MemorySegment info) {
        fileSystem.flush(handle(info));
        return 0;
    }

    @SuppressWarnings("unused")
    private int release(MemorySegment file, MemorySegment info) {
        fileSystem.release(handle(info));
        return 0;
    }

    @SuppressWarnings("unused")
    private int mkdir(MemorySegment directory, int mode) {
        fileSystem.createDirectory(string(directory));
        return 0;
    }

    @SuppressWarnings("unused")
    private int unlink(MemorySegment file) {
        fileSystem.deleteFile(string(file));
        return 0;
    }

    @SuppressWarnings("unused")
    private int rmdir(MemorySegment directory) {
        fileSystem.deleteDirectory(string(directory));
        return 0;
    }

    @SuppressWarnings("unused")
    private int rename(MemorySegment from, MemorySegment to, int flags) {
        if ((flags & ~RENAME_NOREPLACE) != 0)
            throw new VirtualFileSystemException(VirtualFileSystemException.Error.INVALID);
        fileSystem.rename(string(from), string(to), flags == 0);
        return 0;
    }

    /** Neither hard nor symbolic links are supported. */
    @SuppressWarnings("unused")
    private int link(MemorySegment target, MemorySegment link) {
        throw new VirtualFileSystemException(VirtualFileSystemException.Error.NOT_PERMITTED);
    }

    /** Neither pipes nor devices are supported. */
    @SuppressWarnings("unused")
    private int mknod(MemorySegment file, int mode, long device) {
        throw new VirtualFileSystemException(VirtualFileSystemException.Error.NOT_PERMITTED);
    }

    @SuppressWarnings("unused")
    private int chmod(MemorySegment file, int mode, MemorySegment info) {
        fileSystem.setMode(string(file), mode);
        return 0;
    }

    @SuppressWarnings("unused")
    private int chown(MemorySegment file, int user, int group, MemorySegment info) {
        if (user != -1 && user != userId || group != -1 && group != groupId)
            throw new VirtualFileSystemException(VirtualFileSystemException.Error.NOT_PERMITTED);
        return 0;
    }

    /** @param times those of the last access and of the last modification */
    @SuppressWarnings("unused")
    private int utimens(MemorySegment file, MemorySegment times, MemorySegment info) {
        var now = Instant.now();
        long nanos = now.getEpochSecond() * 1_000_000_000L + now.getNano();
        if (!isNull(times)) {
            var values = times.reinterpret(32);
            long nanosOfSecond = values.get(JAVA_LONG, 24);
            if (nanosOfSecond == UTIME_OMIT)
                return 0;
            if (nanosOfSecond != UTIME_NOW)
                nanos = values.get(JAVA_LONG, 16) * 1_000_000_000L + nanosOfSecond;
        }
        fileSystem.setModificationTime(string(file), nanos);
        return 0;
    }

    @SuppressWarnings("unused")
    private int statfs(MemorySegment file, MemorySegment stat) {
        var space = fileSystem.space();
        var target = stat.reinterpret(STATVFS_SIZE);
        target.fill((byte) 0);
        long blockSize = 4096;
        target.set(JAVA_LONG, 0, blockSize);
        target.set(JAVA_LONG, 8, blockSize);
        target.set(JAVA_LONG, 16, space.totalBytes() / blockSize);
        target.set(JAVA_LONG, 24, space.freeBytes() / blockSize);
        target.set(JAVA_LONG, 32, space.freeBytes() / blockSize);
        target.set(JAVA_LONG, 80, 255); // maximum length of a name
        return 0;
    }
}
