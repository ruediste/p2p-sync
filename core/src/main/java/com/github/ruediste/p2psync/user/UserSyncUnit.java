package com.github.ruediste.p2psync.user;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.contact.ContactStore;
import com.github.ruediste.p2psync.folder.FolderListStore;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.MessageStore;
import com.github.ruediste.p2psync.message.PartialMessageStore;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.proto.User.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;
import com.github.ruediste.p2psync.sync.OperationList;
import com.github.ruediste.p2psync.sync.StateCheck;
import com.github.ruediste.p2psync.sync.SyncService;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * The USER sync unit of one user. Contains
 * <ul>
 * <li>list of sync units the user participates in (not yet implemented)</li>
 * <li>contact list, see {@link ContactStore}</li>
 * <li>drafts, outbox, sent messages and inbox for direct messages, see
 * {@link MessageStore}</li>
 * </ul>
 *
 * <p>
 * Local changes are recorded as operations signed by the user and appended to
 * the operation list; they are applied to the current state immediately. Like
 * all device state, a sync unit must only be accessed while holding the device
 * lock: use {@link Device#read} and {@link Device#modify}, the latter also saves
 * the changes. The operations of other devices are retrieved and merged by the
 * {@link SyncService}.
 */
public class UserSyncUnit extends OperationBasedSyncUnit<UserSyncUnit.StateBlock> {

    /** The user owning this sync unit. */
    public final UserId owner;

    public final ContactStore contacts;
    public final MessageStore messages;
    /** The shared folders the owner takes part in. */
    public final FolderListStore folders;

    private final DataStorage storage;

    /** The private key of the owner, signs all operations. */
    public final PrivKey userKey;

    private UserSyncUnit(DataStorage storage, UserId owner, ParticipantId participantId, PrivKey userKey) {
        super(SyncUnitType.USER, storage, StateBlock.STATE_TYPE, syncUnitId(owner), participantId);
        this.storage = storage;
        this.owner = Objects.requireNonNull(owner, "owner");
        this.userKey = Objects.requireNonNull(userKey, "userKey");
        contacts = new ContactStore(storage, this);
        messages = new MessageStore(storage, this);
        folders = new FolderListStore(storage, this);
    }

    /**
     * The id of the USER sync unit of a user. It is derived from the user id, so
     * every device hosting the user arrives at the same id without coordination:
     * the 32 bytes of the {@link UserId} take the place of the participant id of the
     * {@link FullGuid}, and the counter is 0.
     */
    public static FullGuid syncUnitId(UserId userId) {
        return new FullGuid(ParticipantId.fromBytes(userId.bytes()), 0);
    }

    /**
     * The owner of a USER sync unit, the inverse of {@link #syncUnitId(UserId)}.
     */
    public static UserId owner(FullGuid syncUnitId) {
        return UserId.fromBytes(syncUnitId.participantId().bytes());
    }

    /**
     * Creates an empty sync unit with a new participant id.
     *
     * @param userKey  the private key of the owner
     * @param joining  whether the unit exists on other devices already, see
     *                 {@link #isJoining()}
     * @param deviceName the name of this device shown to the user
     */
    public static UserSyncUnit create(DataStorage storage, UserId owner, PrivKey userKey, boolean joining,
            String deviceName) {
        var unit = new UserSyncUnit(storage, owner, ParticipantId.generate(), userKey);
        unit.initialize(joining, deviceName);
        return unit;
    }

    /**
     * Loads a sync unit saved by {@link #save}.
     *
     * @param userKey the private key of the owner
     */
    public static UserSyncUnit load(DataStorage storage, UserId owner, PrivKey userKey, long rootBlockOffset) {
        RootBlock rootBlock = storage.readBlock(rootBlockOffset, RootBlock.TYPE);
        var unit = new UserSyncUnit(storage, owner, participantId(rootBlock.common), userKey);
        unit.load(rootBlock.common);
        unit.messages.partialMessages.load(rootBlock.partialMessages);
        return unit;
    }

    @Override
    public Set<UserId> accessUsers() {
        return Set.of(owner);
    }

    @Override
    public UserSyncUnit createSuccessor(String deviceName) {
        return create(storage, owner, userKey, true, deviceName);
    }

    @Override
    protected long writeRootBlock(Consumer<Slots> fillCommonSlots) {
        var rootBlock = new RootBlock();
        fillCommonSlots.accept(rootBlock.common);
        messages.partialMessages.save(rootBlock.partialMessages);
        return storage.writeNewBlock(rootBlock);
    }

    @Override
    protected StateBlock createStateBlock() {
        var state = new StateBlock();
        contacts.save(state.contacts);
        messages.save(state.messages);
        folders.save(state.folders);
        return state;
    }

    @Override
    protected void loadState(StateBlock state) {
        contacts.load(state.contacts);
        messages.load(state.messages);
        folders.load(state.folders);
    }

    @Override
    protected void addChecks(List<StateCheck<?>> checks) {
        contacts.addChecks(checks);
        messages.addChecks(checks);
        folders.addChecks(checks);
    }

    @Override
    protected void restoreDerivedValues() {
        messages.restoreUnreadCount();
    }

    // ------------------------------------------------------------------
    // Operations
    // ------------------------------------------------------------------

    /**
     * Records a new local operation, see
     * {@link OperationBasedSyncUnit#record(ByteString, UserId)}.
     */
    public void record(UserSyncUnitOperationProto operation) {
        record(operation.toByteString(), owner);
    }

    /**
     * Records a new local operation with data parts. For the parameters see
     * {@link OperationList#append(TimestampP2P, ByteString, PrivKey, BlobPartMap, Object, List)}.
     *
     * @param sourceKey {@code null} if there are no data parts
     */
    public <K> void recordWithParts(ByteString data, BlobPartMap<K> source, K sourceKey) {
        if (sourceKey == null)
            record(data, owner);
        else
            record(data, owner, source, sourceKey);
    }

    @Override
    protected List<DataPart> dataParts(ByteString data) {
        try {
            return MessageStore.dataParts(UserSyncUnitOperationProto.parseFrom(data));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed operation", e);
        }
    }

    @Override
    protected boolean acceptsOperationsOf(UserId user) {
        return user.equals(owner);
    }

    @Override
    protected UserId defaultUser() {
        return owner;
    }

    @Override
    protected PrivKey userKey(UserId user) {
        return user.equals(owner) ? userKey : null;
    }

    @Override
    protected void applyOperation(TimestampP2P timestamp, UserId user, ByteString data) {
        UserSyncUnitOperationProto operation;
        try {
            operation = UserSyncUnitOperationProto.parseFrom(data);
        } catch (InvalidProtocolBufferException e) {
            return; // malformed: ignore
        }
        apply(timestamp, operation);
    }

    @Override
    protected void participantsChanged() {
        messages.participantsChanged();
    }

    /**
     * Applies an operation to the current state, using the conflict resolution
     * rules of {@code doc/contacts.md} and {@code doc/messages.md}. Malformed
     * operations are ignored.
     *
     * @param timestamp identifies the data parts in {@link #operations}
     */
    private void apply(TimestampP2P timestamp, UserSyncUnitOperationProto operation) {
        try {
            // an operation handled by no store is unknown and ignored
            if (!contacts.apply(operation) && !folders.apply(operation))
                messages.apply(timestamp, operation);
        } catch (IllegalArgumentException e) {
            // malformed (e.g. ids of the wrong length): ignore. Thrown before changing the
            // state.
        }
    }

    // ------------------------------------------------------------------
    // Storage blocks
    // ------------------------------------------------------------------

    /** The type of the block stored by {@link #save}. */
    public static BlockType<?> rootBlockType() {
        return RootBlock.TYPE;
    }

    static class RootBlock extends SlotBlock<RootBlock> {
        static final BlockType<RootBlock> TYPE = new SlotBlockType<>(Area.DATA, false, RootBlock::new);

        final Slots common = new Slots(this, StateBlock.STATE_TYPE);
        final PartialMessageStore.Slots partialMessages = new PartialMessageStore.Slots(this);

        @Override
        public BlockType<RootBlock> getBlockType() {
            return TYPE;
        }
    }

    /** References the current state or a snapshot. */
    static class StateBlock extends OperationBasedSyncUnit.StateBlock<StateBlock> {
        static final SlotBlockType<StateBlock> TYPE = new SlotBlockType<>(Area.DATA, false, StateBlock::new);
        static final StateType<StateBlock> STATE_TYPE = new StateType<>(TYPE);

        final ContactStore.Slots contacts = new ContactStore.Slots(this);
        final MessageStore.Slots messages = new MessageStore.Slots(this);
        final FolderListStore.Slots folders = new FolderListStore.Slots(this);

        @Override
        public BlockType<StateBlock> getBlockType() {
            return TYPE;
        }
    }
}
