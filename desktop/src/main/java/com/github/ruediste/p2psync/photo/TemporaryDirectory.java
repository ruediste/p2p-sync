package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.util.LoggedError;

/**
 * Directories for files which are only needed while the application is running. Only the
 * current user of the computer can access them. If the application crashes, they are
 * deleted when creating the next one.
 */
public final class TemporaryDirectory {
    private static final Logger LOG = LoggerFactory.getLogger(TemporaryDirectory.class);
    private static final String PREFIX = "photo-";

    private TemporaryDirectory() {
    }

    /** In the directory for caches of the user, as the one for temporary files is often in the memory. */
    public static Path defaultParent() {
        String cache = System.getenv("XDG_CACHE_HOME");
        return (cache == null || cache.isBlank() ? Path.of(System.getProperty("user.home"), ".cache") : Path.of(cache))
                .resolve("p2p-sync");
    }

    public static Path create(Path parent) throws IOException {
        Files.createDirectories(parent);
        deleteAbandoned(parent);
        String prefix = PREFIX + ProcessHandle.current().pid() + "-";
        return parent.getFileSystem().supportedFileAttributeViews().contains("posix")
                ? Files.createTempDirectory(parent, prefix, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")))
                : Files.createTempDirectory(parent, prefix);
    }

    private static void deleteAbandoned(Path parent) throws IOException {
        try (var directories = Files.newDirectoryStream(parent, PREFIX + "*")) {
            for (var directory : directories) {
                String[] parts = directory.getFileName().toString().split("-");
                try {
                    if (parts.length == 3 && ProcessHandle.of(Long.parseLong(parts[1])).isEmpty())
                        delete(directory);
                } catch (NumberFormatException e) {
                    // not created by this class
                }
            }
        }
    }

    public static void delete(Path directory) {
        try (var files = Files.walk(directory)) {
            for (var file : files.sorted(Comparator.reverseOrder()).toList())
                Files.deleteIfExists(file);
        } catch (IOException | UncheckedIOException e) {
            LOG.info("Could not delete {}: {}", directory, new LoggedError(e));
        }
    }
}
