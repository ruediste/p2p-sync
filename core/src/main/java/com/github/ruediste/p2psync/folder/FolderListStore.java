package com.github.ruediste.p2psync.folder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Folder.FolderListEntryProto;
import com.github.ruediste.p2psync.proto.Folder.FolderListRemoveOperationProto;
import com.github.ruediste.p2psync.proto.Folder.FolderListSetOperationProto;
import com.github.ruediste.p2psync.proto.User.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * The shared folders a user takes part in, in the current state of the
 * {@link UserSyncUnit}. As it is replicated, all devices of the user know the
 * folders, also those which are not downloaded.
 */
public final class FolderListStore {
    public static final int MAX_LABEL_BYTES = 255;

    private static final BTreeConfig<FullGuid, FolderListEntryProto> CONFIG = BTreeConfig.create(Area.META,
            FullGuid.KEY_TYPE, FolderListEntryProto.parser());

    /** The slots of a block referencing the list. */
    public static final class Slots {
        private final RefSlot folders;

        public Slots(SlotBlock<?> block) {
            folders = block.refSlot(CONFIG);
        }
    }

    /**
     * A folder of a user.
     *
     * @param id      of the {@link SharedFolderSyncUnit}
     * @param label   the name chosen by the user. Not necessarily unique.
     * @param members the members known from the invitation, empty if there was none
     */
    public record Folder(FullGuid id, String label, Set<UserId> members) {
        private static Folder of(FullGuid id, FolderListEntryProto entry) {
            return new Folder(id, entry.getLabel(),
                    entry.getMembersList().stream().map(UserId::fromProto).collect(Collectors.toSet()));
        }
    }

    private final UserSyncUnit unit;
    private final BTree<FullGuid, FolderListEntryProto> folders;

    public FolderListStore(DataStorage storage, UserSyncUnit unit) {
        this.unit = unit;
        folders = new BTree<>(storage, CONFIG, 0);
    }

    public void load(Slots slots) {
        folders.rootOffset = slots.folders.blockOffset;
    }

    public void save(Slots slots) {
        slots.folders.blockOffset = folders.rootOffset;
    }

    /** See {@link UserSyncUnit#addChecks}. */
    public void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(folders, id -> isValid(folders.get(id))));
    }

    private static boolean isValid(FolderListEntryProto entry) {
        return isValidLabel(entry.getLabel()) && entry.getMembersCount() <= FolderInvite.MAX_MEMBERS
                && entry.getMembersList().stream().allMatch(member -> member.getData().size() == UserId.LENGTH);
    }

    /** Whether a label can be used. It is also the name of a directory. */
    public static boolean isValidLabel(String label) {
        return !label.isBlank() && label.getBytes(StandardCharsets.UTF_8).length <= MAX_LABEL_BYTES
                && label.indexOf('/') < 0 && label.indexOf('\0') < 0 && !label.equals(".") && !label.equals("..");
    }

    /** All folders of the user. */
    public List<Folder> list() {
        var result = new ArrayList<Folder>();
        folders.forEach((id, entry) -> result.add(Folder.of(id, entry)));
        return result;
    }

    /** {@code null} if the user does not take part in the folder. */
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
    void set(FullGuid id, String label, Set<UserId> members) {
        if (!isValidLabel(label))
            throw new IllegalArgumentException("Invalid folder name");
        var existing = get(id);
        if (existing == null || !existing.label.equals(label) || !existing.members.containsAll(members))
            unit.record(UserSyncUnitOperationProto.newBuilder()
                    .setFolderListSet(FolderListSetOperationProto.newBuilder().setFolderId(id.toProto())
                            .setLabel(label).addAllMembers(members.stream().sorted().map(UserId::toProto).toList()))
                    .build());
    }

    /** Removes a folder from the list. Does nothing if it is missing. */
    public void remove(FullGuid id) {
        if (folders.contains(id))
            unit.record(UserSyncUnitOperationProto.newBuilder()
                    .setFolderListRemove(FolderListRemoveOperationProto.newBuilder().setFolderId(id.toProto()))
                    .build());
    }

    /**
     * See {@link UserSyncUnit#apply}.
     *
     * @return false if the operation is not one of the folder list
     * @throws IllegalArgumentException if the operation is malformed
     */
    public boolean apply(UserSyncUnitOperationProto operation) {
        switch (operation.getOperationCase()) {
            case FOLDERLISTSET -> {
                var set = operation.getFolderListSet();
                var id = FullGuid.fromProto(set.getFolderId());
                var existing = folders.get(id);
                var entry = FolderListEntryProto.newBuilder().setLabel(set.getLabel()).addAllMembers(
                        set.getMembersCount() == 0 && existing != null ? existing.getMembersList()
                                : set.getMembersList())
                        .build();
                if (isValid(entry))
                    folders.put(id, entry);
            }
            case FOLDERLISTREMOVE -> folders.remove(FullGuid.fromProto(operation.getFolderListRemove().getFolderId()));
            default -> {
                return false;
            }
        }
        return true;
    }
}
