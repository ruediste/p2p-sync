package com.github.ruediste.p2psync.folder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.github.ruediste.p2psync.identity.FullGuid;

/**
 * The path of the directory shown by an app, within a shared folder. The app
 * keeps it while showing the directory: another device can delete the directory at
 * any time, and its parents cannot be looked up afterwards.
 *
 * @param parts the directories from the top to the shown one, without the root
 *              directory
 */
public record DirectoryPath(List<Part> parts) {
    public static final DirectoryPath ROOT = new DirectoryPath(List.of());

    public record Part(FullGuid id, String name) {
    }

    public DirectoryPath {
        parts = List.copyOf(parts);
    }

    /** The current path of an existing directory. */
    private static DirectoryPath of(SharedFolderStore files, SharedFolderEntry directory) {
        var parts = new ArrayList<Part>();
        for (var current = directory; !current.id().equals(SharedFolderStore.ROOT); current = files
                .get(current.parent()))
            parts.add(new Part(current.id(), current.name()));
        Collections.reverse(parts);
        return new DirectoryPath(parts);
    }

    public boolean isRoot() {
        return parts.isEmpty();
    }

    public FullGuid directory() {
        return isRoot() ? SharedFolderStore.ROOT : parts.get(parts.size() - 1).id();
    }

    /** The name of the directory, empty for the root directory. */
    public String name() {
        return isRoot() ? "" : parts.get(parts.size() - 1).name();
    }

    /** Only the first parts of the path, 0 for the root directory. */
    public DirectoryPath first(int count) {
        return new DirectoryPath(parts.subList(0, count));
    }

    /** The root directory has no parent, so it is returned itself. */
    public DirectoryPath parent() {
        return isRoot() ? this : first(parts.size() - 1);
    }

    /** @param directory an entry of this directory */
    public DirectoryPath child(SharedFolderEntry directory) {
        var result = new ArrayList<>(parts);
        result.add(new Part(directory.id(), directory.name()));
        return new DirectoryPath(result);
    }

    /**
     * The current path of the directory, which could have been moved or renamed. If
     * it was deleted, the one of the nearest parent which still exists.
     */
    public DirectoryPath existing(SharedFolderStore files) {
        for (int i = parts.size() - 1; i >= 0; i--) {
            var directory = files.get(parts.get(i).id());
            if (directory != null)
                return of(files, directory);
        }
        return ROOT;
    }
}
