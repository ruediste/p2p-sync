package com.github.ruediste.p2psync.folder;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.MessageBox;
import com.github.ruediste.p2psync.message.MessageKey;
import com.github.ruediste.p2psync.message.MessageStore;
import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderOperationProto;
import com.github.ruediste.p2psync.proto.Sharing.SharedUnitMemberRemoveOperationProto;
import com.github.ruediste.p2psync.proto.Sharing.SharedUnitMemberSetOperationProto;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.sharing.SharedSyncUnit;
import com.github.ruediste.p2psync.sharing.SharedUnitMemberStore;
import com.github.ruediste.p2psync.sharing.SharedUnitProfiles;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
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
 * applied if the profile has the necessary role, see {@link SharedUnitRole}.
 */
public final class SharedFolderSyncUnit extends SharedSyncUnit<SharedFolderSyncUnit.StateBlock> {
    private static final int DATA_PART = 1;

    public final SharedFolderStore files;

    private final DataStorage storage;
    /**
     * Data of local changes which is collected before recording the operation. Not
     * part of the replicated state, and discarded when the device is restarted.
     */
    private final BlobPartMap<Long> pending;

    private SharedFolderSyncUnit(DataStorage storage, FullGuid id, ParticipantId participantId,
            SharedUnitProfiles profiles) {
        super(SyncUnitType.SHARED_FOLDER, storage, StateBlock.STATE_TYPE, id, participantId, profiles);
        this.storage = storage;
        files = new SharedFolderStore(storage, this);
        pending = new BlobPartMap<>(storage, RootBlock.PENDING_CONFIG);
    }

    /**
     * Creates an empty unit with a new participant id.
     *
     * @param joining    whether the folder exists on other devices already
     * @param deviceName the name of this device shown to the user
     */
    public static SharedFolderSyncUnit create(DataStorage storage, FullGuid id, SharedUnitProfiles profiles,
            boolean joining, String deviceName) {
        var unit = new SharedFolderSyncUnit(storage, id, ParticipantId.generate(), profiles);
        if (!joining)
            unit.members.initialize(creator(id));
        unit.initialize(joining, deviceName);
        return unit;
    }

    /** Loads a sync unit saved by {@link #save}. */
    public static SharedFolderSyncUnit load(DataStorage storage, FullGuid id, SharedUnitProfiles profiles,
            long rootBlockOffset) {
        var rootBlock = storage.readBlock(rootBlockOffset, RootBlock.TYPE);
        var unit = new SharedFolderSyncUnit(storage, id, participantId(rootBlock.common), profiles);
        unit.load(rootBlock.common);
        unit.pending.setRootOffset(rootBlock.pending.blockOffset);
        return unit;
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
    protected void recordSetMember(ProfileId profile, SharedUnitMemberSetOperationProto operation) {
        record(SharedFolderOperationProto.newBuilder().setMemberSet(operation).build(), profile, null);
    }

    @Override
    protected void recordRemoveMember(ProfileId profile, SharedUnitMemberRemoveOperationProto operation) {
        record(SharedFolderOperationProto.newBuilder().setMemberRemove(operation).build(), profile, null);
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

        final SharedUnitMemberStore.Slots members = new SharedUnitMemberStore.Slots(this);
        final SharedFolderStore.Slots files = new SharedFolderStore.Slots(this);

        @Override
        public BlockType<StateBlock> getBlockType() {
            return TYPE;
        }
    }
}
