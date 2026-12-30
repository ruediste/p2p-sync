package com.github.ruediste.p2psync.folder;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Folder.FolderMemberProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.StateCheck;

/**
 * The members in the current state of a {@link SharedFolderSyncUnit} with their
 * roles. In the initial state, the creator of the folder is the only one.
 */
public final class FolderMemberStore {
    private static final BTreeConfig<UserId, FolderMemberProto> CONFIG = BTreeConfig.create(Area.META,
            UserId.KEY_TYPE, FolderMemberProto.parser());

    /** The slots of a block referencing the members. */
    static final class Slots {
        private final RefSlot members;

        Slots(SlotBlock<?> block) {
            members = block.refSlot(CONFIG);
        }
    }

    private final BTree<UserId, FolderMemberProto> members;

    FolderMemberStore(DataStorage storage) {
        members = new BTree<>(storage, CONFIG, 0);
    }

    void load(Slots slots) {
        members.rootOffset = slots.members.blockOffset;
    }

    void save(Slots slots) {
        slots.members.blockOffset = members.rootOffset;
    }

    /** See {@link SharedFolderSyncUnit#addChecks}. */
    void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(members, user -> FolderRole.fromProto(members.get(user).getRole()) != null));
    }

    /** Creates the initial state. */
    void initialize(UserId creator) {
        setRole(creator, FolderRole.MANAGER);
    }

    /** The role of a user, {@code null} if the user is not a member. */
    public FolderRole role(UserId user) {
        var member = members.get(user);
        return member == null ? null : FolderRole.fromProto(member.getRole());
    }

    /** Adds a user or changes the role. */
    void setRole(UserId user, FolderRole role) {
        members.put(user, FolderMemberProto.newBuilder().setRole(role.toProto()).build());
    }

    /**
     * Whether there is still a manager if the given user has another role.
     *
     * @param role {@code null} to remove the user
     */
    private boolean hasManagerAfter(UserId user, FolderRole role) {
        return role == FolderRole.MANAGER || users().stream()
                .anyMatch(other -> !other.equals(user) && role(other) == FolderRole.MANAGER);
    }

    /** Whether a user may add a member or change the role. */
    boolean canSet(UserId user, UserId member, FolderRole role) {
        return role(user) == FolderRole.MANAGER && hasManagerAfter(member, role);
    }

    /**
     * Whether a user may remove a member. Everybody can leave. There also has to be
     * a device of another member, see {@link SharedFolderSyncUnit#canRemoveMember}.
     */
    boolean canRemove(UserId user, UserId member) {
        return (role(user) == FolderRole.MANAGER || user.equals(member)) && role(member) != null
                && hasManagerAfter(member, null);
    }

    void remove(UserId user) {
        members.remove(user);
    }

    boolean canWrite(UserId user) {
        var role = role(user);
        return role != null && role.canWrite();
    }

    /** All members. */
    public Set<UserId> users() {
        var result = new HashSet<UserId>();
        members.forEach((user, member) -> result.add(user));
        return result;
    }
}
