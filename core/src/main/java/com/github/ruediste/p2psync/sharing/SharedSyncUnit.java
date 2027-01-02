package com.github.ruediste.p2psync.sharing;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Set;

import com.github.ruediste.p2psync.folder.SharedFolderSyncUnit;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit;
import com.github.ruediste.p2psync.proto.Sharing.SharedUnitMemberRemoveOperationProto;
import com.github.ruediste.p2psync.proto.Sharing.SharedUnitMemberSetOperationProto;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.google.protobuf.ByteString;

/**
 * A sync unit with members: a {@link SharedFolderSyncUnit} or an album, see
 * {@link PhotoSyncUnit}. Several profiles of this device can take part. What they may do
 * depends on their {@link SharedUnitRole}.
 */
public abstract class SharedSyncUnit<S extends OperationBasedSyncUnit.StateBlock<S>> extends OperationBasedSyncUnit<S> {
    public final SharedUnitMemberStore members;

    protected final SharedUnitProfiles profiles;

    protected SharedSyncUnit(SyncUnitType type, DataStorage storage, StateType<S> stateType, FullGuid id,
            ParticipantId participantId, SharedUnitProfiles profiles) {
        super(type, storage, stateType, id, participantId);
        this.profiles = profiles;
        members = new SharedUnitMemberStore(storage);
    }

    /**
     * Generates the id of a new unit. It contains the profile id of the creator, so
     * everybody knows who the first manager is.
     */
    public static FullGuid newId(ProfileId creator) {
        // nextLong with bounds is missing in Android 14
        long counter = new SecureRandom().longs(1, 1, Long.MAX_VALUE).findFirst().getAsLong();
        return new FullGuid(ParticipantId.fromBytes(creator.bytes()), counter);
    }

    /** Who has created the unit with this id. */
    public static ProfileId creator(FullGuid id) {
        return ProfileId.fromBytes(id.participantId().bytes());
    }

    // ------------------------------------------------------------------
    // Profiles
    // ------------------------------------------------------------------

    @Override
    public Set<ProfileId> accessProfiles() {
        // the members are not known yet while joining
        return isJoining() ? profiles.localProfiles(id) : members.profiles();
    }

    @Override
    public Set<ProfileId> supplyingProfiles() {
        if (!isJoining())
            return accessProfilesAndRemoved();
        var result = new HashSet<>(accessProfiles());
        result.addAll(profiles.invitingMembers(id));
        result.addAll(previousProfiles());
        return result;
    }

    @Override
    protected boolean isEffective(ParticipantId author, ProfileId profile, CommonOperationProto operation) {
        if (members.role(profile) == null)
            return false;
        // signed by the profile to be added
        if (operation.hasParticipantProfileAdd())
            return true;
        boolean first = operation.hasParticipantAdd() && participants().isEmpty();
        if (!first && !participantProfiles(author).contains(profile))
            return false;
        try {
            if (operation.hasParticipantAdd())
                return members.role(ProfileId.fromProto(operation.getParticipantAdd().getProfileId())) != null;
            if (operation.hasParticipantRemove())
                return canChange(operation.getParticipantRemove().getParticipantId(), profile);
            if (operation.hasParticipantRename())
                return canChange(operation.getParticipantRename().getParticipantId(), profile);
            if (operation.hasVersionActivate())
                return members.role(profile) == SharedUnitRole.MANAGER;
        } catch (IllegalArgumentException e) {
            return false; // malformed
        }
        return true;
    }

    /** Devices can be changed by their own profiles and by managers. */
    private boolean canChange(ByteString device, ProfileId profile) {
        return members.role(profile) == SharedUnitRole.MANAGER
                || participantProfiles(ParticipantId.fromBytes(device.toByteArray())).contains(profile);
    }

    /** Whether this device takes part, and thus can make changes, at the moment. */
    public final boolean isActive() {
        return !isJoining() && !hasLeft() && !isExcluded() && !isRemoved();
    }

    /** Whether a profile of this device can change files, or add photos, at the moment. */
    public boolean canWrite(ProfileId profile) {
        return isParticipating(profile) && members.canWrite(profile);
    }

    /**
     * Whether operations of a profile of this device have an effect at the moment. It
     * can take a moment after the profile has added the unit to the list, see
     * {@link SharedUnitService#update}.
     */
    public final boolean isParticipating(ProfileId profile) {
        return isActive() && participantProfiles(participantId).contains(profile);
    }

    /** Whether a profile can see the files on this device. */
    public boolean canRead(ProfileId profile) {
        return isExcluded() || isRemoved() || members.role(profile) != null;
    }

    // ------------------------------------------------------------------
    // Members
    // ------------------------------------------------------------------

    /** Whether a profile of this device may add members and change their roles. */
    public boolean canManage(ProfileId profile) {
        return isParticipating(profile) && members.role(profile) == SharedUnitRole.MANAGER;
    }

    /** Whether a profile of this device may do this. */
    boolean canSetMember(ProfileId profile, ProfileId member, SharedUnitRole role) {
        return isParticipating(profile) && members.canSet(profile, member, role);
    }

    /**
     * Whether a profile of this device may remove a member, or leave. There have to be
     * another manager and a device of another member, otherwise the files would be
     * lost.
     */
    public boolean canRemoveMember(ProfileId profile, ProfileId member) {
        return isParticipating(profile) && members.canRemove(profile, member) && hasOtherParticipantProfiles(member);
    }

    /**
     * Adds a member or changes the role.
     *
     * @throws IllegalArgumentException if the profile may not do this
     */
    public void setMember(ProfileId profile, ProfileId member, SharedUnitRole role) {
        if (!canSetMember(profile, member, role))
            throw new IllegalArgumentException("Only a manager can change the members, and one has to remain");
        if (members.role(member) != role)
            recordSetMember(profile, SharedUnitMemberSetOperationProto.newBuilder()
                    .setProfileId(member.toProto()).setRole(role.toProto()).build());
    }

    /**
     * Removes a member. The devices without any other member are removed as well.
     * They keep their files, see {@link #isExcluded()}. If the profile leaves, this
     * also applies to this device, see {@link #leave()}.
     *
     * @throws IllegalArgumentException if the profile may not do this
     */
    public void removeMember(ProfileId profile, ProfileId member) {
        if (!canRemoveMember(profile, member))
            throw new IllegalArgumentException(
                    "Only a manager can remove other members, and a manager with a device has to remain");
        recordRemoveMember(profile, SharedUnitMemberRemoveOperationProto.newBuilder()
                .setProfileId(member.toProto()).build());
    }

    protected abstract void recordSetMember(ProfileId profile, SharedUnitMemberSetOperationProto operation);

    protected abstract void recordRemoveMember(ProfileId profile, SharedUnitMemberRemoveOperationProto operation);

    protected final void applySetMember(ProfileId profile, SharedUnitMemberSetOperationProto operation) {
        var member = ProfileId.fromProto(operation.getProfileId());
        var role = SharedUnitRole.fromProto(operation.getRole());
        if (members.canSet(profile, member, role))
            members.setRole(member, role);
    }

    protected final void applyRemoveMember(TimestampP2P timestamp, ProfileId profile,
            SharedUnitMemberRemoveOperationProto operation) {
        var member = ProfileId.fromProto(operation.getProfileId());
        if (!members.canRemove(profile, member) || !hasOtherParticipantProfiles(member))
            return;
        members.remove(member);
        removeProfileParticipants(timestamp, member);
    }

    @Override
    protected boolean acceptsOperationsOf(ProfileId profile) {
        // The members can change until the operation is applied
        return true;
    }

    @Override
    protected ProfileId defaultProfile() {
        return profiles.localProfiles(id).stream().filter(profile -> members.role(profile) != null).sorted().findFirst()
                // while the folder is being created
                .or(() -> members.profiles().stream().filter(profile -> profiles.accessKey(profile) != null).sorted()
                        .findFirst())
                .orElseThrow(() -> new IllegalStateException("No profile of this device is a member"));
    }

    @Override
    protected PrivKey accessKey(ProfileId profile) {
        return profiles.accessKey(profile);
    }
}
