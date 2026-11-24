package com.github.ruediste.p2psync.syncunit.sharedfolder;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.syncunit.GuidMapper;
import com.github.ruediste.p2psync.syncunit.SyncUnit;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitContentOperation;
import com.github.ruediste.p2psync.syncunit.SyncUnitHost;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;
import com.github.ruediste.p2psync.syncunit.UnitRootStore;

/**
 * A folder of files shared between the members of the unit. The content
 * operations (set or delete a file, create or delete a directory) are applied
 * to a {@link com.github.ruediste.p2psync.storage.FileTree} of the unit in the
 * node data file; the files are never held in memory, only read on request.
 */
public final class SharedFolderUnit extends SyncUnit {
    public record FileInfo(String path, long size) {
    }

    /** The result of looking up a path in the folder. */
    public record Stat(boolean directory, long size) {
    }

    /** A file or directory below the root of the folder. */
    public record Entry(String path, boolean directory, long size) {
    }

    /** Created on first use, it translates the entity IDs of the file tree. */
    private GuidMapper guidMapper;
    /** The next short node ID of the mapper, as long as it does not exist yet. */
    private long nextNodeId;

    public SharedFolderUnit(SyncUnitHost host, SyncUnitId id, UserId creator) {
        super(host, id, SyncUnitAuthorization.Type.SHARED_FOLDER, creator);
    }

    @Override
    protected SyncUnit newInstance(SyncUnitHost target) {
        return new SharedFolderUnit(target, id, creator);
    }

    @Override
    protected SyncUnitAuthorization.Action contentAction(SyncUnitContentOperation.Kind kind) {
        return switch (kind) {
            case SHARED_FILE_SET, SHARED_FILE_DELETE, SHARED_DIRECTORY_CREATE, SHARED_DIRECTORY_DELETE ->
                SyncUnitAuthorization.Action.MODIFY;
            default -> null;
        };
    }

    @Override
    protected void applyContent(SyncUnitContentOperation operation) {
        var storage = host.dataStorage();
        var roots = host.unitRoots();
        switch (operation.kind()) {
            case SHARED_FILE_SET ->
                SharedFolderPersistence.putFile(storage, roots, mapper(), id, operation.key(), operation.payload());
            case SHARED_FILE_DELETE ->
                SharedFolderPersistence.deleteFile(storage, roots, mapper(), id, operation.key());
            case SHARED_DIRECTORY_CREATE ->
                SharedFolderPersistence.createDirectory(storage, roots, mapper(), id, operation.key());
            case SHARED_DIRECTORY_DELETE ->
                SharedFolderPersistence.deleteDirectory(storage, roots, mapper(), id, operation.key());
            default -> throw new IllegalStateException("Not a shared-folder content operation");
        }
    }

    @Override
    protected long nextNodeId() {
        return guidMapper != null ? guidMapper.nextNodeId() : nextNodeId;
    }

    @Override
    protected void restoreNextNodeId(long nextNodeId) {
        this.nextNodeId = nextNodeId;
    }

    @Override
    public void registerRoots() {
        super.registerRoots();
        if (guidMapper != null)
            guidMapper.flush();
    }

    @Override
    public void dispose() {
        super.dispose();
        host.unitRoots().put(id, UnitRootStore.FILE_TREE, 0);
        host.unitRoots().put(id, UnitRootStore.GUID_FORWARD, 0);
        host.unitRoots().put(id, UnitRootStore.GUID_REVERSE, 0);
    }

    private GuidMapper mapper() {
        if (guidMapper == null)
            guidMapper = new GuidMapper(host.dataStorage(), host.unitRoots(), id, nextNodeId);
        return guidMapper;
    }

    // ---- changing the folder ----

    public void putFile(UserId authorId, String path, byte[] content) {
        recordContent(authorId, SyncUnitContentOperation.Kind.SHARED_FILE_SET, validateKey(path), content);
    }

    public void deleteFile(UserId authorId, String path) {
        recordContent(authorId, SyncUnitContentOperation.Kind.SHARED_FILE_DELETE, validateKey(path), new byte[0]);
    }

    public void createDirectory(UserId authorId, String path) {
        recordContent(authorId, SyncUnitContentOperation.Kind.SHARED_DIRECTORY_CREATE, validateKey(path),
                new byte[0]);
    }

    public void deleteDirectory(UserId authorId, String path) {
        recordContent(authorId, SyncUnitContentOperation.Kind.SHARED_DIRECTORY_DELETE, validateKey(path),
                new byte[0]);
    }

    // ---- reading the folder ----

    /** The content of a file, or null if there is no such file. */
    public byte[] readFile(UserId readerId, String path) {
        synchronized (host.lock()) {
            requireAccess(readerId, SyncUnitAuthorization.Action.VIEW);
            return SharedFolderPersistence.readFile(host.dataStorage(), host.unitRoots(), mapper(), id,
                    validateKey(path));
        }
    }

    /** Calls the consumer with the path and size of every file; the node lock is held meanwhile. */
    public void forEachFile(UserId readerId, BiConsumer<String, Long> consumer) {
        synchronized (host.lock()) {
            requireAccess(readerId, SyncUnitAuthorization.Action.VIEW);
            SharedFolderPersistence.forEachFile(host.dataStorage(), host.unitRoots(), mapper(), id, consumer);
        }
    }

    /** All files, sorted by path. */
    public List<FileInfo> listFiles(UserId readerId) {
        var result = new ArrayList<FileInfo>();
        forEachFile(readerId, (path, size) -> result.add(new FileInfo(path, size)));
        result.sort(Comparator.comparing(FileInfo::path));
        return List.copyOf(result);
    }

    /** The file or directory at the path, or null if there is none. */
    public Stat stat(UserId readerId, String path) {
        synchronized (host.lock()) {
            requireAccess(readerId, SyncUnitAuthorization.Action.VIEW);
            return SharedFolderPersistence.stat(host.dataStorage(), host.unitRoots(), mapper(), id,
                    validateKey(path));
        }
    }

    /**
     * The direct children of a directory ({@code ""} is the root), or null if
     * there is no such directory.
     */
    public List<Entry> listDirectory(UserId readerId, String path) {
        synchronized (host.lock()) {
            requireAccess(readerId, SyncUnitAuthorization.Action.VIEW);
            var entries = SharedFolderPersistence.listDirectory(host.dataStorage(), host.unitRoots(), mapper(), id,
                    path);
            return entries == null ? null : List.copyOf(entries);
        }
    }

    /** Calls the consumer with every file and directory; the node lock is held meanwhile. */
    public void forEachEntry(UserId readerId, Consumer<Entry> consumer) {
        synchronized (host.lock()) {
            requireAccess(readerId, SyncUnitAuthorization.Action.VIEW);
            SharedFolderPersistence.forEachEntry(host.dataStorage(), host.unitRoots(), mapper(), id, consumer);
        }
    }

    /** All files and directories, sorted by path. */
    public List<Entry> listEntries(UserId readerId) {
        var result = new ArrayList<Entry>();
        forEachEntry(readerId, result::add);
        result.sort(Comparator.comparing(Entry::path));
        return List.copyOf(result);
    }
}
