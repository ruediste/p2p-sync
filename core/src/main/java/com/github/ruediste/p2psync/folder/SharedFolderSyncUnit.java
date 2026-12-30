package com.github.ruediste.p2psync.folder;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.MessageBox;
import com.github.ruediste.p2psync.message.MessageKey;
import com.github.ruediste.p2psync.message.MessageStore;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderMemberRemoveOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderMemberSetOperationProto;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderOperationProto;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * The sync unit of a shared folder. The state consists of the files and the
 * members. Must only be accessed while holding the device lock, as all device
 * state.
 *
 * <p>
 * Several profiles of this device can take part in a folder. The operations contain
 * the profile which made the change, and are signed by this profile. They are only
 * applied if the profile has the necessary role, see {@link SharedFolderRole}.
 */
public final class SharedFolderSyncUnit extends OperationBasedSyncUnit<SharedFolderSyncUnit.StateBlock> {
    private static final int DATA_PART = 1;

    public final SharedFolderStore files;
    public final SharedFolderMemberStore members;

    private final DataStorage storage;
    private final SharedFolderProfiles profiles;
    /**
     * Data of local changes which is collected before recording the operation. Not
     * part of the replicated state, and discarded when the device is restarted.
     */
    private final BlobPartMap<Long> pending;

    private SharedFolderSyncUnit(DataStorage storage, FullGuid id, ParticipantId participantId,
            SharedFolderProfiles profiles) {
        super(SyncUnitType.SHARED_FOLDER, storage, StateBlock.STATE_TYPE, id, participantId);
        this.storage = storage;
        this.profiles = profiles;
        files = new SharedFolderStore(storage, this);
        members = new SharedFolderMemberStore(storage);
        pending = new BlobPartMap<>(storage, RootBlock.PENDING_CONFIG);
    }

    /**
     * Generates the id of a new folder. It contains the profile id of the creator, so
     * everybody knows who the first manager is.
     */
    public static FullGuid newId(ProfileId creator) {
        // nextLong with bounds is missing in Android 14
        long counter = new SecureRandom().longs(1, 1, Long.MAX_VALUE).findFirst().getAsLong();
        return new FullGuid(ParticipantId.fromBytes(creator.bytes()), counter);
    }

    private static ProfileId creator(FullGuid id) {
        return ProfileId.fromBytes(id.participantId().bytes());
    }

    /**
     * Creates an empty unit with a new participant id.
     *
     * @param joining    whether the folder exists on other devices already
     * @param deviceName the name of this device shown to the user
     */
    public static SharedFolderSyncUnit create(DataStorage storage, FullGuid id, SharedFolderProfiles profiles,
            boolean joining, String deviceName) {
        var unit = new SharedFolderSyncUnit(storage, id, ParticipantId.generate(), profiles);
        if (!joining)
            unit.members.initialize(creator(id));
        unit.initialize(joining, deviceName);
        return unit;
    }

    /** Loads a sync unit saved by {@link #save}. */
    public static SharedFolderSyncUnit load(DataStorage storage, FullGuid id, SharedFolderProfiles profiles,
            long rootBlockOffset) {
        var rootBlock = storage.readBlock(rootBlockOffset, RootBlock.TYPE);
        var unit = new SharedFolderSyncUnit(storage, id, participantId(rootBlock.common), profiles);
        unit.load(rootBlock.common);
        unit.pending.setRootOffset(rootBlock.pending.blockOffset);
        return unit;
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
        } catch (IllegalArgumentException e) {
            return false; // malformed
        }
        return true;
    }

    /** Devices can be changed by their own profiles and by managers. */
    private boolean canChange(ByteString device, ProfileId profile) {
        return members.role(profile) == SharedFolderRole.MANAGER
                || participantProfiles(ParticipantId.fromBytes(device.toByteArray())).contains(profile);
    }

    /** Whether this device can make changes at the moment. */
    boolean canRecord() {
        return !isJoining() && !hasLeft() && !isExcluded() && !isRemoved();
    }

    /** Whether a profile of this device can change files at the moment. */
    public boolean canWrite(ProfileId profile) {
        return isParticipating(profile) && members.canWrite(profile);
    }

    /**
     * Whether operations of a profile of this device have an effect at the moment. It
     * can take a moment after the profile has added the folder to the list, see
     * {@link SharedFolderService#update()}.
     */
    boolean isParticipating(ProfileId profile) {
        return canRecord() && participantProfiles(participantId).contains(profile);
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
        return isParticipating(profile) && members.role(profile) == SharedFolderRole.MANAGER;
    }

    /** Whether a profile of this device may do this. */
    boolean canSetMember(ProfileId profile, ProfileId member, SharedFolderRole role) {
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
    void setMember(ProfileId profile, ProfileId member, SharedFolderRole role) {
        if (!canSetMember(profile, member, role))
            throw new IllegalArgumentException("Only a manager can change the members, and one has to remain");
        if (members.role(member) != role)
            record(SharedFolderOperations.setMember(member, role), profile, null);
    }

    /**
     * Removes a member. The devices without any other member are removed as well.
     * They keep their files, see {@link #isExcluded()}. If the profile leaves, this
     * also applies to this device, see {@link #leave()}.
     *
     * @throws IllegalArgumentException if the profile may not do this
     */
    void removeMember(ProfileId profile, ProfileId member) {
        if (!canRemoveMember(profile, member))
            throw new IllegalArgumentException(
                    "Only a manager can remove other members, and a manager with a device has to remain");
        record(SharedFolderOperations.removeMember(member), profile, null);
    }

    private void applySetMember(ProfileId profile, SharedFolderMemberSetOperationProto operation) {
        var member = ProfileId.fromProto(operation.getProfileId());
        var role = SharedFolderRole.fromProto(operation.getRole());
        if (members.canSet(profile, member, role))
            members.setRole(member, role);
    }

    private void applyRemoveMember(TimestampP2P timestamp, ProfileId profile,
            SharedFolderMemberRemoveOperationProto operation) {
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
                .orElseThrow(() -> new IllegalStateException("No profile of this device is a member of the folder"));
    }

    @Override
    protected PrivKey accessKey(ProfileId profile) {
        return profiles.accessKey(profile);
    }

    @Override
    public SharedFolderSyncUnit createSuccessor(String deviceName) {
        return create(storage, id, profiles, true, deviceName);
    }

    // ------------------------------------------------------------------
    // Pending data
    // ------------------------------------------------------------------

    /** The key for the data of a new change, see {@link #writePending}. */
    public long nextPendingKey() {
        return nextGuid().counter();
    }

    /**
     * Collects the data of a change, which is recorded once it is complete.
     *
     * @param offset must not leave a gap
     */
    public void writePending(long key, long offset, byte[] data) {
        pending.write(key, DATA_PART, offset, data);
        markChanged();
    }

    /** Uses the content of a message. The data is shared, not copied. */
    void copyToPending(long key, MessageStore messages, MessageBox box, MessageKey message, int part) {
        messages.copyContent(box, message, part, pending, key, DATA_PART);
        markChanged();
    }

    public byte[] readPending(long key, long offset, int length) {
        return pending.read(key, DATA_PART, offset, length);
    }

    public void removePending(long key) {
        if (pending.remove(key))
            markChanged();
    }

    /** Has to be called when the device is started. */
    public void removeAllPending() {
        for (Long key = pending.higherKey(null); key != null; key = pending.higherKey(null))
            removePending(key);
    }

    // ------------------------------------------------------------------
    // Operations
    // ------------------------------------------------------------------

    /** @param pending the data taken over, {@code null} if there is none */
    void record(SharedFolderOperationProto operation, ProfileId profile, Long pending) {
        if (pending == null)
            record(operation.toByteString(), profile);
        else {
            record(operation.toByteString(), profile, this.pending, pending);
            removePending(pending);
        }
    }

    @Override
    protected List<DataPart> dataParts(ByteString data) {
        try {
            return SharedFolderOperations.dataParts(SharedFolderOperationProto.parseFrom(data));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed operation", e);
        }
    }

    @Override
    protected void applyOperation(TimestampP2P timestamp, ProfileId profile, ByteString data) {
        try {
            // the signature only proves that the profile has made the change
            if (!participantProfiles(timestamp.participantId()).contains(profile))
                return;
            var operation = SharedFolderOperationProto.parseFrom(data);
            switch (operation.getOperationCase()) {
                case MEMBERSET -> applySetMember(profile, operation.getMemberSet());
                case MEMBERREMOVE -> applyRemoveMember(timestamp, profile, operation.getMemberRemove());
                default -> files.apply(timestamp, profile, operation);
            }
        } catch (InvalidProtocolBufferException | IllegalArgumentException e) {
            // malformed: ignore. Thrown before changing the state.
        }
    }

    @Override
    protected void participantsChanged() {
        // nothing depends on it
    }

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    @Override
    protected StateBlock createStateBlock() {
        var state = new StateBlock();
        members.save(state.members);
        files.save(state.files);
        return state;
    }

    @Override
    protected void loadState(StateBlock state) {
        members.load(state.members);
        files.load(state.files);
    }

    @Override
    protected void addChecks(List<StateCheck<?>> checks) {
        members.addChecks(checks);
        files.addChecks(checks);
    }

    @Override
    protected void restoreDerivedValues() {
        // there are none
    }

    @Override
    protected long writeRootBlock(Consumer<Slots> fillCommonSlots) {
        var rootBlock = new RootBlock();
        fillCommonSlots.accept(rootBlock.common);
        rootBlock.pending.blockOffset = pending.rootOffset();
        return storage.writeNewBlock(rootBlock);
    }

    /** The type of the block stored by {@link #save}. */
    public static BlockType<?> rootBlockType() {
        return RootBlock.TYPE;
    }

    static class RootBlock extends SlotBlock<RootBlock> {
        static final BlobPartMap.Config<Long> PENDING_CONFIG = new BlobPartMap.Config<>(Area.META, KeyType.longs());
        static final BlockType<RootBlock> TYPE = new SlotBlockType<>(Area.DATA, false, RootBlock::new);

        final Slots common = new Slots(this, StateBlock.STATE_TYPE);
        final RefSlot pending = refSlot(PENDING_CONFIG);

        @Override
        public BlockType<RootBlock> getBlockType() {
            return TYPE;
        }
    }

    /** References the current state or a snapshot. */
    static class StateBlock extends OperationBasedSyncUnit.StateBlock<StateBlock> {
        static final SlotBlockType<StateBlock> TYPE = new SlotBlockType<>(Area.DATA, false, StateBlock::new);
        static final StateType<StateBlock> STATE_TYPE = new StateType<>(TYPE);

        final SharedFolderMemberStore.Slots members = new SharedFolderMemberStore.Slots(this);
        final SharedFolderStore.Slots files = new SharedFolderStore.Slots(this);

        @Override
        public BlockType<StateBlock> getBlockType() {
            return TYPE;
        }
    }
}
