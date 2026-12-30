package com.github.ruediste.p2psync.folder;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.MessageBox;
import com.github.ruediste.p2psync.message.MessageKey;
import com.github.ruediste.p2psync.message.MessageStore;
import com.github.ruediste.p2psync.proto.Folder.FolderMemberRemoveOperationProto;
import com.github.ruediste.p2psync.proto.Folder.FolderMemberSetOperationProto;
import com.github.ruediste.p2psync.proto.Folder.FolderOperationProto;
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
 * Several users of this device can take part in a folder. The operations contain
 * the user who made the change, and are signed by this user. They are only
 * applied if the user has the necessary role, see {@link FolderRole}.
 */
public final class SharedFolderSyncUnit extends OperationBasedSyncUnit<SharedFolderSyncUnit.StateBlock> {
    private static final int DATA_PART = 1;

    public final FolderStore files;
    public final FolderMemberStore members;

    private final DataStorage storage;
    private final FolderUsers users;
    /**
     * Data of local changes which is collected before recording the operation. Not
     * part of the replicated state, and discarded when the device is restarted.
     */
    private final BlobPartMap<Long> pending;

    private SharedFolderSyncUnit(DataStorage storage, FullGuid id, ParticipantId participantId, FolderUsers users) {
        super(SyncUnitType.SHARED_FOLDER, storage, StateBlock.STATE_TYPE, id, participantId);
        this.storage = storage;
        this.users = users;
        files = new FolderStore(storage, this);
        members = new FolderMemberStore(storage);
        pending = new BlobPartMap<>(storage, RootBlock.PENDING_CONFIG);
    }

    /**
     * Generates the id of a new folder. It contains the user id of the creator, so
     * everybody knows who the first manager is.
     */
    public static FullGuid newId(UserId creator) {
        // nextLong with bounds is missing in Android 14
        long counter = new SecureRandom().longs(1, 1, Long.MAX_VALUE).findFirst().getAsLong();
        return new FullGuid(ParticipantId.fromBytes(creator.bytes()), counter);
    }

    private static UserId creator(FullGuid id) {
        return UserId.fromBytes(id.participantId().bytes());
    }

    /**
     * Creates an empty unit with a new participant id.
     *
     * @param joining  whether the folder exists on other devices already
     * @param deviceName the name of this device shown to the user
     */
    public static SharedFolderSyncUnit create(DataStorage storage, FullGuid id, FolderUsers users, boolean joining,
            String deviceName) {
        var unit = new SharedFolderSyncUnit(storage, id, ParticipantId.generate(), users);
        if (!joining)
            unit.members.initialize(creator(id));
        unit.initialize(joining, deviceName);
        return unit;
    }

    /** Loads a sync unit saved by {@link #save}. */
    public static SharedFolderSyncUnit load(DataStorage storage, FullGuid id, FolderUsers users,
            long rootBlockOffset) {
        var rootBlock = storage.readBlock(rootBlockOffset, RootBlock.TYPE);
        var unit = new SharedFolderSyncUnit(storage, id, participantId(rootBlock.common), users);
        unit.load(rootBlock.common);
        unit.pending.setRootOffset(rootBlock.pending.blockOffset);
        return unit;
    }

    // ------------------------------------------------------------------
    // Users
    // ------------------------------------------------------------------

    @Override
    public Set<UserId> accessUsers() {
        // the members are not known yet while joining
        return isJoining() ? users.localUsers(id) : members.users();
    }

    @Override
    public Set<UserId> supplyingUsers() {
        if (!isJoining())
            return accessUsersAndRemoved();
        var result = new HashSet<>(accessUsers());
        result.addAll(users.invitingMembers(id));
        result.addAll(previousUsers());
        return result;
    }

    @Override
    protected boolean isEffective(ParticipantId author, UserId user, CommonOperationProto operation) {
        if (members.role(user) == null)
            return false;
        // signed by the user to be added
        if (operation.hasParticipantUserAdd())
            return true;
        boolean first = operation.hasParticipantAdd() && participants().isEmpty();
        if (!first && !participantUsers(author).contains(user))
            return false;
        try {
            if (operation.hasParticipantAdd())
                return members.role(UserId.fromProto(operation.getParticipantAdd().getUserId())) != null;
            if (operation.hasParticipantRemove())
                return canChange(operation.getParticipantRemove().getParticipantId(), user);
            if (operation.hasParticipantRename())
                return canChange(operation.getParticipantRename().getParticipantId(), user);
        } catch (IllegalArgumentException e) {
            return false; // malformed
        }
        return true;
    }

    /** Devices can be changed by their own users and by managers. */
    private boolean canChange(ByteString device, UserId user) {
        return members.role(user) == FolderRole.MANAGER
                || participantUsers(ParticipantId.fromBytes(device.toByteArray())).contains(user);
    }

    /** Whether this device can make changes at the moment. */
    boolean canRecord() {
        return !isJoining() && !hasLeft() && !isExcluded() && !isRemoved();
    }

    /** Whether a user of this device can change files at the moment. */
    public boolean canWrite(UserId user) {
        return isParticipating(user) && members.canWrite(user);
    }

    /**
     * Whether operations of a user of this device have an effect at the moment. It
     * can take a moment after the user has added the folder to the list, see
     * {@link FolderService#update()}.
     */
    boolean isParticipating(UserId user) {
        return canRecord() && participantUsers(participantId).contains(user);
    }

    /** Whether a user can see the files on this device. */
    public boolean canRead(UserId user) {
        return isExcluded() || isRemoved() || members.role(user) != null;
    }

    // ------------------------------------------------------------------
    // Members
    // ------------------------------------------------------------------

    /** Whether a user of this device may add members and change their roles. */
    public boolean canManage(UserId user) {
        return isParticipating(user) && members.role(user) == FolderRole.MANAGER;
    }

    /** Whether a user of this device may do this. */
    boolean canSetMember(UserId user, UserId member, FolderRole role) {
        return isParticipating(user) && members.canSet(user, member, role);
    }

    /**
     * Whether a user of this device may remove a member, or leave. There have to be
     * another manager and a device of another member, otherwise the files would be
     * lost.
     */
    public boolean canRemoveMember(UserId user, UserId member) {
        return isParticipating(user) && members.canRemove(user, member) && hasOtherParticipantUsers(member);
    }

    /**
     * Adds a member or changes the role.
     *
     * @throws IllegalArgumentException if the user may not do this
     */
    void setMember(UserId user, UserId member, FolderRole role) {
        if (!canSetMember(user, member, role))
            throw new IllegalArgumentException("Only a manager can change the members, and one has to remain");
        if (members.role(member) != role)
            record(FolderOperations.setMember(member, role), user, null);
    }

    /**
     * Removes a member. The devices without any other member are removed as well.
     * They keep their files, see {@link #isExcluded()}. If the user leaves, this
     * also applies to this device, see {@link #leave()}.
     *
     * @throws IllegalArgumentException if the user may not do this
     */
    void removeMember(UserId user, UserId member) {
        if (!canRemoveMember(user, member))
            throw new IllegalArgumentException(
                    "Only a manager can remove other members, and a manager with a device has to remain");
        record(FolderOperations.removeMember(member), user, null);
    }

    private void applySetMember(UserId user, FolderMemberSetOperationProto operation) {
        var member = UserId.fromProto(operation.getUserId());
        var role = FolderRole.fromProto(operation.getRole());
        if (members.canSet(user, member, role))
            members.setRole(member, role);
    }

    private void applyRemoveMember(TimestampP2P timestamp, UserId user, FolderMemberRemoveOperationProto operation) {
        var member = UserId.fromProto(operation.getUserId());
        if (!members.canRemove(user, member) || !hasOtherParticipantUsers(member))
            return;
        members.remove(member);
        removeUserParticipants(timestamp, member);
    }

    @Override
    protected boolean acceptsOperationsOf(UserId user) {
        // The members can change until the operation is applied
        return true;
    }

    @Override
    protected UserId defaultUser() {
        return users.localUsers(id).stream().filter(user -> members.role(user) != null).sorted().findFirst()
                // while the folder is being created
                .or(() -> members.users().stream().filter(user -> users.userKey(user) != null).sorted().findFirst())
                .orElseThrow(() -> new IllegalStateException("No user of this device is a member of the folder"));
    }

    @Override
    protected PrivKey userKey(UserId user) {
        return users.userKey(user);
    }

    @Override
    public SharedFolderSyncUnit createSuccessor(String deviceName) {
        return create(storage, id, users, true, deviceName);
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
    void record(FolderOperationProto operation, UserId user, Long pending) {
        if (pending == null)
            record(operation.toByteString(), user);
        else {
            record(operation.toByteString(), user, this.pending, pending);
            removePending(pending);
        }
    }

    @Override
    protected List<DataPart> dataParts(ByteString data) {
        try {
            return FolderOperations.dataParts(FolderOperationProto.parseFrom(data));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed operation", e);
        }
    }

    @Override
    protected void applyOperation(TimestampP2P timestamp, UserId user, ByteString data) {
        try {
            // the signature only proves that the user has made the change
            if (!participantUsers(timestamp.participantId()).contains(user))
                return;
            var operation = FolderOperationProto.parseFrom(data);
            switch (operation.getOperationCase()) {
                case MEMBERSET -> applySetMember(user, operation.getMemberSet());
                case MEMBERREMOVE -> applyRemoveMember(timestamp, user, operation.getMemberRemove());
                default -> files.apply(timestamp, user, operation);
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

        final FolderMemberStore.Slots members = new FolderMemberStore.Slots(this);
        final FolderStore.Slots files = new FolderStore.Slots(this);

        @Override
        public BlockType<StateBlock> getBlockType() {
            return TYPE;
        }
    }
}
