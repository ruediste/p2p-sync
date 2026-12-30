package com.github.ruediste.p2psync.folder;

import com.github.ruediste.p2psync.identity.FullGuid;

/**
 * A file or directory of a shared folder.
 *
 * @param id                {@link SharedFolderStore#ROOT} for the root directory
 * @param parent            the directory containing it
 * @param name              unique within the directory, see
 *                          {@code doc/shared-folder-storage.md}. Empty for the
 *                          root directory.
 * @param index             the position in the directory, used to list it in
 *                          pages
 * @param size              0 for a directory
 * @param creationNanos     nanoseconds since 1970-01-01
 * @param modificationNanos nanoseconds since 1970-01-01
 */
public record SharedFolderEntry(FullGuid id, FullGuid parent, String name, long index, boolean directory,
        boolean executable, long size, long creationNanos, long modificationNanos) {
}
