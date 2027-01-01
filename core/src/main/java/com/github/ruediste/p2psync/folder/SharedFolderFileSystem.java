package com.github.ruediste.p2psync.folder;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystem;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystemException;
import com.github.ruediste.p2psync.filesystem.VirtualFileSystemException.Error;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.sharing.SharedUnitListStore;
import com.github.ruediste.p2psync.storage.FileTree;
import com.github.ruediste.p2psync.sync.DataPart;

/**
 * Shows the shared folders of all profiles of this device as a file system. The root
 * contains a directory for each profile, with a directory for each folder. Changes
 * are made on behalf of the profile whose directory is used.
 *
 * <p>
 * The content written to a file is collected, and recorded when the file is
 * closed. All others opening the file in the directory of the same profile see it
 * already before. If another device changes a file while it is open, the current
 * content is shown, as if another application had written to it.
 */
public final class SharedFolderFileSystem implements VirtualFileSystem {
    private static final Logger LOG = LoggerFactory.getLogger(SharedFolderFileSystem.class);
    private static final int PAGE_SIZE = 100;
    /** The entries before those of a folder in a listing: . and .. */
    private static final int FIXED_ENTRIES = 2;
    private static final int EXECUTABLE_BIT = 0100;

    private final Device device;
    private final Set<String> reservedNames;
    private final AtomicLong nextHandle = new AtomicLong(1);
    /** The files opened by applications. */
    private final Map<Long, Handle> handles = new ConcurrentHashMap<>();
    /** The same files, each once. Guarded by itself. */
    private final Map<Location, OpenFile> openFiles = new HashMap<>();

    public SharedFolderFileSystem(Device device) {
        this(device, Set.of());
    }

    /** @param reservedNames not used for the folders in the directory of a profile */
    public SharedFolderFileSystem(Device device, Set<String> reservedNames) {
        this.device = device;
        this.reservedNames = reservedNames;
    }

    // ------------------------------------------------------------------
    // Paths
    // ------------------------------------------------------------------

    /** A file or directory in a folder, as seen by a profile. */
    private record Location(ProfileId profile, FullGuid folder, FullGuid id) {
    }

    /** A name in the root directory or in the one of a profile. */
    private record Named<T>(String name, T value) {
    }

    /**
     * What a path refers to.
     *
     * @param profile {@code null} for the root directory
     * @param folder  {@code null} for the root directory and the one of a profile
     * @param entry   {@code null} if there is no folder
     */
    private record Target(ProfileId profile, SharedFolderSyncUnit folder, SharedFolderEntry entry) {
        Location location() {
            return new Location(profile, folder.id, entry.id());
        }
    }

    /** Where something is going to be created. */
    private record NewEntry(ProfileId profile, SharedFolderSyncUnit folder, SharedFolderEntry directory, String name) {
        SharedFolderEntry existing() {
            return folder.files.lookup(directory.id(), name);
        }
    }

    private static VirtualFileSystemException error(VirtualFileSystemException.Error error) {
        return new VirtualFileSystemException(error);
    }

    /** Names which are not unique get a number. */
    private static <T> List<Named<T>> named(List<T> values, Function<T, String> label, Set<String> reserved) {
        var result = new ArrayList<Named<T>>();
        var used = new HashSet<String>(reserved);
        for (T value : values) {
            String base = label.apply(value);
            String name = base;
            for (int number = 2; !used.add(name); number++)
                name = base + " (" + number + ")";
            result.add(new Named<>(name, value));
        }
        return result;
    }

    private static <T> T find(List<Named<T>> values, String name) {
        return values.stream().filter(value -> value.name.equals(name)).map(Named::value).findFirst()
                .orElseThrow(() -> error(Error.NOT_FOUND));
    }

    private List<Named<ProfileId>> profiles() {
        var labels = new LinkedHashMap<ProfileId, String>();
        for (var profile : device.localProfiles()) {
            String label = profile.config().getProfileName().replace('/', '_').replace('\0', '_').strip();
            labels.put(profile.id(), SharedUnitListStore.isValidLabel(label) ? label : "profile");
        }
        return named(List.copyOf(labels.keySet()), labels::get, Set.of());
    }

    /** The profile with this directory. */
    public ProfileId profile(String name) {
        return device.read(() -> find(profiles(), name));
    }

    /** The folders of a profile which are available on this device. */
    private List<Named<SharedFolderSyncUnit>> folders(ProfileId profile) {
        var unit = device.findProfileSyncUnit(profile);
        if (unit == null)
            return List.of();
        var labels = new LinkedHashMap<SharedFolderSyncUnit, String>();
        for (var folder : unit.folders.list()) {
            var folderUnit = device.findFolder(folder.id());
            if (folderUnit != null && folderUnit.canRead(profile))
                labels.put(folderUnit, folder.label());
        }
        return named(List.copyOf(labels.keySet()), labels::get, reservedNames);
    }

    private static List<String> split(String path) {
        return Arrays.stream(path.split("/")).filter(name -> !name.isEmpty()).toList();
    }

    /** Has to be called while holding the device lock. */
    private Target resolve(String path) {
        return resolve(split(path));
    }

    private Target resolve(List<String> names) {
        if (names.isEmpty())
            return new Target(null, null, null);
        ProfileId profile = find(profiles(), names.get(0));
        if (names.size() == 1)
            return new Target(profile, null, null);
        var folder = find(folders(profile), names.get(1));
        var entry = folder.files.get(SharedFolderStore.ROOT);
        for (String name : names.subList(2, names.size())) {
            if (!entry.directory())
                throw error(Error.NOT_A_DIRECTORY);
            entry = folder.files.lookup(entry.id(), name);
            if (entry == null)
                throw error(Error.NOT_FOUND);
        }
        return new Target(profile, folder, entry);
    }

    /** A file or directory which can be changed, thus not the root of a folder. */
    private Target resolveChangeable(String path) {
        var target = resolve(path);
        if (target.folder == null || target.entry.id().equals(SharedFolderStore.ROOT))
            throw error(Error.ACCESS_DENIED);
        checkCanWrite(target.profile, target.folder);
        return target;
    }

    private static void checkCanWrite(ProfileId profile, SharedFolderSyncUnit folder) {
        if (!folder.canWrite(profile))
            throw error(Error.ACCESS_DENIED);
    }

    private NewEntry resolveNew(String path) {
        var names = split(path);
        if (names.isEmpty())
            throw error(Error.EXISTS);
        var parent = resolve(names.subList(0, names.size() - 1));
        if (parent.folder == null)
            throw error(Error.ACCESS_DENIED);
        if (!parent.entry.directory())
            throw error(Error.NOT_A_DIRECTORY);
        checkCanWrite(parent.profile, parent.folder);
        String name = names.get(names.size() - 1);
        if (name.getBytes(StandardCharsets.UTF_8).length > FileTree.MAX_NAME_BYTES)
            throw error(Error.NAME_TOO_LONG);
        if (!FileTree.isValidName(name))
            throw error(Error.INVALID);
        return new NewEntry(parent.profile, parent.folder, parent.entry, name);
    }

    // ------------------------------------------------------------------
    // Attributes and directories
    // ------------------------------------------------------------------

    /** Remains the same while mounted, and when mounting again. */
    private static long inode(ProfileId profile, FullGuid folder, FullGuid entry) {
        var digest = DataPart.newDigest();
        if (profile != null)
            digest.update(profile.bytes());
        for (var id : new FullGuid[] { folder, entry }) {
            if (id != null) {
                digest.update(id.participantId().bytes());
                digest.update(ByteBuffer.allocate(Long.BYTES).putLong(id.counter()).flip());
            }
        }
        // 0 and 1 have a special meaning
        return ByteBuffer.wrap(digest.digest()).getLong() | 2;
    }

    @Override
    public Attributes attributes(String path) {
        return device.read(() -> attributes(resolve(path)));
    }

    private Attributes attributes(Target target) {
        if (target.folder == null)
            return new Attributes(inode(target.profile, null, null), true, 0555, 0, 0, 0);
        var entry = target.entry;
        boolean writable = target.folder.canWrite(target.profile);
        int mode = (writable ? 0644 : 0444)
                | (entry.directory() || entry.executable() ? 0111 : 0);
        long size = entry.size();
        long modification = entry.modificationNanos();
        OpenFile open;
        synchronized (openFiles) {
            open = openFiles.get(target.location());
        }
        if (open != null && !open.change.isEmpty()) {
            size = open.change.size(size);
            modification = open.change.lastChangeNanos();
        }
        return new Attributes(inode(target.profile, target.folder.id, entry.id()), entry.directory(), mode, size,
                entry.creationNanos(), modification);
    }

    /**
     * The attributes of an entry, including changes of open files which have not
     * been recorded yet. Has to be called while holding the device lock.
     */
    public Attributes attributes(ProfileId profile, SharedFolderSyncUnit folder, SharedFolderEntry entry) {
        return attributes(new Target(profile, folder, entry));
    }

    @Override
    public Attributes attributes(long handle) {
        var open = handle(handle);
        return device.read(() -> {
            var location = open.location;
            var folder = device.findFolder(location.folder);
            var entry = folder == null ? null : folder.files.get(location.id);
            if (entry == null)
                throw error(Error.STALE);
            return attributes(new Target(location.profile, folder, entry));
        });
    }

    @Override
    public void list(String path, long offset, DirectoryFiller filler) {
        long inode = attributes(path).inode();
        long parent = attributes(path.substring(0, path.lastIndexOf('/') + 1)).inode();
        if (offset < 1 && !filler.add(".", inode, true, 1) || offset < 2 && !filler.add("..", parent, true, 2))
            return;
        long next = Math.max(offset, FIXED_ENTRIES);
        while (true) {
            long after = next - FIXED_ENTRIES - 1;
            var page = device.read(() -> page(resolve(path), after));
            for (var entry : page) {
                next = entry.value.position + FIXED_ENTRIES + 1;
                if (!filler.add(entry.name, entry.value.inode, entry.value.directory, next))
                    return;
            }
            if (page.isEmpty())
                return;
        }
    }

    private record Listed(long inode, boolean directory, long position) {
    }

    /** @param after the position after which to continue, -1 at the beginning */
    private List<Named<Listed>> page(Target target, long after) {
        var result = new ArrayList<Named<Listed>>();
        if (target.folder != null) {
            if (!target.entry.directory())
                throw error(Error.NOT_A_DIRECTORY);
            for (var entry : target.folder.files.list(target.entry.id(), after, PAGE_SIZE))
                result.add(new Named<>(entry.name(), new Listed(inode(target.profile, target.folder.id, entry.id()),
                        entry.directory(), entry.index())));
            return result;
        }
        if (target.profile != null)
            for (var folder : folders(target.profile))
                result.add(new Named<>(folder.name, new Listed(inode(target.profile, folder.value.id,
                        SharedFolderStore.ROOT), true, result.size())));
        else
            for (var profile : profiles())
                result.add(new Named<>(profile.name, new Listed(inode(profile.value, null, null), true,
                        result.size())));
        return result.subList((int) Math.min(after + 1, result.size()), result.size());
    }

    @Override
    public void createDirectory(String path) {
        device.modify(() -> {
            var target = resolveNew(path);
            if (target.existing() != null)
                throw error(Error.EXISTS);
            target.folder.files.createDirectory(target.profile, target.directory.id(), target.name);
        });
    }

    @Override
    public void deleteDirectory(String path) {
        device.modify(() -> {
            var target = resolveChangeable(path);
            if (!target.entry.directory())
                throw error(Error.NOT_A_DIRECTORY);
            checkEmpty(target.folder, target.entry);
            target.folder.files.delete(target.profile, target.entry.id());
        });
    }

    private static void checkEmpty(SharedFolderSyncUnit folder, SharedFolderEntry directory) {
        if (!folder.files.list(directory.id(), -1, 1).isEmpty())
            throw error(Error.NOT_EMPTY);
    }

    @Override
    public void deleteFile(String path) {
        device.modify(() -> {
            var target = resolveChangeable(path);
            if (target.entry.directory())
                throw error(Error.IS_A_DIRECTORY);
            target.folder.files.delete(target.profile, target.entry.id());
        });
    }

    @Override
    public void rename(String from, String to, boolean replace) {
        // the changes have to be recorded before they are moved to another file
        OpenFile open = findOpen(from);
        if (open != null)
            record(open);
        var replaced = device.modify(() -> {
            var source = resolveChangeable(from);
            var target = resolveNew(to);
            if (!target.folder.id.equals(source.folder.id) || !target.profile.equals(source.profile))
                throw error(Error.OTHER_FILE_SYSTEM); // the application copies the files
            var files = source.folder.files;
            var existing = target.existing();
            if (existing != null && existing.id().equals(source.entry.id()))
                return null;
            if (existing != null && !replace)
                throw error(Error.EXISTS);
            for (var parent = target.directory; !parent.id().equals(SharedFolderStore.ROOT); parent = files
                    .get(parent.parent())) {
                if (parent.id().equals(source.entry.id()))
                    throw error(Error.INVALID);
            }
            if (existing != null && existing.directory()) {
                if (!source.entry.directory())
                    throw error(Error.IS_A_DIRECTORY);
                checkEmpty(source.folder, existing);
                files.delete(source.profile, existing.id());
            } else if (existing != null) {
                if (source.entry.directory())
                    throw error(Error.NOT_A_DIRECTORY);
                files.replace(source.profile, existing.id(), source.entry.id());
                return new Target(source.profile, source.folder, existing).location();
            }
            files.move(source.profile, source.entry.id(), target.directory.id(), target.name);
            return null;
        });
        if (open != null)
            open.path = to;
        if (replaced != null)
            replaceOpen(open, replaced);
    }

    /**
     * The content of a file has been moved to another one.
     *
     * @param open {@code null} if the file is not open
     */
    private void replaceOpen(OpenFile open, Location replaced) {
        OpenFile previous;
        synchronized (openFiles) {
            previous = openFiles.remove(replaced);
            if (previous != null)
                previous.replaced = true;
            if (open != null) {
                openFiles.remove(open.location, open);
                open.location = replaced;
                openFiles.put(replaced, open);
            }
        }
        // the applications still have the previous content open, which is gone
        if (previous != null)
            previous.change.discard();
    }

    @Override
    public void setMode(String path, int mode) {
        boolean executable = (mode & EXECUTABLE_BIT) != 0;
        device.modify(() -> {
            var target = resolveChangeable(path);
            if (!target.entry.directory() && target.entry.executable() != executable)
                target.folder.files.modify(target.profile, target.entry.id(), null, executable);
        });
    }

    @Override
    public void setModificationTime(String path, long nanos) {
        OpenFile open = findOpen(path);
        if (open != null)
            record(open); // would replace the time otherwise
        device.modify(() -> {
            var target = resolveChangeable(path);
            if (target.entry.modificationNanos() != nanos)
                target.folder.files.modify(target.profile, target.entry.id(), nanos, null);
        });
    }

    @Override
    public Space space() {
        var file = device.databaseFile().toFile();
        return new Space(file.getTotalSpace(), file.getUsableSpace());
    }

    // ------------------------------------------------------------------
    // Open files
    // ------------------------------------------------------------------

    /** A file which has been opened at least once by a profile. */
    private static final class OpenFile {
        /** Changes if the file replaces another one. */
        volatile Location location;
        volatile String path;
        /** Whether another file has taken its place. */
        volatile boolean replaced;
        final FileChange change;
        /** The number of handles, guarded by {@link SharedFolderFileSystem#openFiles}. */
        int handles;
        /** The state known to the operating system. */
        volatile long shownModification;

        OpenFile(Location location, String path, FileChange change) {
            this.location = location;
            this.path = path;
            this.change = change;
        }
    }

    private record Handle(OpenFile open, boolean write) {
    }

    private OpenFile handle(long handle) {
        var result = handles.get(handle);
        if (result == null)
            throw error(Error.BAD_HANDLE);
        if (result.open.replaced)
            throw error(Error.STALE);
        return result.open;
    }

    private OpenFile findOpen(String path) {
        var location = device.read(() -> {
            var target = resolve(path);
            return target.folder == null ? null : target.location();
        });
        synchronized (openFiles) {
            return openFiles.get(location);
        }
    }

    private long addHandle(Target target, String path, boolean write) {
        long handle = nextHandle.getAndIncrement();
        synchronized (openFiles) {
            var open = openFiles.computeIfAbsent(target.location(),
                    location -> new OpenFile(location, path, device.folders.newChange(location.folder)));
            open.handles++;
            open.path = path;
            open.shownModification = target.entry.modificationNanos();
            handles.put(handle, new Handle(open, write));
        }
        return handle;
    }

    @Override
    public long open(String path, boolean write, boolean truncate) {
        long handle = device.read(() -> {
            var target = write ? resolveChangeable(path) : resolve(path);
            if (target.folder == null || target.entry.directory())
                throw error(Error.IS_A_DIRECTORY);
            return addHandle(target, path, write);
        });
        if (truncate)
            truncate(handle, 0);
        return handle;
    }

    /**
     * Like {@link #open(String, boolean, boolean)}, identifying the file by its id
     * instead of its path.
     */
    public long open(ProfileId profile, FullGuid folder, FullGuid file, boolean write, boolean truncate) {
        long handle = device.read(() -> {
            var unit = device.findFolder(folder);
            var entry = unit == null || !unit.canRead(profile) ? null : unit.files.get(file);
            if (entry == null)
                throw error(Error.NOT_FOUND);
            if (entry.directory())
                throw error(Error.IS_A_DIRECTORY);
            if (write)
                checkCanWrite(profile, unit);
            return addHandle(new Target(profile, unit, entry), entry.name(), write);
        });
        if (truncate)
            truncate(handle, 0);
        return handle;
    }

    /** Whether applications are using files at the moment. */
    public boolean hasOpenFiles() {
        return !handles.isEmpty();
    }

    @Override
    public long create(String path, int mode) {
        return device.modify(() -> {
            var target = resolveNew(path);
            var files = target.folder.files;
            if (target.existing() != null)
                throw error(Error.EXISTS);
            var id = files.createFile(target.profile, target.directory.id(), target.name, (mode & EXECUTABLE_BIT) != 0,
                    null, null, null);
            return addHandle(new Target(target.profile, target.folder, files.get(id)), path, true);
        });
    }

    @Override
    public byte[] read(long handle, long offset, int length) {
        var open = handle(handle);
        try {
            return open.change.read(open.location.id, offset, length);
        } catch (NoSuchElementException e) {
            throw error(Error.STALE);
        }
    }

    @Override
    public void write(long handle, long offset, ByteBuffer data) {
        var open = handle(handle);
        if (offset > FileTree.MAX_FILE_SIZE - data.remaining())
            throw error(Error.FILE_TOO_LARGE);
        synchronized (open) {
            if (!open.change.canWrite(offset))
                record(open);
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            open.change.write(offset, bytes);
        }
    }

    @Override
    public void truncate(long handle, long size) {
        truncate(handle(handle), size);
    }

    private void truncate(OpenFile open, long size) {
        if (size > FileTree.MAX_FILE_SIZE)
            throw error(Error.FILE_TOO_LARGE);
        synchronized (open) {
            long current = device.read(() -> {
                var folder = device.findFolder(open.location.folder);
                var entry = folder == null ? null : folder.files.get(open.location.id);
                if (entry == null)
                    throw error(Error.STALE);
                return open.change.size(entry.size());
            });
            if (size == current)
                return;
            if (!open.change.truncate(size)) {
                record(open);
                open.change.truncate(size);
            }
        }
    }

    @Override
    public void truncate(String path, long size) {
        long handle = open(path, true, false);
        try {
            truncate(handle, size);
            flush(handle);
        } finally {
            release(handle);
        }
    }

    @Override
    public void flush(long handle) {
        // closing a file after reading it does not affect those writing it
        var current = handles.get(handle);
        if (current != null && current.write)
            record(handle(handle));
    }

    /** Records the changes collected so far. */
    private void record(OpenFile open) {
        synchronized (open) {
            if (open.change.isEmpty())
                return;
            open.shownModification = open.change.lastChangeNanos();
            try {
                open.change.record(open.location.profile, open.location.id);
            } catch (NoSuchElementException e) {
                // Deleted by another device, or the folder has been removed. Deleting wins
                open.change.discard();
                throw error(Error.STALE);
            }
        }
    }

    @Override
    public void release(long handle) {
        var removed = handles.remove(handle);
        if (removed == null)
            return;
        var open = removed.open;
        synchronized (openFiles) {
            if (open.handles > 1) {
                open.handles--;
                return;
            }
        }
        // The file remains open until the changes are recorded, so they are visible all
        // the time. It can be opened again in the meantime.
        try {
            if (!open.replaced)
                record(open); // usually done by flush() before
        } finally {
            boolean last;
            synchronized (openFiles) {
                last = --open.handles == 0;
                if (last)
                    openFiles.remove(open.location, open);
            }
            if (last)
                open.change.discard();
        }
    }

    // ------------------------------------------------------------------
    // Called by the controller
    // ------------------------------------------------------------------

    private List<OpenFile> openFiles() {
        synchronized (openFiles) {
            return List.copyOf(openFiles.values());
        }
    }

    /**
     * Moves the data of files which have not been written for some time from memory
     * to the storage.
     */
    public void storeIdle(Duration idle) {
        long limit = SharedFolderStore.nowNanos() - idle.toNanos();
        for (var open : openFiles()) {
            if (open.change.lastChangeNanos() < limit)
                open.change.store();
        }
    }

    /**
     * The paths of the open files which have been changed by others since the last
     * call, so the operating system can have outdated content.
     */
    List<String> changedOpenFiles() {
        return device.read(() -> {
            var result = new ArrayList<String>();
            for (var open : openFiles()) {
                var folder = device.findFolder(open.location.folder);
                var entry = folder == null ? null : folder.files.get(open.location.id);
                if (entry != null && entry.modificationNanos() != open.shownModification) {
                    open.shownModification = entry.modificationNanos();
                    result.add(open.path);
                }
            }
            return result;
        });
    }

    /** Records all changes. Has to be called before unmounting. */
    public void recordAll() {
        for (var open : openFiles()) {
            try {
                record(open);
            } catch (RuntimeException e) {
                LOG.warn("The changes of {} are lost", open.path, e);
            }
        }
    }
}
