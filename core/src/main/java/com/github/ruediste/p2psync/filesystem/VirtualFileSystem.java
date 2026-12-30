package com.github.ruediste.p2psync.filesystem;

import java.nio.ByteBuffer;

/**
 * A file system which can be made available to other applications. Called by
 * several threads. Paths are absolute, {@code /} is the root directory. All
 * methods can
 * throw a {@link VirtualFileSystemException}, any other exception is reported
 * as I/O error.
 *
 * <p>
 * Permissions are checked by the operating system, according to the
 * {@link Attributes}.
 */
public interface VirtualFileSystem {
    /**
     * @param inode identifies the file or directory. Must remain the same while
     *              mounted.
     * @param mode  the permissions, such as {@code 0644}
     * @param times nanoseconds since 1970-01-01
     */
    record Attributes(long inode, boolean directory, int mode, long size, long creationNanos,
            long modificationNanos) {
    }

    /** Receives the entries of a directory. */
    interface DirectoryFiller {
        /**
         * @param nextOffset passed to
         *                   {@link VirtualFileSystem#list(String, long, DirectoryFiller)}
         *                   to continue after this entry, greater than 0
         * @return false if there is no space left, so the entry has not been added
         */
        boolean add(String name, long inode, boolean directory, long nextOffset);
    }

    /** @param totalBytes the size of the disk */
    record Space(long totalBytes, long freeBytes) {
    }

    Attributes attributes(String path);

    /** The attributes of a file opened by {@link #open}. */
    Attributes attributes(long handle);

    /**
     * Lists the entries of a directory until there are no more, or the filler is
     * full.
     *
     * @param offset 0 to start with the first entry
     */
    void list(String path, long offset, DirectoryFiller filler);

    /**
     * Opens a file.
     *
     * @param truncate whether to remove the content
     * @return a handle, which is passed to {@link #release}
     */
    long open(String path, boolean write, boolean truncate);

    /** Creates a file and opens it for writing. */
    long create(String path, int mode);

    /** Returns less than requested only at the end of the file. */
    byte[] read(long handle, long offset, int length);

    /** @param data only valid during the call */
    void write(long handle, long offset, ByteBuffer data);

    void truncate(String path, long size);

    void truncate(long handle, long size);

    /**
     * Saves the changes. Called for {@code fsync}, and each time an application
     * closes a file. This can happen several times for a handle.
     */
    void flush(long handle);

    /** The handle is not used anymore. Errors are not reported. */
    void release(long handle);

    void createDirectory(String path);

    /** The file can be open. Its handles cannot be used anymore then. */
    void deleteFile(String path);

    void deleteDirectory(String path);

    /**
     * Moves a file or directory. The files can be open.
     *
     * @param replace whether an existing file or an empty directory is replaced
     */
    void rename(String from, String to, boolean replace);

    void setMode(String path, int mode);

    void setModificationTime(String path, long nanos);

    Space space();
}
