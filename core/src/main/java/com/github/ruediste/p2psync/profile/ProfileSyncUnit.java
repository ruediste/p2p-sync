package com.github.ruediste.p2psync.profile;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.contact.BlockedStore;
import com.github.ruediste.p2psync.contact.ContactStore;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.MessageStore;
import com.github.ruediste.p2psync.message.PartialMessageStore;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.reception.DeviceUnitsStore;
import com.github.ruediste.p2psync.reception.ReceptionTables;
import com.github.ruediste.p2psync.sharing.AnsweredInvitationStore;
import com.github.ruediste.p2psync.sharing.SharedUnitListStore;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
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
 * The PROFILE sync unit of one profile. Contains
 * <ul>
 * <li>list of sync units the profile participates in (not yet implemented)</li>
 * <li>contact list, see {@link ContactStore}</li>
 * <li>people whose messages are not accepted, see {@link BlockedStore}</li>
 * <li>drafts, outbox, sent messages and inbox for direct messages, see
 * {@link MessageStore}</li>
 * <li>the units of each device, see {@link DeviceUnitsStore}</li>
 * <li>settings, see {@link ProfileSettingsStore}</li>
 * </ul>
 *
 * <p>
 * Local changes are recorded as operations signed by the profile and appended to
 * the operation list; they are applied to the current state immediately. Like
 * all device state, a sync unit must only be accessed while holding the device
 * lock: use {@link Device#read} and {@link Device#modify}, the latter also saves
 * the changes. The operations of other devices are retrieved and merged by the
 * {@link SyncService}.
 */
public class ProfileSyncUnit extends OperationBasedSyncUnit<ProfileSyncUnit.StateBlock> {

    /** The profile owning this sync unit. */
    public final ProfileId owner;

    public final ContactStore contacts;
    public final BlockedStore blocked;
    public final MessageStore messages;
    /** The shared folders the owner takes part in. */
    public final SharedUnitListStore folders;
    /** The albums the owner takes part in. */
    public final SharedUnitListStore albums;
    public final AnsweredInvitationStore answeredInvitations;

    /** Which participants the devices of the owner are in their units. */
    public final DeviceUnitsStore devices;
    public final ProfileSettingsStore settings;
    /** How current the devices of the owner are. Not replicated. */
    public final ReceptionTables reception;

    private final DataStorage storage;

    /** The access key of the owner, signs all operations. */
    public final PrivKey accessKey;

    private ProfileSyncUnit(DataStorage storage, ProfileId owner, ParticipantId participantId, PrivKey accessKey) {
        super(SyncUnitType.PROFILE, storage, StateBlock.STATE_TYPE, syncUnitId(owner), participantId);
        this.storage = storage;
        this.owner = Objects.requireNonNull(owner, "owner");
        this.accessKey = Objects.requireNonNull(accessKey, "accessKey");
        contacts = new ContactStore(storage, this);
        blocked = new BlockedStore(storage, this);
        messages = new MessageStore(storage, this);
        folders = new SharedUnitListStore(storage, this, SharedUnitType.FOLDER);
        albums = new SharedUnitListStore(storage, this, SharedUnitType.ALBUM);
        answeredInvitations = new AnsweredInvitationStore(storage, this);
        devices = new DeviceUnitsStore(storage, this);
        settings = new ProfileSettingsStore(storage, this);
        reception = new ReceptionTables(storage, this);
    }

    /**
     * The id of the PROFILE sync unit of a profile. It is derived from the profile id, so
     * every device hosting the profile arrives at the same id without coordination:
     * the 32 bytes of the {@link ProfileId} take the place of the participant id of the
     * {@link FullGuid}, and the counter is 0.
     */
    public static FullGuid syncUnitId(ProfileId profileId) {
        return new FullGuid(ParticipantId.fromBytes(profileId.bytes()), 0);
    }

    /**
     * The owner of a PROFILE sync unit, the inverse of {@link #syncUnitId(ProfileId)}.
     */
    public static ProfileId owner(FullGuid syncUnitId) {
        return ProfileId.fromBytes(syncUnitId.participantId().bytes());
    }

    /**
     * Creates an empty sync unit with a new participant id.
     *
     * @param accessKey  the access key of the owner
     * @param joining    whether the unit exists on other devices already, see
     *                   {@link #isJoining()}
     * @param deviceName the name of this device shown to the user
     */
    public static ProfileSyncUnit create(DataStorage storage, ProfileId owner, PrivKey accessKey, boolean joining,
            String deviceName) {
        var unit = new ProfileSyncUnit(storage, owner, ParticipantId.generate(), accessKey);
        unit.initialize(joining, deviceName);
        return unit;
    }

    /**
     * Loads a sync unit saved by {@link #save}.
     *
     * @param accessKey the access key of the owner
     */
    public static ProfileSyncUnit load(DataStorage storage, ProfileId owner, PrivKey accessKey, long rootBlockOffset) {
        RootBlock rootBlock = storage.readBlock(rootBlockOffset, RootBlock.TYPE);
        var unit = new ProfileSyncUnit(storage, owner, participantId(rootBlock.common), accessKey);
        unit.load(rootBlock.common);
        unit.messages.partialMessages.load(rootBlock.partialMessages);
        unit.reception.load(rootBlock.reception);
        return unit;
    }

    @Override
    public Set<ProfileId> accessProfiles() {
        return Set.of(owner);
    }

    @Override
    public ProfileSyncUnit createSuccessor(String deviceName) {
        return create(storage, owner, accessKey, true, deviceName);
    }

    @Override
    protected long writeRootBlock(Consumer<Slots> fillCommonSlots) {
        var rootBlock = new RootBlock();
        fillCommonSlots.accept(rootBlock.common);
        messages.partialMessages.save(rootBlock.partialMessages);
        reception.save(rootBlock.reception);
        return storage.writeNewBlock(rootBlock);
    }

    @Override
    protected StateBlock createStateBlock() {
        var state = new StateBlock();
        contacts.save(state.contacts);
        messages.save(state.messages);
        folders.save(state.folders);
        albums.save(state.albums);
        answeredInvitations.save(state.answeredInvitations);
        blocked.save(state.blocked);
        devices.save(state.devices);
        settings.save(state.settings);
        return state;
    }

    @Override
    protected void loadState(StateBlock state) {
        contacts.load(state.contacts);
        messages.load(state.messages);
        folders.load(state.folders);
        albums.load(state.albums);
        answeredInvitations.load(state.answeredInvitations);
        blocked.load(state.blocked);
        devices.load(state.devices);
        settings.load(state.settings);
    }

    @Override
    protected void addChecks(List<StateCheck<?>> checks) {
        contacts.addChecks(checks);
        messages.addChecks(checks);
        folders.addChecks(checks);
        albums.addChecks(checks);
        answeredInvitations.addChecks(checks);
        blocked.addChecks(checks);
        devices.addChecks(checks);
        settings.addChecks(checks);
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
     * {@link OperationBasedSyncUnit#record(ByteString, ProfileId)}.
     */
    public void record(ProfileSyncUnitOperationProto operation) {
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
            return MessageStore.dataParts(ProfileSyncUnitOperationProto.parseFrom(data));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed operation", e);
        }
    }

    @Override
    protected boolean acceptsOperationsOf(ProfileId profile) {
        return profile.equals(owner);
    }

    @Override
    protected ProfileId defaultProfile() {
        return owner;
    }

    @Override
    protected PrivKey accessKey(ProfileId profile) {
        return profile.equals(owner) ? accessKey : null;
    }

    @Override
    protected void applyOperation(TimestampP2P timestamp, ProfileId profile, ByteString data) {
        ProfileSyncUnitOperationProto operation;
        try {
            operation = ProfileSyncUnitOperationProto.parseFrom(data);
        } catch (InvalidProtocolBufferException e) {
            return; // malformed: ignore
        }
        apply(timestamp, operation);
    }

    @Override
    protected void participantsChanged() {
        messages.participantsChanged();
        devices.participantsChanged();
    }

    /**
     * Applies an operation to the current state, using the conflict resolution
     * rules of {@code doc/contacts.md} and {@code doc/messages.md}. Malformed
     * operations are ignored.
     *
     * @param timestamp identifies the data parts in {@link #operations}
     */
    private void apply(TimestampP2P timestamp, ProfileSyncUnitOperationProto operation) {
        try {
            // an operation handled by no store is unknown and ignored
            if (!contacts.apply(operation) && !folders.apply(operation) && !albums.apply(operation)
                    && !answeredInvitations.apply(operation) && !blocked.apply(operation)
                    && !settings.apply(operation)
                    && !devices.apply(timestamp.participantId(), operation))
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
        final ReceptionTables.Slots reception = new ReceptionTables.Slots(this);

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
        final SharedUnitListStore.Slots folders = new SharedUnitListStore.Slots(this);
        final SharedUnitListStore.Slots albums = new SharedUnitListStore.Slots(this);
        final AnsweredInvitationStore.Slots answeredInvitations = new AnsweredInvitationStore.Slots(this);
        final BlockedStore.Slots blocked = new BlockedStore.Slots(this);
        final DeviceUnitsStore.Slots devices = new DeviceUnitsStore.Slots(this);
        final ProfileSettingsStore.Slots settings = new ProfileSettingsStore.Slots(this);

        @Override
        public BlockType<StateBlock> getBlockType() {
            return TYPE;
        }
    }
}
