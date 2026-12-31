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

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.MessageBox;
import com.github.ruediste.p2psync.message.MessageKey;
import com.github.ruediste.p2psync.message.SendResult;
import com.github.ruediste.p2psync.sync.Participant;

/**
 * Manages the shared folders of the profiles, and which of them are downloaded to
 * this device, see {@code doc/shared-folder-storage.md}. Also exchanges files
 * with
 * the file system. The methods must not be called while holding the device lock.
 */
public final class SharedFolderService {
    private static final int CHUNK_SIZE = 1024 * 1024;

    private final Device device;
    private final FileChange.MemoryLimit memoryLimit = new FileChange.MemoryLimit(64 * 1024 * 1024);

    public SharedFolderService(Device device) {
        this.device = device;
    }

    // ------------------------------------------------------------------
    // Folders of a profile
    // ------------------------------------------------------------------

    /** All folders of a profile, also those which are not downloaded. */
    public List<SharedFolderInfo> list(ProfileId profile) {
        return device.read(() -> {
            var profileUnit = device.findProfileSyncUnit(profile);
            return profileUnit == null ? List.of()
                    : profileUnit.folders.list().stream().map(folder -> info(profile, folder)).toList();
        });
    }

    private SharedFolderInfo info(ProfileId profile, SharedFolderListStore.Folder folder) {
        var unit = (SharedFolderSyncUnit) device.findAnyUnit(folder.id());
        var state = state(profile, unit);
        boolean available = state == SharedFolderInfo.State.AVAILABLE;
        return new SharedFolderInfo(folder.id(), folder.label(), state, isSelected(folder.id()),
                available && unit.hasOtherParticipants(), available ? unit.members.role(profile) : null,
                available && unit.canWrite(profile), available ? unit.members.profiles().size() : 0);
    }

    /** @param unit {@code null} if the folder is not on this device */
    private static SharedFolderInfo.State state(ProfileId profile, SharedFolderSyncUnit unit) {
        if (unit == null)
            return SharedFolderInfo.State.NOT_DOWNLOADED;
        if (unit.isJoining())
            return SharedFolderInfo.State.JOINING;
        if (unit.hasLeft())
            return SharedFolderInfo.State.LEAVING;
        if (unit.isAccessRestored() && unit.needsReplacementConfirmation())
            return SharedFolderInfo.State.REPLACEABLE;
        return unit.isExcluded() || unit.members.role(profile) == null ? SharedFolderInfo.State.EXCLUDED
                : SharedFolderInfo.State.AVAILABLE;
    }

    /**
     * Creates a folder. It is always available on this device.
     *
     * @throws IllegalArgumentException if the label is not valid
     */
    public FullGuid create(ProfileId profile, String label) {
        checkLabel(label);
        return device.modify(() -> {
            var list = device.profileSyncUnit(profile).folders;
            var unit = device.createFolder(profile);
            list.set(unit.id, label);
            if (device.folderSettings().getOnlySelected())
                setSelected(unit.id, true);
            return unit.id;
        });
    }

    private static void checkLabel(String label) {
        if (!SharedFolderListStore.isValidLabel(label))
            throw new IllegalArgumentException("The name must not be empty, too long, or contain a slash");
    }

    /**
     * Changes the label a profile sees.
     *
     * @throws IllegalArgumentException if the label is not valid
     */
    public void setLabel(ProfileId profile, FullGuid folder, String label) {
        checkLabel(label);
        device.modify(() -> {
            var list = device.profileSyncUnit(profile).folders;
            if (list.get(folder) != null)
                list.set(folder, label);
        });
    }

    /**
     * Removes a folder from the list of a profile. All devices on which no other profile
     * has the folder remove the files. The profile is not a member afterwards.
     *
     * @throws IllegalArgumentException if the profile is the only manager, and there
     *                                  are other members
     */
    public void remove(ProfileId profile, FullGuid folder) {
        device.modify(() -> {
            var unit = device.findFolder(folder);
            if (unit != null && unit.canManage(profile) && unit.members.profiles().size() > 1
                    && !unit.members.canRemove(profile, profile))
                throw new IllegalArgumentException("Make another member manager first, or remove the other members");
            device.profileSyncUnit(profile).folders.remove(folder);
        });
    }

    // ------------------------------------------------------------------
    // Members
    // ------------------------------------------------------------------

    /**
     * The members of a folder, the profile first. Empty if it is not available on this
     * device or the
     * profile is not a member.
     */
    public List<SharedFolderMember> members(ProfileId profile, FullGuid folder) {
        return device.read(() -> {
            var unit = device.findFolder(folder);
            if (unit == null || unit.isExcluded() || unit.members.role(profile) == null)
                return List.of();
            var devices = unit.participants();
            return unit.members.profiles().stream()
                    .sorted(Comparator.comparing((ProfileId member) -> !member.equals(profile))
                            .thenComparing(Comparator.naturalOrder()))
                    .map(member -> new SharedFolderMember(member, unit.members.role(member),
                            devices.stream().filter(other -> other.profiles().contains(member) && !other.removing())
                                    .map(Participant::name).toList()))
                    .toList();
        });
    }

    /** Whether a profile may change the members of a folder. */
    public boolean canManage(ProfileId profile, FullGuid folder) {
        return device.read(() -> device.findFolder(folder) != null && device.findFolder(folder).canManage(profile));
    }

    /**
     * Makes another profile a member, and sends a message with the invitation. An
     * existing member is only sent the message.
     *
     * @throws IllegalArgumentException if the profile may not do this
     */
    public void invite(ProfileId profile, FullGuid folder, ProfileId invited, SharedFolderRole role, String text) {
        var invite = device.modify(() -> {
            var unit = requireFolder(folder);
            var label = device.profileSyncUnit(profile).folders.get(folder).label();
            if (!unit.canManage(profile))
                throw new IllegalArgumentException("Only a manager can invite others");
            if (unit.members.role(invited) == null)
                unit.setMember(profile, invited, role);
            // the sender is always contained
            var members = Stream.concat(Stream.of(profile), unit.members.profiles().stream()
                    .filter(member -> !member.equals(profile) && !member.equals(invited)).sorted())
                    .limit(SharedFolderInvite.MAX_MEMBERS).collect(Collectors.toSet());
            return new SharedFolderInvite(folder, label, unit.members.role(invited), members);
        });
        var draft = device.drafts.create(profile, invited, text);
        device.drafts.addInvite(profile, draft, invite);
        if (!(device.messages.sendDraft(profile, draft) instanceof SendResult.Sent))
            throw new IllegalStateException("The invitation could not be sent");
    }

    /** Whether the folder is in the list of the profile, and still accessible. */
    public boolean isAccepted(ProfileId profile, SharedFolderInvite invite) {
        return list(profile).stream().anyMatch(folder -> folder.id().equals(invite.folder())
                && folder.state() != SharedFolderInfo.State.EXCLUDED
                && folder.state() != SharedFolderInfo.State.REPLACEABLE);
    }

    /**
     * Whether this device has been removed from a folder, and has a copy with changes
     * nobody has received. The copy is only replaced after calling
     * {@link #replaceCopy}.
     */
    public boolean needsReplacementConfirmation(FullGuid folder) {
        return device.read(() -> {
            var unit = device.findFolder(folder);
            return unit != null && unit.needsReplacementConfirmation();
        });
    }

    /**
     * Agrees to replace the copy of a removed device as soon as the profile is a member.
     * The changes nobody has received are lost.
     */
    public void replaceCopy(FullGuid folder) {
        device.modify(() -> {
            var unit = device.findFolder(folder);
            if (unit != null)
                unit.confirmReplacement();
        });
        device.foldersChanged.trigger(device);
    }

    /**
     * Adds the folder to the list of the profile, and downloads it to this device. See
     * {@link #needsReplacementConfirmation}, which should be checked before.
     */
    public void accept(ProfileId profile, SharedFolderInvite invite) {
        device.modify(() -> {
            var list = device.profileSyncUnit(profile).folders;
            var existing = list.get(invite.folder());
            list.set(invite.folder(), existing == null ? invite.safeLabel() : existing.label(), invite.members());
            if (device.folderSettings().getOnlySelected())
                setSelected(invite.folder(), true);
        });
        // if this device has been excluded, it joins again when it contacts the others
        device.foldersChanged.trigger(device);
    }

    /** @throws IllegalArgumentException if the profile may not do this */
    public void setRole(ProfileId profile, FullGuid folder, ProfileId member, SharedFolderRole role) {
        device.modify(() -> {
            var unit = requireFolder(folder);
            if (unit.members.role(member) == null)
                throw new IllegalArgumentException("Not a member anymore");
            unit.setMember(profile, member, role);
        });
    }

    /**
     * Removes another member. The devices of the member keep the files, but do not
     * get any further changes.
     *
     * @throws IllegalArgumentException if the profile may not do this
     */
    public void removeMember(ProfileId profile, FullGuid folder, ProfileId member) {
        device.modify(() -> {
            var unit = requireFolder(folder);
            if (unit.members.role(member) != null)
                unit.removeMember(profile, member);
        });
    }

    // ------------------------------------------------------------------
    // Selection
    // ------------------------------------------------------------------

    /** Whether all folders are downloaded, or only the selected ones. */
    public boolean isOnlySelected() {
        return device.read(() -> device.folderSettings().getOnlySelected());
    }

    /**
     * Sets whether all folders are downloaded, or only the selected ones. If this
     * changes from all to the selected ones, those available on this device are
     * selected.
     */
    public void setOnlySelected(boolean onlySelected) {
        device.modify(() -> {
            var settings = device.folderSettings();
            if (settings.getOnlySelected() == onlySelected)
                return;
            var changed = settings.toBuilder().setOnlySelected(onlySelected).clearSelected();
            if (onlySelected)
                device.allFolders().filter(unit -> !unit.hasLeft())
                        .forEach(unit -> changed.addSelected(unit.id.toProto()));
            device.setFolderSettings(changed.build());
        });
    }

    /**
     * Selects a folder to be downloaded or not. The files of a folder which is
     * deselected are removed once another device has received the last changes. They
     * are lost if there is none, see {@link SharedFolderInfo#otherDevices()}.
     *
     * @throws IllegalStateException if all folders are downloaded
     */
    public void select(FullGuid folder, boolean selected) {
        device.modify(() -> {
            if (!device.folderSettings().getOnlySelected())
                throw new IllegalStateException("All folders are downloaded");
            setSelected(folder, selected);
            var unit = device.findFolder(folder);
            // leaving would not have an effect
            if (!selected && unit != null && !unit.hasOtherParticipants())
                device.removeUnitData(folder);
        });
    }

    private void setSelected(FullGuid folder, boolean selected) {
        var settings = device.folderSettings();
        var ids = new ArrayList<>(settings.getSelectedList());
        if (ids.contains(folder.toProto()) == selected)
            return;
        if (selected)
            ids.add(folder.toProto());
        else
            ids.remove(folder.toProto());
        device.setFolderSettings(settings.toBuilder().clearSelected().addAllSelected(ids).build());
    }

    private boolean isSelected(FullGuid folder) {
        var settings = device.folderSettings();
        return !settings.getOnlySelected() || settings.getSelectedList().contains(folder.toProto());
    }

    // ------------------------------------------------------------------
    // Joining and leaving
    // ------------------------------------------------------------------

    /**
     * What is lost if a profile is removed from this device, and whether other devices
     * have to be told.
     */
    public ProfileRemoval removal(ProfileId profile) {
        return device.read(() -> {
            var unit = device.findProfileSyncUnit(profile);
            var folders = foldersOnlyOf(profile).filter(folder -> !folder.isJoining()).toList();
            // the devices of other people have the folders, but not the profile
            var copies = unit == null ? ProfileRemoval.Copies.UNKNOWN
                    : unit.hasOtherParticipants() ? ProfileRemoval.Copies.OTHER_DEVICES : ProfileRemoval.Copies.NONE;
            return new ProfileRemoval(copies,
                    unit != null && (unit.hasOtherParticipants()
                            || folders.stream().anyMatch(SharedFolderSyncUnit::hasOtherParticipants)),
                    folders.stream().anyMatch(folder -> !folder.hasOtherParticipants()));
        });
    }

    /** The folders on this device no other profile takes part in. */
    private Stream<SharedFolderSyncUnit> foldersOnlyOf(ProfileId profile) {
        return device.allFolders().filter(unit -> device.folderLocalProfiles(unit.id).equals(Set.of(profile)));
    }

    /**
     * Removes a profile from this device, once the folders no other profile takes part in,
     * and then the data of the profile, have been passed on to another device.
     */
    public void startRemovingProfile(ProfileId profile) {
        device.modify(() -> device.markProfileRemoving(profile, !device.findAnyProfileSyncUnit(profile)
                .hasOtherParticipants()));
    }

    /**
     * Joins the folders to be downloaded, and leaves the others. Called whenever
     * something has changed.
     */
    public void update() {
        if (device.blockedBy() != null || device.isClosed() || !device.read(() -> applyDownloads(false)))
            return;
        device.modify(() -> applyDownloads(true));
        device.foldersChanged.trigger(device);
    }

    /**
     * @param change whether to make the changes, or only to check whether there are
     *               any
     */
    private boolean applyDownloads(boolean change) {
        boolean changes = false;
        var wanted = new HashSet<FullGuid>();
        boolean complete = true;
        for (var profile : device.localProfiles()) {
            if (profile.config().getRemoving())
                continue;
            var unit = device.findProfileSyncUnit(profile.id());
            if (unit == null)
                complete = false; // its folders are not known yet
            else
                unit.folders.list().stream().map(SharedFolderListStore.Folder::id).filter(this::isSelected)
                        .forEach(wanted::add);
        }
        for (FullGuid id : wanted) {
            // if it is still being left, it is joined again afterwards
            if (device.findAnyUnit(id) != null)
                continue;
            changes = true;
            if (change)
                device.joinFolder(id);
        }
        for (FullGuid id : wanted) {
            if (device.findFolder(id) != null)
                changes |= updateProfiles(device.findFolder(id), change);
        }
        if (complete)
            for (var unit : device.allFolders().filter(unit -> !wanted.contains(unit.id)).toList())
                changes |= leave(unit, change);
        for (var profile : device.localProfiles()) {
            if (profile.config().getRemoving())
                changes |= removeProfile(profile.id(), profile.config().getOnlyCopy(), change);
        }
        return changes;
    }

    /**
     * Updates which profiles of this device take part in a folder, while there is at
     * least one.
     */
    private boolean updateProfiles(SharedFolderSyncUnit unit, boolean change) {
        if (!unit.canRecord())
            return false;
        var profiles = unit.participantProfiles(unit.participantId);
        var localProfiles = device.folderLocalProfiles(unit.id).stream()
                .filter(profile -> unit.members.role(profile) != null).collect(Collectors.toSet());
        boolean changes = false;
        for (var profile : localProfiles) {
            if (profiles.contains(profile) || isRemoving(profile))
                continue;
            changes = true;
            if (change)
                unit.addParticipantProfile(profile);
        }
        // only somebody who is not a member anymore still has the folder in the list
        if (localProfiles.isEmpty())
            return leave(unit, change);
        if (!profiles.stream().anyMatch(localProfiles::contains))
            return changes; // continues once the operations above have been recorded
        for (var profile : profiles) {
            if (localProfiles.contains(profile))
                continue;
            if (unit.accessKey(profile) != null && device.findProfileSyncUnit(profile) == null)
                continue; // the folders of the profile are not known yet
            changes = true;
            if (!change)
                continue;
            // the profile has either removed the folder, or has been removed from this device
            if (unit.accessKey(profile) != null && unit.canRemoveMember(profile, profile))
                unit.removeMember(profile, profile);
            else
                unit.removeParticipantProfile(profile);
        }
        return changes;
    }

    /** Ends the membership of the profiles which have removed the folder. */
    private static void removeMembers(SharedFolderSyncUnit unit) {
        for (var profile : unit.participantProfiles(unit.participantId)) {
            if (unit.accessKey(profile) != null && unit.canRemoveMember(profile, profile))
                unit.removeMember(profile, profile);
        }
    }

    private boolean leave(SharedFolderSyncUnit unit, boolean change) {
        var localProfiles = device.folderLocalProfiles(unit.id).stream()
                .filter(profile -> unit.isJoining() || unit.members.role(profile) != null).collect(Collectors.toSet());
        // Removed from all lists, so the other devices remove it as well. They would wait
        // for each other
        boolean deleted = localProfiles.isEmpty()
                && unit.members.profiles().stream().allMatch(profile -> unit.accessKey(profile) != null);
        if (unit.isJoining() || unit.isExcluded() || deleted) {
            if (change)
                device.removeUnitData(unit.id);
        } else if (!unit.canRecord())
            return false; // has left, or has been removed and joins again
        else if (unit.hasOtherParticipants()) {
            if (change) {
                if (localProfiles.isEmpty())
                    removeMembers(unit);
                if (!unit.hasLeft())
                    unit.leave();
            }
        } else if (localProfiles.stream().allMatch(this::isRemoving)) {
            if (change)
                device.removeUnitData(unit.id);
        } else if (change)
            // the other devices have left concurrently, this is the only copy
            setSelected(unit.id, true);
        return true;
    }

    private boolean isRemoving(ProfileId profile) {
        return device.localProfiles().stream()
                .anyMatch(local -> local.config().getRemoving() && local.id().equals(profile));
    }

    /**
     * Continues removing a profile, see {@link #startRemovingProfile}.
     *
     * @param onlyCopy whether the data has to be removed although no other device has
     *                 it
     */
    private boolean removeProfile(ProfileId profile, boolean onlyCopy, boolean change) {
        var unit = device.findAnyProfileSyncUnit(profile);
        if (unit != null && !unit.isJoining() && unit.hasOtherParticipants()) {
            // the key is needed until the folders and photos have been passed on
            if (unit.hasLeft() || foldersOnlyOf(profile).findAny().isPresent()
                    || device.findAnyLibrary(profile) != null)
                return false;
            if (change)
                unit.leave();
            return true;
        }
        if (unit != null && !unit.isJoining() && !onlyCopy) {
            // the other devices have left concurrently, this is the only one remaining
            if (change)
                device.cancelProfileRemoving(profile);
            return true;
        }
        if (foldersOnlyOf(profile).findAny().isPresent() || device.findAnyLibrary(profile) != null)
            return false;
        if (change)
            device.removeProfileData(profile);
        return true;
    }

    // ------------------------------------------------------------------
    // Files
    // ------------------------------------------------------------------

    /** Starts collecting changes of the content of a file. */
    public FileChange newChange(FullGuid folder) {
        return new FileChange(device, folder, memoryLimit);
    }

    /**
     * Copies a file, or a directory with everything in it, into a folder. Symbolic
     * links are skipped. Blocks until this has been completed.
     *
     * @return the id of the file or directory
     * @throws UncheckedIOException   if the file cannot be read
     * @throws NoSuchElementException if the directory does not exist
     */
    public FullGuid addFile(ProfileId profile, FullGuid folder, FullGuid directory, Path path) {
        String name = path.getFileName().toString();
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                var id = device.modify(() -> requireFolder(folder).files.createDirectory(profile, directory, name));
                try (var children = Files.newDirectoryStream(path)) {
                    for (Path child : children) {
                        if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                                || Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS))
                            addFile(profile, folder, id, child);
                    }
                }
                return id;
            }
            try (InputStream in = Files.newInputStream(path)) {
                return addFile(profile, folder, directory, name, Files.isExecutable(path),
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
    public FullGuid addFile(ProfileId profile, FullGuid folder, FullGuid directory, String name, boolean executable,
            long modificationNanos, InputStream in) throws IOException {
        var change = newChange(folder);
        try {
            long offset = 0;
            for (byte[] data = in.readNBytes(CHUNK_SIZE); data.length > 0; data = in.readNBytes(CHUNK_SIZE)) {
                change.write(offset, data);
                offset += data.length;
            }
            return change.recordNew(profile, directory, name, executable, modificationNanos);
        } finally {
            if (device.blockedBy() == null)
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
            byte[] data = device.read(() -> requireFolder(folder).files.read(id, current, CHUNK_SIZE));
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
    public void saveCopy(FullGuid folder, FullGuid id, Path path) {
        var entry = device.read(() -> requireFolder(folder).files.require(id));
        try {
            if (entry.directory()) {
                Files.createDirectories(path);
                long last = -1;
                while (true) {
                    long after = last;
                    var children = device.read(() -> requireFolder(folder).files.list(id, after, 100));
                    if (children.isEmpty())
                        return;
                    for (var child : children)
                        saveCopy(folder, child.id(), path.resolve(child.name()));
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
    public FullGuid saveAttachment(ProfileId profile, MessageBox box, MessageKey message, FileAttachment attachment,
            FullGuid folder, FullGuid directory) {
        return device.modify(() -> {
            var unit = requireFolder(folder);
            var messages = device.profileSyncUnit(profile).messages;
            String name = attachment.safeName();
            unit.files.checkCanCreate(profile, directory, name);
            if (messages.contentLength(box, message, attachment.part()) != attachment.content().length())
                throw new IllegalArgumentException("The attachment does not match the message");
            Long pending = null;
            if (attachment.size() > 0) {
                pending = unit.nextPendingKey();
                unit.copyToPending(pending, messages, box, message, attachment.part());
            }
            return unit.files.createFile(profile, directory, name, false, null, pending,
                    pending == null ? null : attachment.content());
        });
    }

    private SharedFolderSyncUnit requireFolder(FullGuid folder) {
        var unit = device.findFolder(folder);
        if (unit == null)
            throw new NoSuchElementException("The folder is not available on this device");
        return unit;
    }
}
