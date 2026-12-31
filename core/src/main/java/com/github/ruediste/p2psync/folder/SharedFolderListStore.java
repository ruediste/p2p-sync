package com.github.ruediste.p2psync.folder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderListEntryProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderListRemoveOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderListSetOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.StateCheck;

/**
 * The shared folders, or the albums, a profile takes part in, in the current state of the
 * {@link ProfileSyncUnit}. As it is replicated, all devices of the profile know the
 * folders, also those which are not downloaded.
 */
public final class SharedFolderListStore {
    public static final int MAX_LABEL_BYTES = 255;

    private static final BTreeConfig<FullGuid, SharedFolderListEntryProto> CONFIG = BTreeConfig.create(Area.META,
            FullGuid.KEY_TYPE, SharedFolderListEntryProto.parser());

    /** The slots of a block referencing the list. */
    public static final class Slots {
        private final RefSlot folders;

        public Slots(SlotBlock<?> block) {
            folders = block.refSlot(CONFIG);
        }
    }

    /**
     * A folder of a profile.
     *
     * @param id      of the {@link SharedSyncUnit}
     * @param label   the name chosen by the user. Not necessarily unique.
     * @param members the members known from the invitation, empty if there was none
     */
    public record Folder(FullGuid id, String label, Set<ProfileId> members) {
        private static Folder of(FullGuid id, SharedFolderListEntryProto entry) {
            return new Folder(id, entry.getLabel(),
                    entry.getMembersList().stream().map(ProfileId::fromProto).collect(Collectors.toSet()));
        }
    }

    private final ProfileSyncUnit unit;
    private final SharedUnitType type;
    private final BTree<FullGuid, SharedFolderListEntryProto> folders;

    public SharedFolderListStore(DataStorage storage, ProfileSyncUnit unit, SharedUnitType type) {
        this.unit = unit;
        this.type = type;
        folders = new BTree<>(storage, CONFIG, 0);
    }

    public void load(Slots slots) {
        folders.rootOffset = slots.folders.blockOffset;
    }

    public void save(Slots slots) {
        slots.folders.blockOffset = folders.rootOffset;
    }

    /** See {@link ProfileSyncUnit#addChecks}. */
    public void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(folders, id -> isValid(folders.get(id))));
    }

    private static boolean isValid(SharedFolderListEntryProto entry) {
        return isValidLabel(entry.getLabel()) && entry.getMembersCount() <= SharedFolderInvite.MAX_MEMBERS
                && entry.getMembersList().stream().allMatch(member -> member.getData().size() == ProfileId.LENGTH);
    }

    /** Whether a label can be used. It is also the name of a directory. */
    public static boolean isValidLabel(String label) {
        return !label.isBlank() && label.getBytes(StandardCharsets.UTF_8).length <= MAX_LABEL_BYTES
                && label.indexOf('/') < 0 && label.indexOf('\0') < 0 && !label.equals(".") && !label.equals("..");
    }

    /** All folders of the profile. */
    public List<Folder> list() {
        var result = new ArrayList<Folder>();
        folders.forEach((id, entry) -> result.add(Folder.of(id, entry)));
        return result;
    }

    /** {@code null} if the profile does not take part in the folder. */
    public Folder get(FullGuid id) {
        var entry = folders.get(id);
        return entry == null ? null : Folder.of(id, entry);
    }

    /**
     * Adds a folder or changes its label.
     *
     * @throws IllegalArgumentException if the label is not valid
     */
    public void set(FullGuid id, String label) {
        set(id, label, Set.of());
    }

    /**
     * Adds a folder, or changes the label and adds members.
     *
     * @param members see {@link Folder#members()}
     */
    void set(FullGuid id, String label, Set<ProfileId> members) {
        if (!isValidLabel(label))
            throw new IllegalArgumentException("Invalid name");
        var existing = get(id);
        if (existing == null || !existing.label.equals(label) || !existing.members.containsAll(members))
            record(SharedFolderListSetOperationProto.newBuilder().setFolderId(id.toProto()).setLabel(label)
                    .addAllMembers(members.stream().sorted().map(ProfileId::toProto).toList()).build());
    }

    private void record(SharedFolderListSetOperationProto set) {
        var operation = ProfileSyncUnitOperationProto.newBuilder();
        unit.record((type == SharedUnitType.FOLDER ? operation.setFolderListSet(set) : operation.setAlbumListSet(set))
                .build());
    }

    private void record(SharedFolderListRemoveOperationProto remove) {
        var operation = ProfileSyncUnitOperationProto.newBuilder();
        unit.record((type == SharedUnitType.FOLDER ? operation.setFolderListRemove(remove)
                : operation.setAlbumListRemove(remove)).build());
    }

    /** Removes a folder from the list. Does nothing if it is missing. */
    public void remove(FullGuid id) {
        if (folders.contains(id))
            record(SharedFolderListRemoveOperationProto.newBuilder().setFolderId(id.toProto()).build());
    }

    /**
     * See {@link ProfileSyncUnit#apply}.
     *
     * @return false if the operation is not one of the folder list
     * @throws IllegalArgumentException if the operation is malformed
     */
    public boolean apply(ProfileSyncUnitOperationProto operation) {
        boolean isFolder = type == SharedUnitType.FOLDER;
        if (isFolder ? operation.hasFolderListSet() : operation.hasAlbumListSet())
            apply(isFolder ? operation.getFolderListSet() : operation.getAlbumListSet());
        else if (isFolder ? operation.hasFolderListRemove() : operation.hasAlbumListRemove())
            folders.remove(FullGuid.fromProto((isFolder ? operation.getFolderListRemove()
                    : operation.getAlbumListRemove()).getFolderId()));
        else
            return false;
        return true;
    }

    private void apply(SharedFolderListSetOperationProto set) {
        var id = FullGuid.fromProto(set.getFolderId());
        var existing = folders.get(id);
        var entry = SharedFolderListEntryProto.newBuilder().setLabel(set.getLabel()).addAllMembers(
                set.getMembersCount() == 0 && existing != null ? existing.getMembersList() : set.getMembersList())
                .build();
        if (isValid(entry))
            folders.put(id, entry);
    }
}
