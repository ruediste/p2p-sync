package com.github.ruediste.p2psync.folder;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderMemberProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.StateCheck;

/**
 * The members in the current state of a {@link SharedSyncUnit} with their
 * roles. In the initial state, the creator of the unit is the only one.
 */
public final class SharedFolderMemberStore {
    private static final BTreeConfig<ProfileId, SharedFolderMemberProto> CONFIG = BTreeConfig.create(Area.META,
            ProfileId.KEY_TYPE, SharedFolderMemberProto.parser());

    /** The slots of a block referencing the members. */
    public static final class Slots {
        private final RefSlot members;

        public Slots(SlotBlock<?> block) {
            members = block.refSlot(CONFIG);
        }
    }

    private final BTree<ProfileId, SharedFolderMemberProto> members;

    SharedFolderMemberStore(DataStorage storage) {
        members = new BTree<>(storage, CONFIG, 0);
    }

    public void load(Slots slots) {
        members.rootOffset = slots.members.blockOffset;
    }

    public void save(Slots slots) {
        slots.members.blockOffset = members.rootOffset;
    }

    /** See {@link SharedSyncUnit#addChecks}. */
    public void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(members, profile -> SharedFolderRole.fromProto(members.get(profile)
                .getRole()) != null));
    }

    /** Creates the initial state. */
    public void initialize(ProfileId creator) {
        setRole(creator, SharedFolderRole.MANAGER);
    }

    /** The role of a profile, {@code null} if the profile is not a member. */
    public SharedFolderRole role(ProfileId profile) {
        var member = members.get(profile);
        return member == null ? null : SharedFolderRole.fromProto(member.getRole());
    }

    /** Adds a profile or changes the role. */
    void setRole(ProfileId profile, SharedFolderRole role) {
        members.put(profile, SharedFolderMemberProto.newBuilder().setRole(role.toProto()).build());
    }

    /**
     * Whether there is still a manager if the given profile has another role.
     *
     * @param role {@code null} to remove the profile
     */
    private boolean hasManagerAfter(ProfileId profile, SharedFolderRole role) {
        return role == SharedFolderRole.MANAGER || profiles().stream()
                .anyMatch(other -> !other.equals(profile) && role(other) == SharedFolderRole.MANAGER);
    }

    /** Whether a profile may add a member or change the role. */
    boolean canSet(ProfileId profile, ProfileId member, SharedFolderRole role) {
        return role(profile) == SharedFolderRole.MANAGER && hasManagerAfter(member, role);
    }

    /**
     * Whether a profile may remove a member. Everybody can leave. There also has to be
     * a device of another member, see {@link SharedSyncUnit#canRemoveMember}.
     */
    boolean canRemove(ProfileId profile, ProfileId member) {
        return (role(profile) == SharedFolderRole.MANAGER || profile.equals(member)) && role(member) != null
                && hasManagerAfter(member, null);
    }

    void remove(ProfileId profile) {
        members.remove(profile);
    }

    public boolean canWrite(ProfileId profile) {
        var role = role(profile);
        return role != null && role.canWrite();
    }

    /** All members. */
    public Set<ProfileId> profiles() {
        var result = new HashSet<ProfileId>();
        members.forEach((profile, member) -> result.add(profile));
        return result;
    }
}
