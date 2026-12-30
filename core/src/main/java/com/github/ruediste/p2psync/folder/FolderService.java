package com.github.ruediste.p2psync.folder;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.MessageBox;
import com.github.ruediste.p2psync.message.MessageKey;
import com.github.ruediste.p2psync.message.SendResult;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.sync.Participant;

/**
 * Manages the shared folders of the users, and which of them are downloaded to
 * this node, see {@code doc/shared-folder-storage.md}. Also exchanges files
 * with
 * the file system. The methods must not be called while holding the node lock.
 */
public final class FolderService {
    private static final int CHUNK_SIZE = 1024 * 1024;

    private final Node node;
    private final FileChange.MemoryLimit memoryLimit = new FileChange.MemoryLimit(64 * 1024 * 1024);

    public FolderService(Node node) {
        this.node = node;
    }

    // ------------------------------------------------------------------
    // Folders of a user
    // ------------------------------------------------------------------

    /** All folders of a user, also those which are not downloaded. */
    public List<FolderInfo> list(UserId user) {
        return node.read(() -> {
            var userUnit = node.findUserSyncUnit(user);
            return userUnit == null ? List.of()
                    : userUnit.folders.list().stream().map(folder -> info(user, folder)).toList();
        });
    }

    private FolderInfo info(UserId user, FolderListStore.Folder folder) {
        var unit = (SharedFolderSyncUnit) node.findAnyUnit(folder.id());
        var state = state(user, unit);
        boolean available = state == FolderInfo.State.AVAILABLE;
        return new FolderInfo(folder.id(), folder.label(), state, isSelected(folder.id()),
                available && unit.hasOtherParticipants(), available ? unit.members.role(user) : null,
                available && unit.canWrite(user), available ? unit.members.users().size() : 0);
    }

    /** @param unit {@code null} if the folder is not on this node */
    private static FolderInfo.State state(UserId user, SharedFolderSyncUnit unit) {
        if (unit == null)
            return FolderInfo.State.NOT_DOWNLOADED;
        if (unit.isJoining())
            return FolderInfo.State.JOINING;
        if (unit.hasLeft())
            return FolderInfo.State.LEAVING;
        if (unit.isAccessRestored() && unit.needsReplacementConfirmation())
            return FolderInfo.State.REPLACEABLE;
        return unit.isExcluded() || unit.members.role(user) == null ? FolderInfo.State.EXCLUDED
                : FolderInfo.State.AVAILABLE;
    }

    /**
     * Creates a folder. It is always available on this node.
     *
     * @throws IllegalArgumentException if the label is not valid
     */
    public FullGuid create(UserId user, String label) {
        checkLabel(label);
        return node.modify(() -> {
            var list = node.userSyncUnit(user).folders;
            var unit = node.createFolder(user);
            list.set(unit.id, label);
            if (node.folderSettings().getOnlySelected())
                setSelected(unit.id, true);
            return unit.id;
        });
    }

    private static void checkLabel(String label) {
        if (!FolderListStore.isValidLabel(label))
            throw new IllegalArgumentException("The name must not be empty, too long, or contain a slash");
    }

    /**
     * Changes the label a user sees.
     *
     * @throws IllegalArgumentException if the label is not valid
     */
    public void setLabel(UserId user, FullGuid folder, String label) {
        checkLabel(label);
        node.modify(() -> {
            var list = node.userSyncUnit(user).folders;
            if (list.get(folder) != null)
                list.set(folder, label);
        });
    }

    /**
     * Removes a folder from the list of a user. All nodes on which no other user
     * has the folder remove the files. The user is not a member afterwards.
     *
     * @throws IllegalArgumentException if the user is the only manager, and there
     *                                  are other members
     */
    public void remove(UserId user, FullGuid folder) {
        node.modify(() -> {
            var unit = node.findFolder(folder);
            if (unit != null && unit.canManage(user) && unit.members.users().size() > 1
                    && !unit.members.canRemove(user, user))
                throw new IllegalArgumentException("Make another member manager first, or remove the other members");
            node.userSyncUnit(user).folders.remove(folder);
        });
    }

    // ------------------------------------------------------------------
    // Members
    // ------------------------------------------------------------------

    /**
     * The members of a folder, the user first. Empty if it is not available on this
     * node or the
     * user is not a member.
     */
    public List<FolderMember> members(UserId user, FullGuid folder) {
        return node.read(() -> {
            var unit = node.findFolder(folder);
            if (unit == null || unit.isExcluded() || unit.members.role(user) == null)
                return List.of();
            var nodes = unit.participants();
            return unit.members.users().stream()
                    .sorted(Comparator.comparing((UserId member) -> !member.equals(user))
                            .thenComparing(Comparator.naturalOrder()))
                    .map(member -> new FolderMember(member, unit.members.role(member),
                            nodes.stream().filter(other -> other.users().contains(member) && !other.removing())
                                    .map(Participant::name).toList()))
                    .toList();
        });
    }

    /** Whether a user may change the members of a folder. */
    public boolean canManage(UserId user, FullGuid folder) {
        return node.read(() -> node.findFolder(folder) != null && node.findFolder(folder).canManage(user));
    }

    /**
     * Makes another user a member, and sends a message with the invitation. An
     * existing member is only sent the message.
     *
     * @throws IllegalArgumentException if the user may not do this
     */
    public void invite(UserId user, FullGuid folder, UserId invited, FolderRole role, String text) {
        var invite = node.modify(() -> {
            var unit = requireFolder(folder);
            var label = node.userSyncUnit(user).folders.get(folder).label();
            if (!unit.canManage(user))
                throw new IllegalArgumentException("Only a manager can invite others");
            if (unit.members.role(invited) == null)
                unit.setMember(user, invited, role);
            // the sender is always contained
            var members = Stream.concat(Stream.of(user), unit.members.users().stream()
                    .filter(member -> !member.equals(user) && !member.equals(invited)).sorted())
                    .limit(FolderInvite.MAX_MEMBERS).collect(Collectors.toSet());
            return new FolderInvite(folder, label, unit.members.role(invited), members);
        });
        var draft = node.drafts.create(user, invited, text);
        node.drafts.addInvite(user, draft, invite);
        if (!(node.messages.sendDraft(user, draft) instanceof SendResult.Sent))
            throw new IllegalStateException("The invitation could not be sent");
    }

    /** Whether the folder is in the list of the user, and still accessible. */
    public boolean isAccepted(UserId user, FolderInvite invite) {
        return list(user).stream().anyMatch(folder -> folder.id().equals(invite.folder())
                && folder.state() != FolderInfo.State.EXCLUDED && folder.state() != FolderInfo.State.REPLACEABLE);
    }

    /**
     * Whether this node has been removed from a folder, and has a copy with changes
     * nobody has received. The copy is only replaced after calling
     * {@link #replaceCopy}.
     */
    public boolean needsReplacementConfirmation(FullGuid folder) {
        return node.read(() -> {
            var unit = node.findFolder(folder);
            return unit != null && unit.needsReplacementConfirmation();
        });
    }

    /**
     * Agrees to replace the copy of a removed node as soon as the user is a member.
     * The changes nobody has received are lost.
     */
    public void replaceCopy(FullGuid folder) {
        node.modify(() -> {
            var unit = node.findFolder(folder);
            if (unit != null)
                unit.confirmReplacement();
        });
        node.foldersChanged.trigger(node);
    }

    /**
     * Adds the folder to the list of the user, and downloads it to this node. See
     * {@link #needsReplacementConfirmation}, which should be checked before.
     */
    public void accept(UserId user, FolderInvite invite) {
        node.modify(() -> {
            var list = node.userSyncUnit(user).folders;
            var existing = list.get(invite.folder());
            list.set(invite.folder(), existing == null ? invite.safeLabel() : existing.label(), invite.members());
            if (node.folderSettings().getOnlySelected())
                setSelected(invite.folder(), true);
        });
        // if this node has been excluded, it joins again when it contacts the others
        node.foldersChanged.trigger(node);
    }

    /** @throws IllegalArgumentException if the user may not do this */
    public void setRole(UserId user, FullGuid folder, UserId member, FolderRole role) {
        node.modify(() -> {
            var unit = requireFolder(folder);
            if (unit.members.role(member) == null)
                throw new IllegalArgumentException("Not a member anymore");
            unit.setMember(user, member, role);
        });
    }

    /**
     * Removes another member. The nodes of the member keep the files, but do not
     * get any further changes.
     *
     * @throws IllegalArgumentException if the user may not do this
     */
    public void removeMember(UserId user, FullGuid folder, UserId member) {
        node.modify(() -> {
            var unit = requireFolder(folder);
            if (unit.members.role(member) != null)
                unit.removeMember(user, member);
        });
    }

    // ------------------------------------------------------------------
    // Selection
    // ------------------------------------------------------------------

    /** Whether all folders are downloaded, or only the selected ones. */
    public boolean isOnlySelected() {
        return node.read(() -> node.folderSettings().getOnlySelected());
    }

    /**
     * Sets whether all folders are downloaded, or only the selected ones. If this
     * changes from all to the selected ones, those available on this node are
     * selected.
     */
    public void setOnlySelected(boolean onlySelected) {
        node.modify(() -> {
            var settings = node.folderSettings();
            if (settings.getOnlySelected() == onlySelected)
                return;
            var changed = settings.toBuilder().setOnlySelected(onlySelected).clearSelected();
            if (onlySelected)
                node.allFolders().filter(unit -> !unit.hasLeft())
                        .forEach(unit -> changed.addSelected(unit.id.toProto()));
            node.setFolderSettings(changed.build());
        });
    }

    /**
     * Selects a folder to be downloaded or not. The files of a folder which is
     * deselected are removed once another node has received the last changes. They
     * are lost if there is none, see {@link FolderInfo#otherNodes()}.
     *
     * @throws IllegalStateException if all folders are downloaded
     */
    public void select(FullGuid folder, boolean selected) {
        node.modify(() -> {
            if (!node.folderSettings().getOnlySelected())
                throw new IllegalStateException("All folders are downloaded");
            setSelected(folder, selected);
            var unit = node.findFolder(folder);
            // leaving would not have an effect
            if (!selected && unit != null && !unit.hasOtherParticipants())
                node.removeFolderUnit(folder);
        });
    }

    private void setSelected(FullGuid folder, boolean selected) {
        var settings = node.folderSettings();
        var ids = new ArrayList<>(settings.getSelectedList());
        if (ids.contains(folder.toProto()) == selected)
            return;
        if (selected)
            ids.add(folder.toProto());
        else
            ids.remove(folder.toProto());
        node.setFolderSettings(settings.toBuilder().clearSelected().addAllSelected(ids).build());
    }

    private boolean isSelected(FullGuid folder) {
        var settings = node.folderSettings();
        return !settings.getOnlySelected() || settings.getSelectedList().contains(folder.toProto());
    }

    // ------------------------------------------------------------------
    // Joining and leaving
    // ------------------------------------------------------------------

    /**
     * Whether removing a user from this node affects other nodes, so they have to
     * be
     * told. See {@link #startRemovingUser}.
     */
    public boolean hasOtherNodes(UserId user) {
        return node.read(() -> {
            var unit = node.findUserSyncUnit(user);
            return unit != null && (unit.hasOtherParticipants() || foldersOnlyOf(user)
                    .anyMatch(folder -> !folder.isJoining() && folder.hasOtherParticipants()));
        });
    }

    /** The folders on this node no other user takes part in. */
    private Stream<SharedFolderSyncUnit> foldersOnlyOf(UserId user) {
        return node.allFolders().filter(unit -> node.folderLocalUsers(unit.id).equals(Set.of(user)));
    }

    /**
     * Whether files are lost if a user is removed from this node, as no other node
     * has them.
     */
    public boolean hasOnlyCopy(UserId user) {
        return node.read(() -> foldersOnlyOf(user)
                .anyMatch(folder -> !folder.isJoining() && !folder.hasOtherParticipants()));
    }

    /**
     * Removes a user from this node, once the folders no other user takes part in,
     * and then the data of the user, have been passed on to another node.
     */
    public void startRemovingUser(UserId user) {
        node.modify(() -> node.markUserRemoving(user, !node.findAnyUserSyncUnit(user).hasOtherParticipants()));
    }

    /**
     * Joins the folders to be downloaded, and leaves the others. Called whenever
     * something has changed.
     */
    public void update() {
        if (node.blockedBy() != null || node.isClosed() || !node.read(() -> applyDownloads(false)))
            return;
        node.modify(() -> applyDownloads(true));
        node.foldersChanged.trigger(node);
    }

    /**
     * @param change whether to make the changes, or only to check whether there are
     *               any
     */
    private boolean applyDownloads(boolean change) {
        boolean changes = false;
        var wanted = new HashSet<FullGuid>();
        boolean complete = true;
        for (var user : node.localUsers()) {
            if (user.config().getRemoving())
                continue;
            var unit = node.findUserSyncUnit(user.id());
            if (unit == null)
                complete = false; // its folders are not known yet
            else
                unit.folders.list().stream().map(FolderListStore.Folder::id).filter(this::isSelected)
                        .forEach(wanted::add);
        }
        for (FullGuid id : wanted) {
            // if it is still being left, it is joined again afterwards
            if (node.findAnyUnit(id) != null)
                continue;
            changes = true;
            if (change)
                node.joinFolder(id);
        }
        for (FullGuid id : wanted) {
            if (node.findFolder(id) != null)
                changes |= updateUsers(node.findFolder(id), change);
        }
        if (complete)
            for (var unit : node.allFolders().filter(unit -> !wanted.contains(unit.id)).toList())
                changes |= leave(unit, change);
        for (var user : node.localUsers()) {
            if (user.config().getRemoving())
                changes |= removeUser(user.id(), user.config().getOnlyCopy(), change);
        }
        return changes;
    }

    /**
     * Updates which users of this node take part in a folder, while there is at
     * least one.
     */
    private boolean updateUsers(SharedFolderSyncUnit unit, boolean change) {
        if (!unit.canRecord())
            return false;
        var users = unit.participantUsers(unit.participantId);
        var localUsers = node.folderLocalUsers(unit.id).stream()
                .filter(user -> unit.members.role(user) != null).collect(Collectors.toSet());
        boolean changes = false;
        for (var user : localUsers) {
            if (users.contains(user) || isRemoving(user))
                continue;
            changes = true;
            if (change)
                unit.addParticipantUser(user);
        }
        // only somebody who is not a member anymore still has the folder in the list
        if (localUsers.isEmpty())
            return leave(unit, change);
        if (!users.stream().anyMatch(localUsers::contains))
            return changes; // continues once the operations above have been recorded
        for (var user : users) {
            if (localUsers.contains(user))
                continue;
            if (unit.userKey(user) != null && node.findUserSyncUnit(user) == null)
                continue; // the folders of the user are not known yet
            changes = true;
            if (!change)
                continue;
            // the user has either removed the folder, or has been removed from this node
            if (unit.userKey(user) != null && unit.canRemoveMember(user, user))
                unit.removeMember(user, user);
            else
                unit.removeParticipantUser(user);
        }
        return changes;
    }

    /** Ends the membership of the users who have removed the folder. */
    private static void removeMembers(SharedFolderSyncUnit unit) {
        for (var user : unit.participantUsers(unit.participantId)) {
            if (unit.userKey(user) != null && unit.canRemoveMember(user, user))
                unit.removeMember(user, user);
        }
    }

    private boolean leave(SharedFolderSyncUnit unit, boolean change) {
        var localUsers = node.folderLocalUsers(unit.id).stream()
                .filter(user -> unit.isJoining() || unit.members.role(user) != null).collect(Collectors.toSet());
        // Removed from all lists, so the other nodes remove it as well. They would wait
        // for each other
        boolean deleted = localUsers.isEmpty()
                && unit.members.users().stream().allMatch(user -> unit.userKey(user) != null);
        if (unit.isJoining() || unit.isExcluded() || deleted) {
            if (change)
                node.removeFolderUnit(unit.id);
        } else if (!unit.canRecord())
            return false; // has left, or has been removed and joins again
        else if (unit.hasOtherParticipants()) {
            if (change) {
                if (localUsers.isEmpty())
                    removeMembers(unit);
                if (!unit.hasLeft())
                    unit.leave();
            }
        } else if (localUsers.stream().allMatch(this::isRemoving)) {
            if (change)
                node.removeFolderUnit(unit.id);
        } else if (change)
            // the other nodes have left concurrently, this is the only copy
            setSelected(unit.id, true);
        return true;
    }

    private boolean isRemoving(UserId user) {
        return node.localUsers().stream()
                .anyMatch(local -> local.config().getRemoving() && local.id().equals(user));
    }

    /**
     * Continues removing a user, see {@link #startRemovingUser}.
     *
     * @param onlyCopy whether the data has to be removed although no other node has
     *                 it
     */
    private boolean removeUser(UserId user, boolean onlyCopy, boolean change) {
        var unit = node.findAnyUserSyncUnit(user);
        if (unit != null && !unit.isJoining() && unit.hasOtherParticipants()) {
            // the key is needed until the folders have been passed on
            if (unit.hasLeft() || foldersOnlyOf(user).findAny().isPresent())
                return false;
            if (change)
                unit.leave();
            return true;
        }
        if (unit != null && !unit.isJoining() && !onlyCopy) {
            // the other nodes have left concurrently, this is the only one remaining
            if (change)
                node.cancelUserRemoving(user);
            return true;
        }
        if (foldersOnlyOf(user).findAny().isPresent())
            return false;
        if (change)
            node.removeUserData(user);
        return true;
    }

    // ------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------

    /** Starts collecting changes of the content of a file. */
    public FileChange newChange(FullGuid folder) {
        return new FileChange(node, folder, memoryLimit);
    }

    /**
     * Copies a file, or a directory with everything in it, into a folder. Symbolic
     * links are skipped. Blocks until this has been completed.
     *
     * @return the id of the file or directory
     * @throws UncheckedIOException   if the file cannot be read
     * @throws NoSuchElementException if the directory does not exist
     */
    public FullGuid importFile(UserId user, FullGuid folder, FullGuid directory, Path path) {
        String name = path.getFileName().toString();
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                var id = node.modify(() -> requireFolder(folder).files.createDirectory(user, directory, name));
                try (var children = Files.newDirectoryStream(path)) {
                    for (Path child : children) {
                        if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                                || Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS))
                            importFile(user, folder, id, child);
                    }
                }
                return id;
            }
            try (InputStream in = Files.newInputStream(path)) {
                return importFile(user, folder, directory, name, Files.isExecutable(path),
                        Files.getLastModifiedTime(path).to(TimeUnit.NANOSECONDS), in);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path + ": " + e.getMessage(), e);
        }
    }

    /**
     * Creates a file with the data of a stream.
     *
     * @throws NoSuchElementException if the directory does not exist
     */
    public FullGuid importFile(UserId user, FullGuid folder, FullGuid directory, String name, boolean executable,
            long modificationNanos, InputStream in) throws IOException {
        var change = newChange(folder);
        try {
            long offset = 0;
            for (byte[] data = in.readNBytes(CHUNK_SIZE); data.length > 0; data = in.readNBytes(CHUNK_SIZE)) {
                change.write(offset, data);
                offset += data.length;
            }
            return change.recordNew(user, directory, name, executable, modificationNanos);
        } finally {
            if (node.blockedBy() == null)
                change.discard();
        }
    }

    /**
     * Writes the content of a file to a stream, which is not closed.
     *
     * @throws NoSuchElementException if the file does not exist anymore
     */
    public void writeFile(FullGuid folder, FullGuid id, OutputStream out) throws IOException {
        long offset = 0;
        while (true) {
            long current = offset;
            byte[] data = node.read(() -> requireFolder(folder).files.read(id, current, CHUNK_SIZE));
            if (data.length == 0)
                return;
            out.write(data);
            offset += data.length;
        }
    }

    /**
     * Copies a file, or a directory with everything in it, to the file system.
     * Existing files are overwritten.
     *
     * @throws UncheckedIOException   if it cannot be written
     * @throws NoSuchElementException if the file does not exist anymore
     */
    public void exportFile(FullGuid folder, FullGuid id, Path path) {
        var entry = node.read(() -> requireFolder(folder).files.require(id));
        try {
            if (entry.directory()) {
                Files.createDirectories(path);
                long last = -1;
                while (true) {
                    long after = last;
                    var children = node.read(() -> requireFolder(folder).files.list(id, after, 100));
                    if (children.isEmpty())
                        return;
                    for (var child : children)
                        exportFile(folder, child.id(), path.resolve(child.name()));
                    last = children.get(children.size() - 1).index();
                }
            }
            try (OutputStream out = Files.newOutputStream(path)) {
                writeFile(folder, id, out);
            }
            Files.setLastModifiedTime(path, FileTime.from(entry.modificationNanos(), TimeUnit.NANOSECONDS));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + path + ": " + e.getMessage(), e);
        }
    }

    /**
     * Saves an attachment of a message as file in a folder. The data is shared with
     * the message, not copied.
     *
     * @throws NoSuchElementException if the message or the directory does not exist
     */
    public FullGuid saveAttachment(UserId user, MessageBox box, MessageKey message, FileAttachment attachment,
            FullGuid folder, FullGuid directory) {
        return node.modify(() -> {
            var unit = requireFolder(folder);
            var messages = node.userSyncUnit(user).messages;
            String name = attachment.safeName();
            unit.files.checkCanCreate(user, directory, name);
            if (messages.contentLength(box, message, attachment.part()) != attachment.content().length())
                throw new IllegalArgumentException("The attachment does not match the message");
            Long pending = null;
            if (attachment.size() > 0) {
                pending = unit.nextPendingKey();
                unit.copyToPending(pending, messages, box, message, attachment.part());
            }
            return unit.files.createFile(user, directory, name, false, null, pending,
                    pending == null ? null : attachment.content());
        });
    }

    private SharedFolderSyncUnit requireFolder(FullGuid folder) {
        var unit = node.findFolder(folder);
        if (unit == null)
            throw new NoSuchElementException("The folder is not available on this node");
        return unit;
    }
}
