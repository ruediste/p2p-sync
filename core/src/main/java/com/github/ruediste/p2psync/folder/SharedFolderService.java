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
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.sharing.SharedSyncUnit;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.sharing.SharedUnitListStore;
import com.github.ruediste.p2psync.sharing.SharedUnitService;
import com.github.ruediste.p2psync.sharing.SharedUnitType;

/**
 * Manages the shared folders of the profiles, and which of them are downloaded to
 * this device, see {@code doc/shared-folder-storage.md}. Also exchanges files
 * with
 * the file system. The methods must not be called while holding the device lock.
 */
public final class SharedFolderService extends SharedUnitService<SharedFolderSyncUnit> {
    private static final int CHUNK_SIZE = 1024 * 1024;

    private final FileChange.MemoryLimit memoryLimit = new FileChange.MemoryLimit(64 * 1024 * 1024);

    public SharedFolderService(Device device) {
        super(device, SharedUnitType.FOLDER);
    }

    @Override
    protected SharedUnitListStore listOf(ProfileSyncUnit unit) {
        return unit.folders;
    }

    @Override
    protected SharedFolderSyncUnit find(FullGuid id) {
        return device.findFolder(id);
    }

    @Override
    protected Stream<SharedFolderSyncUnit> all() {
        return device.allFolders();
    }

    @Override
    protected SharedFolderSyncUnit createUnit(ProfileId creator) {
        return device.createFolder(creator);
    }

    @Override
    protected void join(FullGuid id) {
        device.joinFolder(id);
    }

    @Override
    protected Set<ProfileId> localProfiles(FullGuid id) {
        return device.folderLocalProfiles(id);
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
     * are lost if there is none, see {@link SharedUnitInfo#otherDevices()}.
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

    @Override
    protected void select(FullGuid folder) {
        if (device.folderSettings().getOnlySelected())
            setSelected(folder, true);
    }

    @Override
    protected boolean isSelected(FullGuid folder) {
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
            var units = device.sharedUnitsOnlyOf(profile).filter(shared -> !shared.isJoining()).toList();
            // the devices of other people have the folders, but not the profile
            var copies = unit == null ? ProfileRemoval.Copies.UNKNOWN
                    : unit.hasOtherParticipants() ? ProfileRemoval.Copies.OTHER_DEVICES : ProfileRemoval.Copies.NONE;
            return new ProfileRemoval(copies,
                    unit != null && (unit.hasOtherParticipants() && !unit.isExcluded()
                            || units.stream().anyMatch(SharedSyncUnit::hasOtherParticipants)),
                    units.stream().anyMatch(shared -> shared instanceof SharedFolderSyncUnit
                            && !shared.hasOtherParticipants()));
        });
    }

    /**
     * Removes a profile from this device, once the folders and albums no other profile takes part in,
     * and then the data of the profile, have been passed on to another device.
     */
    public void startRemovingProfile(ProfileId profile) {
        device.modify(() -> device.markProfileRemoving(profile, !device.findAnyProfileSyncUnit(profile)
                .hasOtherParticipants()));
    }

    @Override
    protected boolean applyChanges(boolean change) {
        boolean changes = super.applyChanges(change);
        for (var profile : device.localProfiles()) {
            if (profile.config().getRemoving())
                changes |= removeProfile(profile.id(), profile.config().getOnlyCopy(), change);
        }
        return changes;
    }

    /**
     * Continues removing a profile, see {@link #startRemovingProfile}.
     *
     * @param onlyCopy whether the data has to be removed although no other device has
     *                 it
     */
    private boolean removeProfile(ProfileId profile, boolean onlyCopy, boolean change) {
        var unit = device.findAnyProfileSyncUnit(profile);
        // a device which has been removed has nothing to pass on
        boolean member = unit != null && !unit.isJoining() && !unit.isExcluded();
        if (member && unit.hasOtherParticipants()) {
            // the key is needed until the folders, albums and photos have been passed on
            if (unit.hasLeft() || device.sharedUnitsOnlyOf(profile).findAny().isPresent()
                    || device.findAnyLibrary(profile) != null)
                return false;
            if (change)
                unit.leave();
            return true;
        }
        if (member && !onlyCopy) {
            // the other devices have left concurrently, this is the only one remaining
            if (change)
                device.cancelProfileRemoving(profile);
            return true;
        }
        if (device.sharedUnitsOnlyOf(profile).findAny().isPresent() || device.findAnyLibrary(profile) != null)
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
                var id = device.modify(() -> require(folder).files.createDirectory(profile, directory, name));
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
            if (device.haltedBy() == null)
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
            byte[] data = device.read(() -> require(folder).files.read(id, current, CHUNK_SIZE));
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
        var entry = device.read(() -> require(folder).files.require(id));
        try {
            if (entry.directory()) {
                Files.createDirectories(path);
                long last = -1;
                while (true) {
                    long after = last;
                    var children = device.read(() -> require(folder).files.list(id, after, 100));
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
            var unit = require(folder);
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
}
