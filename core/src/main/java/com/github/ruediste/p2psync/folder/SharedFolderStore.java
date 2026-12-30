package com.github.ruediste.p2psync.folder;

import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.SharedFolder.FileCreateOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.FileModifyOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.FileMoveOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.FileWriteOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderOperationProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.FileTree;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.sync.ShortParticipantIdMap;
import com.github.ruediste.p2psync.sync.StateCheck;

/**
 * The files in the current state of a {@link SharedFolderSyncUnit}, see
 * {@code doc/shared-folder-storage.md}. The methods changing something record
 * an
 * operation on behalf of a profile, which has to be allowed to write.
 *
 * <p>
 * The changes of other devices can remove or move a file at any time. The methods
 * throw a {@link NoSuchElementException} in this case, before changing
 * anything.
 */
public final class SharedFolderStore {
    /** The root directory. Not used as id by any device. */
    public static final FullGuid ROOT = new FullGuid(ParticipantId.fromBytes(new byte[ParticipantId.LENGTH]), 0);
    private static final int CONTENT_PART = 1;

    /** The slots of a block referencing the files. */
    static final class Slots {
        private final RefSlot files;

        Slots(SlotBlock<?> block) {
            files = block.refSlot(FileTree.CONFIG);
        }
    }

    private final SharedFolderSyncUnit unit;
    private final ShortParticipantIdMap shortParticipantIds;
    private final FileTree files;

    SharedFolderStore(DataStorage storage, SharedFolderSyncUnit unit) {
        this.unit = unit;
        shortParticipantIds = unit.shortParticipantIds;
        files = new FileTree(storage);
    }

    void load(Slots slots) {
        files.setRootOffset(slots.files.blockOffset);
    }

    void save(Slots slots) {
        slots.files.blockOffset = files.getRootOffset();
    }

    /** See {@link SharedFolderSyncUnit#addChecks}. */
    void addChecks(List<StateCheck<?>> checks) {
        checks.add(StateCheck.of(files, key -> {
            var guid = FileTree.guidOf(key);
            // throws an exception if the author is not known
            return guid.equals(FileTree.ROOT) || shortParticipantIds.toFull(guid) != null;
        }));
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /** The file or directory with the given id, {@code null} if it is missing. */
    public SharedFolderEntry get(FullGuid id) {
        var entry = find(id);
        return entry == null ? null : toEntry(entry, files.name(entry));
    }

    /**
     * The entries of a directory in pages, in the order in which they were added.
     *
     * @param afterIndex only return entries after the one with this
     *                   {@link SharedFolderEntry#index()}, -1 to start with the first one
     * @param limit      the maximum number of entries
     * @return empty if the directory does not exist
     */
    public List<SharedFolderEntry> list(FullGuid directory, long afterIndex, int limit) {
        var shortId = findShort(directory);
        return shortId == null ? List.of()
                : files.list(shortId, afterIndex, limit).stream().map(entry -> toEntry(entry.entry(), entry.name()))
                        .toList();
    }

    /** The entry with the given name, {@code null} if there is none. */
    public SharedFolderEntry lookup(FullGuid directory, String name) {
        var shortId = findShort(directory);
        var entry = shortId == null ? null : files.lookup(shortId, name);
        return entry == null ? null : toEntry(entry, name);
    }

    /**
     * Reads at most {@code length} bytes of a file starting at {@code offset}, less
     * at the end of the file.
     */
    public byte[] read(FullGuid file, long offset, int length) {
        return files.read(requireFile(file).guid(), offset, length);
    }

    private SharedFolderEntry toEntry(FileTree.Entry entry, String name) {
        return new SharedFolderEntry(toFull(entry.guid()), toFull(entry.parent()), name, entry.index(),
                entry.directory(), entry.executable(), entry.size(), entry.creationTime(), entry.modificationTime());
    }

    private FullGuid toFull(ShortGuid id) {
        return id.equals(FileTree.ROOT) ? ROOT : shortParticipantIds.toFull(id);
    }

    /** {@code null} if there cannot be anything with this id. */
    private ShortGuid findShort(FullGuid id) {
        return id.equals(ROOT) ? FileTree.ROOT : shortParticipantIds.findShort(id);
    }

    private FileTree.Entry find(FullGuid id) {
        var shortId = findShort(id);
        return shortId == null ? null : files.get(shortId);
    }

    private FileTree.Entry requireEntry(FullGuid id) {
        var entry = find(id);
        if (entry == null)
            throw new NoSuchElementException("The file or directory does not exist anymore");
        return entry;
    }

    /** @throws NoSuchElementException if it does not exist */
    SharedFolderEntry require(FullGuid id) {
        var entry = requireEntry(id);
        return toEntry(entry, files.name(entry));
    }

    private FileTree.Entry requireFile(FullGuid id) {
        var entry = requireEntry(id);
        if (entry.directory())
            throw new IllegalArgumentException("Not a file: " + id);
        return entry;
    }

    // ------------------------------------------------------------------
    // Changes
    // ------------------------------------------------------------------

    /** The current time as used by the operations. */
    static long nowNanos() {
        var now = Instant.now();
        return now.getEpochSecond() * 1_000_000_000L + now.getNano();
    }

    /** Creates an empty directory. Returns its id. */
    public FullGuid createDirectory(ProfileId profile, FullGuid parent, String name) {
        return create(profile, parent, name, true, false, null, null, null);
    }

    /**
     * Creates a file. Returns its id.
     *
     * @param modificationNanos {@code null} for the current time
     * @param pending           contains the content, which is taken over.
     *                          {@code null} for an empty file.
     * @param content           describes the content, {@code null} for an empty
     *                          file
     */
    public FullGuid createFile(ProfileId profile, FullGuid parent, String name, boolean executable,
            Long modificationNanos, Long pending, DataPart content) {
        return create(profile, parent, name, false, executable, modificationNanos, pending, content);
    }

    private FullGuid create(ProfileId profile, FullGuid parent, String name, boolean directory, boolean executable,
            Long modificationNanos, Long pending, DataPart content) {
        checkCanCreate(profile, parent, name);
        var id = unit.nextGuid();
        unit.record(SharedFolderOperations.create(id, parent, name, directory, executable, nowNanos(),
                modificationNanos, content), profile, pending);
        return id;
    }

    /**
     * Changes the content of a file.
     *
     * @param truncateTo the size the file gets before writing the ranges,
     *                   {@code null} to keep it
     * @param ranges     written in order, at most
     *                   {@link SharedFolderOperations#MAX_RANGES}
     * @param pending    contains the data of the ranges one after the other, which
     *                   is taken over. {@code null} if there is none.
     * @param data       describes this data, {@code null} if there is none
     * @param timeNanos  the new modification time
     */
    public void write(ProfileId profile, FullGuid file, Long truncateTo, List<FileRange> ranges, Long pending,
            DataPart data, long timeNanos) {
        checkCanWrite(profile, file);
        unit.record(SharedFolderOperations.write(file, truncateTo, ranges, data, timeNanos), profile, pending);
    }

    /** Changes the attributes which are not {@code null}. */
    public void modify(ProfileId profile, FullGuid id, Long modificationNanos, Boolean executable) {
        checkCanWrite(profile);
        require(id);
        unit.record(SharedFolderOperations.modify(id, modificationNanos, executable), profile, null);
    }

    /**
     * Moves a file or directory to another directory, renames it, or both.
     *
     * @throws IllegalArgumentException if a directory would be moved into itself
     */
    public void move(ProfileId profile, FullGuid id, FullGuid newParent, String newName) {
        checkCanWrite(profile);
        require(id);
        checkCanAdd(newParent, newName);
        for (FullGuid parent = newParent; !parent.equals(ROOT); parent = get(parent).parent()) {
            if (parent.equals(id))
                throw new IllegalArgumentException("A directory cannot be moved into itself");
        }
        unit.record(SharedFolderOperations.move(id, newParent, newName, nowNanos()), profile, null);
    }

    /**
     * Replaces a file by another one, as if it were deleted and the other one were
     * renamed. But the file keeps its id: if several devices do this concurrently,
     * there is a single file afterwards.
     *
     * @param id the file with the new content, which does not exist afterwards
     */
    public void replace(ProfileId profile, FullGuid replaced, FullGuid id) {
        checkCanWrite(profile, id);
        checkCanWrite(profile, replaced);
        if (id.equals(replaced))
            throw new IllegalArgumentException("A file cannot replace itself");
        var entry = require(replaced);
        unit.record(SharedFolderOperations.replace(replaced, entry.parent(), entry.name(), id, nowNanos()), profile,
                null);
    }

    /** Deletes a file, or a directory with everything in it. */
    public void delete(ProfileId profile, FullGuid id) {
        checkCanWrite(profile);
        if (id.equals(ROOT))
            throw new IllegalArgumentException("The root directory cannot be deleted");
        require(id);
        unit.record(SharedFolderOperations.delete(id, nowNanos()), profile, null);
    }

    /** Has to be called before storing the data of a new file. */
    void checkCanCreate(ProfileId profile, FullGuid parent, String name) {
        checkCanWrite(profile);
        checkCanAdd(parent, name);
    }

    /** Has to be called before storing data for a file. */
    void checkCanWrite(ProfileId profile, FullGuid file) {
        checkCanWrite(profile);
        requireFile(file);
    }

    private void checkCanWrite(ProfileId profile) {
        if (!unit.canWrite(profile))
            throw new IllegalStateException("The profile is not allowed to change the folder: " + profile);
    }

    private void checkCanAdd(FullGuid parent, String name) {
        if (!requireEntry(parent).directory())
            throw new IllegalArgumentException("Not a directory: " + parent);
        if (!FileTree.isValidName(name))
            throw new IllegalArgumentException("Invalid name");
    }

    // ------------------------------------------------------------------
    // Operations
    // ------------------------------------------------------------------

    /**
     * See {@link SharedFolderSyncUnit#applyOperation}. An operation on something
     * which has been deleted, or which would move a directory into itself, has no
     * effect.
     *
     * @throws IllegalArgumentException if the operation is malformed. Nothing is
     *                                  changed in this case.
     */
    void apply(TimestampP2P timestamp, ProfileId profile, SharedFolderOperationProto operation) {
        if (!unit.members.canWrite(profile))
            return;
        switch (operation.getOperationCase()) {
            case CREATE -> applyCreate(timestamp, operation.getCreate());
            case WRITE -> applyWrite(timestamp, operation.getWrite());
            case MODIFY -> applyModify(operation.getModify());
            case MOVE -> applyMove(operation.getMove());
            case DELETE -> {
                var id = findShort(FullGuid.fromProto(operation.getDelete().getId()));
                if (id != null)
                    files.delete(id, operation.getDelete().getTimeNanos());
            }
            default -> {
                // unknown: ignore
            }
        }
    }

    private void applyCreate(TimestampP2P timestamp, FileCreateOperationProto create) {
        var fullId = FullGuid.fromProto(create.getId());
        var parent = findShort(SharedFolderOperations.parent(create.hasParentId(), create.getParentId()));
        if (parent == null || fullId.equals(ROOT) || !FileTree.isValidName(create.getName()))
            return;
        var id = shortParticipantIds.toShort(fullId);
        if (files.get(id) != null || !files.create(parent, id, create.getName(), create.getDirectory(),
                create.getExecutable(), create.getTimeNanos()))
            return;
        if (create.hasContent())
            files.copyFrom(unit.operations.log, timestamp, CONTENT_PART, 0, create.getContent().getLength(), id, 0);
        if (create.hasModificationNanos())
            files.setAttributes(id, create.getExecutable(), create.getModificationNanos());
    }

    private void applyWrite(TimestampP2P timestamp, FileWriteOperationProto write) {
        var file = find(FullGuid.fromProto(write.getId()));
        if (file == null || file.directory())
            return;
        if (write.hasTruncateTo())
            files.truncate(file.guid(), write.getTruncateTo());
        // extend the file only once
        long size = files.get(file.guid()).size();
        for (var range : write.getRangesList())
            size = Math.max(size, range.getOffset() + range.getLength());
        files.truncate(file.guid(), size);
        long position = 0;
        for (var range : write.getRangesList()) {
            files.copyFrom(unit.operations.log, timestamp, CONTENT_PART, position, range.getLength(), file.guid(),
                    range.getOffset());
            position += range.getLength();
        }
        files.setAttributes(file.guid(), file.executable(), write.getTimeNanos());
    }

    private void applyModify(FileModifyOperationProto modify) {
        var entry = find(FullGuid.fromProto(modify.getId()));
        if (entry != null)
            files.setAttributes(entry.guid(), modify.hasExecutable() ? modify.getExecutable() : entry.executable(),
                    modify.hasModificationNanos() ? modify.getModificationNanos() : entry.modificationTime());
    }

    private void applyMove(FileMoveOperationProto move) {
        var id = findShort(FullGuid.fromProto(move.getId()));
        var parent = findShort(SharedFolderOperations.parent(move.hasParentId(), move.getParentId()));
        if (move.hasReplacedId()) {
            var replaced = findShort(FullGuid.fromProto(move.getReplacedId()));
            if (id != null && replaced != null && files.replace(replaced, id, move.getTimeNanos()))
                return;
        }
        if (id != null && parent != null && FileTree.isValidName(move.getName()))
            files.move(id, parent, move.getName(), move.getTimeNanos());
    }
}
