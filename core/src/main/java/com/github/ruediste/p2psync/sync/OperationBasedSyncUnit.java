package com.github.ruediste.p2psync.sync;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Join.JoinStateProto;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotChunkProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotIdProto;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ExclusionProto;
import com.github.ruediste.p2psync.proto.Unit.OperationPartsProto;
import com.github.ruediste.p2psync.proto.Unit.OperationReceiveStateProto;
import com.github.ruediste.p2psync.proto.Unit.UnitOperationProto;
import com.github.ruediste.p2psync.proto.Unit.UnitRequirementProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.ValueType;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SerializedTree;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.BoolSlot;
import com.github.ruediste.p2psync.storage.SlotBlock.BytesSlot;
import com.github.ruediste.p2psync.storage.SlotBlock.IntSlot;
import com.github.ruediste.p2psync.storage.SlotBlock.LongSlot;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.storage.SlotBlock.SlotBlockType;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * A sync unit whose state is the result of applying signed operations in the
 * order of their timestamps, see {@code doc/core-concepts.md}. This class
 * contains the operations, the clocks and the snapshots, and merges operations
 * of other devices. The subclasses define the state and the effect of the
 * operations. The operations concerning the devices of the unit are handled here,
 * and their part of the state is the {@link ParticipantStore}.
 *
 * <p>
 * Like all device state, a sync unit must only be accessed while holding the device
 * lock.
 *
 * @param <S> the block referencing the state, used for the current state and
 *            the snapshots.
 *            It must not reference exclusive blocks, as they cannot be shared.
 */
public abstract class OperationBasedSyncUnit<S extends OperationBasedSyncUnit.StateBlock<S>> extends SyncUnit {

    /** The timestamp of the initial, empty snapshot. Lower than any operation. */
    public static final TimestampP2P INITIAL_SNAPSHOT = new TimestampP2P(0,
            ParticipantId.fromBytes(new byte[ParticipantId.LENGTH]));

    /** The number of operations after which a snapshot is created. */
    static final int SNAPSHOT_INTERVAL = 100;

    /**
     * Leaves enough clock values for local operations after receiving any valid
     * operation.
     */
    private static final long MAX_CLOCK = Long.MAX_VALUE / 2;

    /**
     * The storage format of {@link #receivedClocks} and {@link #truncatedClocks}.
     */
    private static final BTreeConfig<ParticipantId, Long> CLOCKS_CONFIG = BTreeConfig.create(Area.META,
            ParticipantId.KEY_TYPE, BTreeConfig.valueType(DataStorage.LONG_SERIALIZER));

    /**
     * The type of the block referencing the state, and of the tree containing the
     * snapshots.
     */
    protected record StateType<S extends SlotBlock<S>>(SlotBlockType<S> blockType,
            BTreeConfig<TimestampP2P, Long> snapshotTreeConfig) {
        public StateType(SlotBlockType<S> blockType) {
            this(blockType, BTreeConfig.create(Area.META, TimestampP2P.KEY_TYPE, ValueType.blockRef(blockType)));
        }
    }

    /**
     * References the current state or a snapshot. Contains the part of the state
     * which is common to all operation based units, the subclasses add their own
     * slots. All trees referenced are transferred to joining devices, so the order of
     * the slots is part of the protocol, see {@link SnapshotChunkProto}.
     */
    public abstract static class StateBlock<T extends StateBlock<T>> extends SlotBlock<T> {
        private final ParticipantStore.Slots participantStore = new ParticipantStore.Slots(this);
    }

    /**
     * The slots of the root block of the unit which are common to all operation
     * based units.
     */
    protected static final class Slots {
        private final RefSlot operations;
        private final RefSlot receiveStates;
        private final RefSlot receivedClocks;
        private final RefSlot truncatedClocks;
        private final RefSlot snapshotTree;
        private final IntSlot operationsSinceSnapshot;
        private final RefSlot currentState;
        private final RefSlot shortParticipantIds;
        private final RefSlot shortParticipantIdsReverse;
        private final IntSlot lastShortParticipantId;
        private final BytesSlot participantId;
        private final LongSlot clock;
        private final LongSlot guidCounter;
        private final BoolSlot joining;
        private final BytesSlot joinState;
        private final BytesSlot joinSupplier;
        private final RefSlot previousIds;
        private final BytesSlot exclusion;
        private final IntSlot activatedVersion;

        public Slots(SlotBlock<?> block, StateType<?> stateType) {
            operations = block.refSlot(OperationList.OPERATIONS_CONFIG);
            receiveStates = block.refSlot(OperationList.RECEIVE_STATES_CONFIG);
            receivedClocks = block.refSlot(CLOCKS_CONFIG);
            truncatedClocks = block.refSlot(CLOCKS_CONFIG);
            snapshotTree = block.refSlot(stateType.snapshotTreeConfig);
            operationsSinceSnapshot = block.intSlot();
            currentState = block.refSlot(stateType.blockType);
            shortParticipantIds = block.refSlot(ShortParticipantIdMap.forwardConfig);
            shortParticipantIdsReverse = block.refSlot(ShortParticipantIdMap.reverseConfig);
            lastShortParticipantId = block.intSlot();
            participantId = block.bytesSlot();
            clock = block.longSlot();
            guidCounter = block.longSlot();
            joining = block.boolSlot();
            joinState = block.bytesSlot();
            joinSupplier = block.bytesSlot();
            previousIds = block.refSlot(CLOCKS_CONFIG);
            exclusion = block.bytesSlot();
            activatedVersion = block.intSlot();
        }
    }

    /** Identifies this unit on all devices. */
    public final FullGuid id;

    /** The author of the operations of this device. */
    public final ParticipantId participantId;

    public final OperationList operations;
    public final ShortParticipantIdMap shortParticipantIds;
    /** The part of the state which is common to all operation based units. */
    public final ParticipantStore participantStore;

    /**
     * For each author, the clock value of the last operation which is complete,
     * i.e.
     * all of its data has been received and its signature is valid. It does not
     * matter whether it is merged already. Includes the operations of this device.
     *
     * <p>
     * All earlier operations of the author are complete as well, provided that they
     * are received in order. This cannot be verified here, since the clock values
     * of an author normally have gaps. If an operation was skipped, it would never
     * be retrieved. Therefore, the order has to be guaranteed by the sync protocol.
     */
    private final BTree<ParticipantId, Long> receivedClocks;

    /**
     * For each author, the clock value of the last operation which has been removed
     * from the log, see {@link #truncate}. All earlier ones have been removed too.
     * After joining, these are the operations contained in the snapshot, which have
     * never been in the log.
     */
    private final BTree<ParticipantId, Long> truncatedClocks;

    /** The state after applying the operation used as key, and all earlier ones. */
    final BTree<TimestampP2P, Long> snapshotTree;

    /**
     * The number of operations applied to the current state since the last
     * snapshot.
     */
    private int operationsSinceSnapshot;

    /** The Lamport clock of this unit: the highest clock value known. */
    private long clock;
    /** The counter of the last guid generated by this device for this unit. */
    private long guidCounter;

    /** See {@link #isJoining()}. */
    private boolean joining;
    /** See {@link #isExcluded()}. */
    private ExclusionProto exclusion = ExclusionProto.getDefaultInstance();
    /** What has been received of the snapshot, only relevant while joining. */
    private JoinStateProto joinState = JoinStateProto.getDefaultInstance();
    /** See {@link #joinSupplier()}. */
    private JoinSupplierProto joinSupplier = JoinSupplierProto.getDefaultInstance();
    /**
     * The participant ids this device has used before joining again. The values are not
     * used.
     */
    private final BTree<ParticipantId, Long> previousIds;
    /** The number of {@link SnapshotReader}s which are open. */
    private final AtomicInteger snapshotReaders = new AtomicInteger();

    /**
     * The clock values up to which the operations of each author are removed by the
     * truncation in progress or the last one, {@code null} if there was none since
     * the unit was loaded.
     */
    private Map<ParticipantId, Long> truncationLimits;
    /** The last operation examined, {@code null} before the first one. */
    private TimestampP2P truncationPosition;
    private boolean truncationComplete;

    /** Converts operations, see {@link #convertOperation}. */
    interface OperationConverter {
        ByteString convert(ByteString data, int fromVersion, int unitVersion);
    }

    /** The highest unit version supported. Differs from that of the type in tests only. */
    private int supportedVersion;
    /** Replaced in tests only. */
    private OperationConverter converter = this::convertOperation;
    /**
     * The unit version activated by the first operation which was not merged as this device did
     * not support it, 0 if there is none. Determined when completing a merge. See
     * {@link #isPaused()} and {@link #pausedAt()}.
     */
    private int activatedVersion;

    /** Whether the unit has been modified since it was last saved. */
    private boolean changed;

    /**
     * The offset of a temporarily written copy of the current state block, which
     * gives the state its own reference until the unit is saved. 0 if there is
     * none.
     * See {@link #writeCurrentStateBlock()}.
     */
    private long currentStateBlock;

    /**
     * See {@link #lastApplied()}, {@code null} if not determined since the unit was
     * loaded.
     */
    private TimestampP2P lastApplied;

    /**
     * The merge in progress, {@code null} if there is none. See
     * {@link #startMerge()}.
     */
    private OperationMerger activeMerger;

    /** See {@link #startReceiving()}. */
    private final AtomicBoolean receiving = new AtomicBoolean();

    final DataStorage storage;
    private final StateType<S> stateType;

    protected OperationBasedSyncUnit(SyncUnitType type, DataStorage storage, StateType<S> stateType,
            FullGuid id, ParticipantId participantId) {
        super(type);
        supportedVersion = type.supportedVersion;
        this.id = Objects.requireNonNull(id, "id");
        this.storage = storage;
        this.stateType = stateType;
        this.participantId = Objects.requireNonNull(participantId, "participantId");
        operations = new OperationList(storage);
        shortParticipantIds = new ShortParticipantIdMap(storage);
        participantStore = new ParticipantStore(storage);
        receivedClocks = new BTree<>(storage, CLOCKS_CONFIG, 0);
        truncatedClocks = new BTree<>(storage, CLOCKS_CONFIG, 0);
        previousIds = new BTree<>(storage, CLOCKS_CONFIG, 0);
        snapshotTree = new BTree<>(storage, stateType.snapshotTreeConfig, 0);
    }

    // ------------------------------------------------------------------
    // Defined by the subclasses
    // ------------------------------------------------------------------

    /**
     * The profiles which may access this unit. Its data is only exchanged with devices
     * hosting at least one of them, and its id is not revealed to others.
     */
    public abstract Set<ProfileId> accessProfiles();

    /**
     * The unit is only retrieved from devices hosting at least one of these profiles.
     */
    public Set<ProfileId> supplyingProfiles() {
        return accessProfilesAndRemoved();
    }

    /**
     * Whether an operation concerning the devices has an effect if it is applied to
     * the current state. Like {@link #applyOperation}, the result has to be
     * deterministic.
     *
     * @param author  the device which has authored the operation
     * @param profile the one which has signed it
     */
    protected boolean isEffective(ParticipantId author, ProfileId profile, CommonOperationProto operation) {
        return true;
    }

    /**
     * Whether this device has the only copy of data which is not part of the
     * operations, such as photos. It would be lost if this device joined again.
     *
     * @param removed further devices which are not part of the unit anymore
     */
    protected boolean hasOnlyCopies(Set<ParticipantId> removed) {
        return false;
    }

    /**
     * Creates an empty unit with the same id, which is joining as a new participant.
     * Used after this device has been removed from the unit, see {@link #rejoin}.
     *
     * @param deviceName the name of this device shown to the user
     */
    public abstract OperationBasedSyncUnit<?> createSuccessor(String deviceName);

    /**
     * Creates a block referencing the part of the current state defined by the
     * subclass. The block is not written to the storage.
     */
    protected abstract S createStateBlock();

    /**
     * Replaces the part of the current state defined by the subclass with the one
     * referenced by the block.
     */
    protected abstract void loadState(S state);

    /**
     * Applies an operation of the subclass to the current state. Not called for
     * those handled by this class, and those of authors which are not active. This
     * has to be deterministic: the
     * result only depends on the state and the operation, on every device.
     *
     * <p>
     * An operation which is malformed or not applicable has to be ignored without
     * changing the state. An exception halts the device, also after a restart, as
     * the operation remains in the list.
     *
     * @param timestamp identifies the data parts in {@link #operations}
     * @param profile   the one which made the change
     * @param data      the content of the operation object, in the latest format, see
     *                  {@link #convertOperation}
     */
    protected abstract void applyOperation(TimestampP2P timestamp, ProfileId profile, ByteString data);

    /**
     * Converts an operation from the format of a unit version to the one of the next version.
     * Called for each version after the one of the operation up to the latest one supported,
     * before the operation is applied. Operations therefore only have to be applied in the
     * latest format. The stored operation remains unchanged, as it is signed.
     *
     * <p>
     * The next version does not have to be active yet. If a rule has changed, the converted
     * operation has to state which one applies. The result must only depend on the parameters.
     * The data parts remain the same. If an operation of this format contains something
     * introduced later, the author did not adhere to the protocol, and it has to be removed:
     * outdated devices ignore it.
     *
     * @param data        in the format of {@code fromVersion}. Can be malformed
     * @param fromVersion the version whose format is converted, starting at 1
     * @param unitVersion the version active when the operation is applied
     */
    protected ByteString convertOperation(ByteString data, int fromVersion, int unitVersion) {
        return data;
    }

    /**
     * Called after applying an operation which has activated a later version. Has to change the
     * content of the state if the version requires it. Like {@link #applyOperation}, the result
     * has to be deterministic.
     */
    protected void versionActivated(int previousVersion) {
    }

    /**
     * Called after applying an operation which can change the result of
     * {@link #acknowledgedByAll}.
     */
    protected abstract void participantsChanged();

    /**
     * The clock value up to which the operations of an author are known to all
     * other
     * devices of the unit, according to the current state. When this value has
     * reached
     * an operation, everything authored without knowing the operation has been
     * applied. {@link Long#MAX_VALUE} if there are no other devices.
     */
    public final long acknowledgedByAll(ParticipantId author) {
        return participantStore.acknowledgedByOthers(author, author);
    }

    /**
     * Adds checks for the part of the state defined by the subclass, which has been
     * received as snapshot from another device. They have to ensure that the state
     * can be used, and further operations can be applied, without causing an
     * exception. The format of the keys and values has been checked before.
     */
    protected abstract void addChecks(List<StateCheck<?>> checks);

    /**
     * Has to restore those values of the state which are not contained in a tree,
     * after a snapshot has been received.
     */
    protected abstract void restoreDerivedValues();

    /**
     * The data parts an operation of the subclass must have, as described in its fields. They
     * are added to the operation when recording it, see {@link #expectedParts}. An operation
     * with others has no effect.
     *
     * @throws IllegalArgumentException if the operation or a description is
     *                                  malformed
     */
    protected abstract List<DataPart> dataParts(ByteString data);

    /**
     * The data parts of any operation. An operation of another device with others is not
     * accepted, as they would not be covered by its signature. Independent of the kind of the
     * operation, which can be unknown to this version of the application.
     *
     * @throws IllegalArgumentException if the operation is malformed
     */
    static List<DataPart> expectedParts(ByteString data) {
        try {
            return OperationPartsProto.parseFrom(data).getPartsList().stream().map(DataPart::fromProto).toList();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed operation", e);
        }
    }

    /** @param data an operation of the subclass, converted to the latest format */
    private boolean hasDescribedParts(ByteString data, List<DataPart> parts) {
        try {
            return dataParts(data).equals(parts);
        } catch (IllegalArgumentException e) {
            return false; // malformed
        }
    }

    /**
     * Whether operations authored on behalf of the given profile are received from
     * other devices at all. If yes, but the profile may not make a change, the operation
     * has to be ignored when applying it.
     */
    protected abstract boolean acceptsOperationsOf(ProfileId profile);

    /**
     * The profile signing the operations of this device which are not caused by a
     * certain
     * profile, such as acknowledgments.
     *
     * @throws IllegalStateException if there is none
     */
    protected abstract ProfileId defaultProfile();

    /**
     * The access key of a profile of this device, {@code null} if it is not available anymore.
     */
    protected abstract PrivKey accessKey(ProfileId profile);

    // ------------------------------------------------------------------
    // Loading and saving
    // ------------------------------------------------------------------

    /**
     * Creates a block referencing the current state. The block is not written to
     * the storage.
     */
    final S currentState() {
        S state = createStateBlock();
        // private members are not accessible using the type variable
        StateBlock<S> common = state;
        participantStore.save(common.participantStore);
        return state;
    }

    /** Replaces the current state with the one referenced by the block. */
    final void setCurrentState(S state) {
        StateBlock<S> common = state;
        participantStore.load(common.participantStore);
        loadState(state);
    }

    /**
     * Sets up a new unit: the clock is set to 1, and the initial snapshot is
     * created. Unless joining, this device is added as the first active one.
     *
     * @param joining    see {@link #isJoining()}
     * @param deviceName the name of this device shown to the user, not used if joining
     */
    protected final void initialize(boolean joining, String deviceName) {
        this.joining = joining;
        clock = 1;
        snapshotTree.put(INITIAL_SNAPSHOT, storage.writeNewBlock(currentState()));
        changed = true;
        if (!joining)
            recordCommon(ParticipantStore.participantAddOperation(participantId, deviceName, defaultProfile(),
                    supportedVersion));
    }

    /** The participant id contained in the root block of a unit. */
    protected static ParticipantId participantId(Slots slots) {
        return ParticipantId.fromBytes(slots.participantId.value);
    }

    protected final void load(Slots slots) {
        operations.log.setRootOffset(slots.operations.blockOffset);
        operations.receiveStates.rootOffset = slots.receiveStates.blockOffset;
        previousIds.rootOffset = slots.previousIds.blockOffset;
        receivedClocks.rootOffset = slots.receivedClocks.blockOffset;
        truncatedClocks.rootOffset = slots.truncatedClocks.blockOffset;
        snapshotTree.rootOffset = slots.snapshotTree.blockOffset;
        operationsSinceSnapshot = slots.operationsSinceSnapshot.value;
        shortParticipantIds.forward.rootOffset = slots.shortParticipantIds.blockOffset;
        shortParticipantIds.reverse.rootOffset = slots.shortParticipantIdsReverse.blockOffset;
        shortParticipantIds.lastShortParticipantId = slots.lastShortParticipantId.value;
        clock = slots.clock.value;
        guidCounter = slots.guidCounter.value;
        joining = slots.joining.value;
        activatedVersion = slots.activatedVersion.value;
        try {
            joinState = JoinStateProto.parseFrom(slots.joinState.value);
            joinSupplier = JoinSupplierProto.parseFrom(slots.joinSupplier.value);
            exclusion = ExclusionProto.parseFrom(slots.exclusion.value);
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("Invalid stored object", e);
        }
        setCurrentState(storage.readBlock(slots.currentState.blockOffset, stateType.blockType));
    }

    /**
     * Sets the slots to the current values of this unit. Also writes the block
     * containing the current state, which is referenced by one of the slots.
     */
    private void fillCommonSlots(Slots slots) {
        slots.operations.blockOffset = operations.log.rootOffset();
        slots.receiveStates.blockOffset = operations.receiveStates.rootOffset;
        slots.previousIds.blockOffset = previousIds.rootOffset;
        slots.receivedClocks.blockOffset = receivedClocks.rootOffset;
        slots.truncatedClocks.blockOffset = truncatedClocks.rootOffset;
        slots.snapshotTree.blockOffset = snapshotTree.rootOffset;
        slots.operationsSinceSnapshot.value = operationsSinceSnapshot;
        slots.currentState.blockOffset = storage.writeNewBlock(currentState());
        slots.shortParticipantIds.blockOffset = shortParticipantIds.forward.rootOffset;
        slots.shortParticipantIdsReverse.blockOffset = shortParticipantIds.reverse.rootOffset;
        slots.lastShortParticipantId.value = shortParticipantIds.lastShortParticipantId;
        slots.participantId.value = participantId.bytes();
        slots.clock.value = clock;
        slots.guidCounter.value = guidCounter;
        slots.joining.value = joining;
        slots.activatedVersion.value = activatedVersion;
        slots.exclusion.value = exclusion.toByteArray();
        slots.joinState.value = joinState.toByteArray();
        slots.joinSupplier.value = joinSupplier.toByteArray();
        // the block written above references the state now
        releaseCurrentStateBlock();
    }

    /**
     * Creates the root block of the unit, fills it and writes it to the storage.
     *
     * <p>
     * The root block is defined by the subclass, but contains the {@link Slots} of
     * this class. The subclass has to pass them to {@code fillCommonSlots}, and to
     * fill all other slots itself.
     *
     * @param fillCommonSlots sets the values of the {@link Slots} passed to it. Has
     *                        to be called exactly once, before writing the block.
     * @return the offset of the block written
     */
    protected abstract long writeRootBlock(Consumer<Slots> fillCommonSlots);

    @Override
    public final boolean hasUnsavedChanges() {
        return changed || shortParticipantIds.changed;
    }

    @Override
    public final Optional<Long> save(SaveArgs args) {
        if (!hasUnsavedChanges())
            return Optional.empty();
        long offset = writeRootBlock(this::fillCommonSlots);
        changed = false;
        shortParticipantIds.changed = false;
        return Optional.of(offset);
    }

    /** Has to be called after a modification which is not recorded as operation. */
    public final void markChanged() {
        changed = true;
    }

    // ------------------------------------------------------------------
    // Versions
    // ------------------------------------------------------------------

    /**
     * Determines which operations can be used at the moment. Increases on all devices at the
     * same position once all of them support a later version, see
     * {@code doc/core-concepts.md#versions}. An operation must not use anything introduced by a
     * later version.
     */
    public final int unitVersion() {
        return participantStore.unitVersion();
    }

    /** The highest unit version this device supports. */
    public final int supportedVersion() {
        return supportedVersion;
    }

    /**
     * The version this device has told the others to support. Later than the one supported if
     * the application was downgraded.
     */
    public final int announcedVersion() {
        return participantStore.supportedVersion(participantId);
    }

    /** For tests, which have to simulate devices of different versions. */
    final void simulateVersion(int version, OperationConverter converter) {
        supportedVersion = version;
        this.converter = converter;
    }

    /**
     * Whether this device receives nothing until the application is updated. A version it does
     * not support has been activated by another device. Its own changes are still sent. Nothing
     * may be deleted based on what the other devices have, as this is not known anymore.
     */
    public final boolean isPaused() {
        return activatedVersion > supportedVersion;
    }

    /**
     * Whether the application has to be updated: the unit {@link #isPaused() is paused}, or
     * this device has been removed and cannot join again before.
     */
    public final boolean isUpdateRequired() {
        return isPaused() || isExcluded() && !supports(exclusion.getRequirement());
    }

    /** For tests. */
    final void simulatePause(int version) {
        activatedVersion = version;
        changed = true;
    }

    /**
     * The operation activating the version this device does not support, {@code null} if the
     * unit is not paused. It has been received, but is not merged, and neither are the later
     * operations of other devices received. Merging an earlier operation can show that it has no
     * effect, for example as its author was not a manager anymore.
     */
    final TimestampP2P pausedAt() {
        if (!isPaused())
            return null;
        for (var entry : operations.receiveStates) {
            if (isWaiting(entry.value))
                return entry.key;
        }
        return null;
    }

    /** Whether an operation can only be merged after an update. */
    private boolean isWaiting(OperationReceiveStateProto state) {
        return state.getRequiredVersion() > supportedVersion;
    }

    /**
     * Whether an operation activates a version this device does not support, provided that its
     * author may do this. This is only known once all operations before have been merged.
     */
    final boolean isUnsupportedActivation(ByteString data) {
        return activatedVersion(commonOperation(data)) > supportedVersion;
    }

    private static int activatedVersion(CommonOperationProto common) {
        return common == null ? 0 : common.getVersionActivate().getUnitVersion();
    }

    /**
     * Whether the application has been updated since this device announced which version it
     * supports.
     */
    public final boolean needsVersionAnnouncement() {
        return !joining && !isExcluded() && participantStore.isActive(participantId)
                && announcedVersion() < supportedVersion;
    }

    /** See {@link #needsVersionAnnouncement()}. */
    public final void announceVersion() {
        recordCommon(ParticipantStore.participantVersionOperation(supportedVersion));
    }

    /**
     * Activates a version although not all devices support it. Those pause the unit until they
     * are updated, see {@link #isPaused()}. Cannot be undone.
     *
     * @param profile the owner of the unit, or a manager if it is shared
     */
    public final void activateVersion(int version, ProfileId profile) {
        if (!canActivateVersion(version, profile))
            throw new IllegalArgumentException("The version " + version + " cannot be activated");
        recordCommon(ParticipantStore.versionActivateOperation(version), profile);
    }

    /** See {@link #activateVersion}. False if the version is active already. */
    public final boolean canActivateVersion(int version, ProfileId profile) {
        return version > unitVersion() && version <= supportedVersion && version <= announcedVersion()
                && !joining && !hasLeft() && !isExcluded() && participantStore.isActive(participantId)
                && accessKey(profile) != null
                && isEffective(participantId, profile, ParticipantStore.versionActivateOperation(version));
    }

    /**
     * The devices which prevent a unit version from becoming active, as they do not support it.
     * Includes devices being removed, as their operations can still arrive.
     */
    public final List<Participant> devicesNotSupporting(int version) {
        var awaited = new HashSet<>(participantStore.awaited());
        return participants().stream().filter(participant -> awaited.contains(participant.id())
                && participantStore.supportedVersion(participant.id()) < version).toList();
    }

    /**
     * What another device has to support to join using this one. It would otherwise either not
     * understand the state or the operations, or its addition would have no effect.
     */
    final UnitRequirementProto requirement() {
        return UnitRequirementProto.newBuilder()
                .setUnitVersion(Math.max(unitVersion(), announcedVersion()))
                .setStateFormat(type.stateFormat).build();
    }

    /** Whether this device meets the {@link #requirement()} of another one. */
    final boolean supports(UnitRequirementProto requirement) {
        return isMet(requirement, supportedVersion, type.stateFormat);
    }

    static boolean isMet(UnitRequirementProto requirement, int supportedVersion, int stateFormat) {
        return requirement.getUnitVersion() <= supportedVersion && requirement.getStateFormat() <= stateFormat;
    }

    /** The unit version when the operation was authored. */
    private static int authoredVersion(ByteString data) {
        try {
            return Math.max(1, UnitOperationProto.parseFrom(data).getUnitVersion());
        } catch (InvalidProtocolBufferException e) {
            return 1;
        }
    }

    /** Adds the fields common to all units to a new operation. */
    private ByteString withCommonFields(ByteString data, List<DataPart> parts) {
        if (unitVersion() == 1 && parts.isEmpty())
            return data;
        try {
            // the fields of the subclass are kept as unknown fields
            var operation = UnitOperationProto.parseFrom(data).toBuilder();
            if (unitVersion() > 1)
                operation.setUnitVersion(unitVersion());
            parts.forEach(part -> operation.addParts(part.toProto()));
            return operation.build().toByteString();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed operation", e);
        }
    }

    // ------------------------------------------------------------------
    // Joining
    // ------------------------------------------------------------------

    /**
     * Whether the unit exists on other devices, but its snapshot and the later
     * operations have not been retrieved and merged yet. Until then, its state is
     * incomplete: it must only
     * be used to receive and merge operations, and no local operations can be
     * recorded.
     */
    public final boolean isJoining() {
        return joining;
    }

    /**
     * Has to be called once all operations of another device have been merged,
     * including the one adding this device to the active ones.
     */
    public final void completeJoining() {
        if (!participantStore.isActive(participantId))
            throw new IllegalStateException("This device has not been added to the sync unit");
        joining = false;
        joinState = JoinStateProto.getDefaultInstance();
        joinSupplier = JoinSupplierProto.getDefaultInstance();
        changed = true;
        advanceBaseSnapshot();
    }

    /**
     * Adds a joining device to the active ones, unless it has been added before. Has
     * to be called before sending the snapshot or any operations to it. This way,
     * every device which
     * knows that the joining device has received an operation also waits for its
     * acknowledgments.
     *
     * @param deviceName the name of the device shown to the user
     * @param profile    one of the profiles of the device which may access the unit. The
     *                   device adds the others itself.
     * @param version    the highest unit version the device supports
     * @throws IllegalArgumentException if the name is too long, or the device does not support
     *                                  the version required, see {@link #requirement()}
     */
    public final void addParticipant(ParticipantId participant, String deviceName, ProfileId profile, int version) {
        if (participantStore.contains(participant))
            return;
        var operation = ParticipantStore.participantAddOperation(participant, deviceName, profile, version);
        if (version < requirement().getUnitVersion())
            throw new IllegalArgumentException("The device does not support the version " + requirement());
        // the more the snapshot contains, the fewer operations have to be transferred
        advanceBaseSnapshot();
        recordCommon(operation);
    }

    /**
     * Allows sending the base snapshot to a joining device. It is not replaced until
     * the reader is closed.
     */
    final SnapshotReader openBaseSnapshot() {
        TimestampP2P base = baseSnapshot();
        var clocks = new HashMap<ParticipantId, Long>();
        receivedClocks.forEach((author, clock) -> {
            // no operation before the base can arrive anymore
            long limit = Math.min(clock, highestClock(author, base));
            if (limit > 0)
                clocks.put(author, limit);
        });
        var id = SnapshotIdProto.newBuilder().setTimestamp(base.toProto())
                .setParticipantId(ByteString.copyFrom(participantId.bytes())).build();
        S state = readSnapshot(base);
        StateBlock<S> common = state;
        var trees = state.trees(storage);
        snapshotReaders.incrementAndGet();
        return new SnapshotReader(id, common.participantStore.unitVersion.value, clocks, shortParticipantIds, trees, snapshotReaders::decrementAndGet);
    }

    /** The highest clock value of an author which is not after the timestamp. */
    private static long highestClock(ParticipantId author, TimestampP2P timestamp) {
        return author.compareTo(timestamp.participantId()) <= 0 ? timestamp.counter() : timestamp.counter() - 1;
    }

    /** What a joining unit has received so far. */
    final JoinStateProto joinState() {
        return joinState;
    }

    /**
     * The device which has added this one, and supplies the snapshot and the later
     * operations until the unit is available. The peer id is empty if there is none
     * yet.
     *
     * <p>
     * No other device is used while joining. The others might not know this device yet.
     * They would not wait for its acknowledgments, so they could have removed
     * operations it is missing. But they can only have removed operations which the
     * supplier had when it added this device. Therefore, nothing is missing once
     * everything has been retrieved from the supplier.
     */
    public final JoinSupplierProto joinSupplier() {
        return joinSupplier;
    }

    /**
     * Allows joining using another device than the {@link #joinSupplier()}. What has
     * been received is only discarded once another one sends a snapshot, so joining
     * continues if the supplier returns first.
     */
    public final void allowOtherSupplier() {
        if (joinSupplier.getPeerId().isEmpty())
            return;
        joinSupplier = joinSupplier.toBuilder().setSwitchAllowed(true).build();
        changed = true;
    }

    /**
     * Has to be called when joining continues with the same supplier.
     */
    final void continueWithSupplier() {
        joinSupplier = joinSupplier.toBuilder().clearSwitchAllowed().build();
        changed = true;
    }

    /**
     * Prepares for receiving a snapshot from the beginning. Discards everything
     * received before, also from another device. The state remains incomplete until
     * {@link #completeSnapshot} is called.
     *
     * @param unitVersion see {@link SnapshotReader#unitVersion}
     */
    final void startSnapshot(SnapshotIdProto id, int unitVersion, JoinSupplierProto supplier) {
        discardJoining();
        participantStore.setUnitVersion(unitVersion);
        joinState = JoinStateProto.newBuilder().setSnapshot(id).build();
        joinSupplier = supplier.toBuilder().addAllPreviousProfiles(joinSupplier.getPreviousProfilesList()).build();
    }

    /**
     * Discards everything received while joining, including a complete snapshot and
     * the later operations. Afterwards, any device can supply the unit.
     */
    final void discardJoining() {
        if (!joining)
            throw new IllegalStateException("The unit is not being joined");
        changed = true;
        activeMerger = null;
        operations.log.setRootOffset(0);
        operations.receiveStates.rootOffset = 0;
        activatedVersion = 0;
        receivedClocks.rootOffset = 0;
        truncatedClocks.rootOffset = 0;
        snapshotTree.rootOffset = 0;
        operationsSinceSnapshot = 0;
        lastApplied = null;
        shortParticipantIds.clear();
        setCurrentState(stateType.blockType.newInstance());
        snapshotTree.put(INITIAL_SNAPSHOT, storage.writeNewBlock(currentState()));
        joinState = JoinStateProto.getDefaultInstance();
        joinSupplier = JoinSupplierProto.newBuilder().addAllPreviousProfiles(joinSupplier.getPreviousProfilesList())
                .build();
    }

    /**
     * The trees contained in a snapshot. Must only be used to check the format of
     * the data received.
     */
    final List<SerializedTree> snapshotTrees() {
        var result = new ArrayList<SerializedTree>();
        result.add(shortParticipantIds.serializedTree());
        result.addAll(currentState().trees(storage));
        return result;
    }

    /**
     * Adds the next chunks of the snapshot. The caller has to verify that they are
     * in order, and can be written to the {@link #snapshotTrees()}.
     */
    final void receiveSnapshot(List<SnapshotChunkProto> chunks) {
        if (!joining || !joinState.hasSnapshot())
            throw new IllegalStateException("No snapshot is being received");
        changed = true;
        S state = currentState();
        var trees = state.trees(storage);
        for (int i = 0; i < chunks.size(); i++) {
            var chunk = chunks.get(i);
            // written at once, so large data is stored with fewer references
            var data = chunk.getData();
            while (!chunks.get(i).getLastOfPart() && i + 1 < chunks.size())
                data = data.concat(chunks.get(++i).getData());
            byte[] key = chunk.getKey().toByteArray();
            if (chunk.getTree() == 0)
                shortParticipantIds.add(key, data.toByteArray());
            else
                trees.get(chunk.getTree() - 1).write(key, chunk.getPart(), chunk.getOffset(), data.toByteArray());
        }
        setCurrentState(state);
        joinState = joinState.toBuilder().setPosition(SnapshotReader.positionAfter(chunks.get(chunks.size() - 1)))
                .build();
    }

    /**
     * The checks to be made after receiving all chunks, before calling
     * {@link #completeSnapshot}.
     *
     * @param clocks see {@link SnapshotReader#clocks}
     */
    final List<StateCheck<?>> snapshotChecks(Map<ParticipantId, Long> clocks) {
        var result = new ArrayList<StateCheck<?>>();
        shortParticipantIds.addChecks(result);
        participantStore.addChecks(result, clocks);
        addChecks(result);
        return result;
    }

    /**
     * Whether a snapshot and its clocks received from another device are acceptable.
     */
    static boolean isValidSnapshot(TimestampP2P timestamp, Map<ParticipantId, Long> clocks) {
        return (timestamp.equals(INITIAL_SNAPSHOT) || timestamp.counter() >= 1)
                && timestamp.counter() <= MAX_CLOCK
                && clocks.values().stream().allMatch(clock -> clock >= 1 && clock <= timestamp.counter());
    }

    /**
     * Uses the snapshot received as base snapshot. Afterwards, the later operations
     * can be received.
     *
     * @param clocks see {@link SnapshotReader#clocks}
     */
    final void completeSnapshot(TimestampP2P timestamp, Map<ParticipantId, Long> clocks) {
        if (!joining || !joinState.hasSnapshot())
            throw new IllegalStateException("No snapshot is being received");
        changed = true;
        restoreDerivedValues();
        clocks.forEach(receivedClocks::put);
        // Only their effect is known, so they cannot be sent to other devices. The clocks
        // of the snapshot can be higher than the last operation. Using them would
        // reject
        // requests of devices which are not missing anything.
        participantStore.lastClocks().forEach(truncatedClocks::put);
        clock = Math.max(clock, timestamp.counter());
        snapshotTree.remove(INITIAL_SNAPSHOT);
        createSnapshot(timestamp);
        lastApplied = timestamp;
        joinState = JoinStateProto.newBuilder().setSnapshotReceived(true).build();
    }

    // ------------------------------------------------------------------
    // Leaving and removing devices
    // ------------------------------------------------------------------

    /** Whether there are active devices besides this one. */
    public final boolean hasOtherParticipants() {
        return participantStore.active().stream().anyMatch(device -> !device.equals(participantId));
    }

    /**
     * Records that this device does not take part in the unit anymore. Nothing can be
     * recorded afterwards. The unit has to be kept until another device has received
     * the operation.
     */
    public final void leave() {
        recordCommon(ParticipantStore.participantLeaveOperation());
    }

    /** See {@link #leave()}. */
    public final boolean hasLeft() {
        return !joining && participantStore.hasLeft(participantId);
    }

    /**
     * Removes the participant of a device which has been lost, so the others do not
     * wait for its acknowledgments anymore. If the device returns, it has to join
     * again as a new participant.
     */
    public final void removeParticipant(ParticipantId participant, ProfileId profile) {
        if (participant.equals(participantId) || !participantStore.isActive(participant))
            throw new IllegalArgumentException("Not another active device: " + participant);
        recordCommon(ParticipantStore.participantRemoveOperation(participant), profile);
    }

    /**
     * Whether a profile of this device may rename and remove a device of the unit.
     */
    public final boolean canChangeParticipant(ParticipantId participant, ProfileId profile) {
        return isEffective(participantId, profile, ParticipantStore.participantRemoveOperation(participant));
    }

    /**
     * Changes the name of any device of the unit. The latest change wins.
     *
     * @throws IllegalArgumentException if the device does not exist, or the name is
     *                                  blank or too long
     */
    public final void renameParticipant(ParticipantId participant, String name, ProfileId profile) {
        if (!participantStore.contains(participant))
            throw new IllegalArgumentException("Unknown device: " + participant);
        recordCommon(ParticipantStore.participantRenameOperation(participant, name), profile);
    }

    /** Whether a device takes part, thus has neither left nor is being removed. */
    public final boolean isActive(ParticipantId participant) {
        return participantStore.isActive(participant);
    }

    /** The participants which are active or being removed. */
    public final List<Participant> participants() {
        return participantStore.list(participantId);
    }

    /** Whether a device has been removed by another one, instead of leaving. */
    public final boolean isRemoved(ParticipantId participant) {
        return participantStore.isRemoved(participant);
    }

    /**
     * Whether this device has received an operation removing it. It has to join again
     * then.
     */
    protected final boolean isRemoved() {
        return participantStore.isRemoved(participantId);
    }

    // ------------------------------------------------------------------
    // Profiles
    // ------------------------------------------------------------------

    /** The profiles of a device which take part in the unit. */
    public final Set<ProfileId> participantProfiles(ParticipantId participant) {
        return participantStore.profiles(participant);
    }

    /** Adds a profile of this device, which may access the unit. */
    public final void addParticipantProfile(ProfileId profile) {
        recordCommon(ParticipantStore.participantProfileAddOperation(), profile);
    }

    /**
     * Records that a profile of this device does not take part in the unit anymore.
     * There
     * has to be another one.
     */
    public final void removeParticipantProfile(ProfileId profile) {
        recordCommon(ParticipantStore.participantProfileRemoveOperation(profile));
    }

    /** Whether there is an active device with another profile. */
    protected final boolean hasOtherParticipantProfiles(ProfileId profile) {
        return participantStore.hasOtherProfiles(profile);
    }

    /** See {@link ParticipantStore#removeProfile(TimestampP2P, ProfileId)}. */
    protected final void removeProfileParticipants(TimestampP2P timestamp, ProfileId profile) {
        participantStore.removeProfile(timestamp, profile);
    }

    /**
     * The profiles which may access the unit, and those of the devices being removed. They
     * could have removed the author of the removal before, and only their devices
     * have
     * this operation. Operations made after the removal are not applied.
     */
    protected final Set<ProfileId> accessProfilesAndRemoved() {
        var result = new HashSet<>(accessProfiles());
        result.addAll(participantStore.profilesOfRemoving());
        return result;
    }

    /**
     * The profiles which may not access this unit anymore. Their devices can be told that
     * they have been removed.
     */
    final Set<ProfileId> formerProfiles() {
        var result = participantStore.profilesOfInactive();
        result.removeAll(accessProfiles());
        return result;
    }

    /**
     * Whether this device has been removed and does not take part anymore. The data
     * is
     * kept, but not synchronized, and nothing can be recorded. Either no profile of
     * this device may access the unit, or see {@link #isAccessRestored()}. If a profile
     * has access, this device joins again. The changes nobody has received are lost
     * then, see {@link #needsReplacementConfirmation()}.
     */
    public final boolean isExcluded() {
        return exclusion.getExcluded();
    }

    /** See {@link #isExcluded()}. */
    final void exclude() {
        if (!isExcluded())
            setExclusion(ExclusionProto.newBuilder().setExcluded(true).build());
    }

    final ExclusionProto exclusion() {
        return exclusion;
    }

    final void setExclusion(ExclusionProto exclusion) {
        this.exclusion = exclusion;
        changed = true;
    }

    /**
     * The {@link #exclusion()} after another device has answered a request of this
     * excluded one. The default instance if the removal of this device has been
     * canceled.
     */
    final ExclusionProto exclusionAfter(SyncResult result) {
        if (result.status() == SyncResult.Status.COMPLETED && isRemovalCanceled())
            return ExclusionProto.getDefaultInstance();
        boolean canRejoin = canRejoin(result);
        var removal = result.removal();
        if (removal == null) {
            if (!canRejoin)
                return withRequirement(exclusion.toBuilder(), result).build();
            // not known what the others have received
            removal = new SyncResult.Removal(participantStore.removals().get(participantId), 0, false,
                    Set.of());
        }
        var updated = withRequirement(exclusion.toBuilder(), result).setAccessRestored(canRejoin);
        // otherwise, the operations have been removed from the log
        if (!exclusion.getCompleted()) {
            if (removal.removedBy() != null)
                updated.setRemovedBy(removal.removedBy().toProto());
            updated.setUnpublishedChanges(hasUnpublishedChanges(removal) || hasOnlyCopies(removal.removed()));
            updated.setCompleted(removal.completed() && !canMerge() && snapshotReaders.get() == 0);
        }
        return updated.build();
    }

    private static ExclusionProto.Builder withRequirement(ExclusionProto.Builder exclusion, SyncResult result) {
        return result.requirement() == null ? exclusion : exclusion.setRequirement(result.requirement());
    }

    /**
     * Whether this device can currently not join again using the device which has answered a
     * request, as the application has to be updated before, or it is not known whether it has
     * to. This device would lose its data otherwise.
     */
    final boolean isOutdated(SyncResult result) {
        return result.requirement() == null || !supports(result.requirement());
    }

    /**
     * Whether this device has been removed, but can join again using the device which
     * has answered a request: a profile of this device may access the unit.
     */
    final boolean canRejoin(SyncResult result) {
        return switch (result.status()) {
            case PARTICIPANT_REMOVED -> true;
            // the other device does not know about the removal
            case COMPLETED, TRUNCATED, UPDATE_REQUIRED -> isRemoved() && !isExcludedByState();
            default -> false;
        };
    }

    /**
     * Whether an earlier operation has removed the author of the removal of this
     * device.
     */
    private boolean isRemovalCanceled() {
        if (exclusion.getCompleted() || !participantStore.isActive(participantId)
                || accessProfiles().stream().allMatch(profile -> accessKey(profile) == null))
            return false;
        // Excluded because of its own state, which has changed. If the access is
        // restored, this device has been added by a removed one instead
        if (!exclusion.hasRemovedBy())
            return !exclusion.getAccessRestored();
        TimestampP2P removal = TimestampP2P.fromProto(exclusion.getRemovedBy());
        TimestampP2P earlier = participantStore.removals().get(removal.participantId());
        return earlier != null && earlier.compareTo(removal) < 0;
    }

    /**
     * Whether this device has made changes which have no effect on the other devices:
     * they have not received them, or they were made after the removal.
     */
    private boolean hasUnpublishedChanges(SyncResult.Removal removal) {
        TimestampP2P last = new TimestampP2P(removal.receivedClock(), participantId);
        if (removal.removedBy() != null && removal.removedBy().compareTo(last) < 0)
            last = removal.removedBy();
        for (var key = operations.log.higherKey(last); key != null; key = operations.log.higherKey(key)) {
            if (key.participantId().equals(participantId) && commonOperation(operations.get(key).getData()) == null)
                return true;
        }
        return false;
    }

    /**
     * Whether the user has to agree before this excluded device joins again, since
     * the changes nobody has received are lost.
     */
    public final boolean needsReplacementConfirmation() {
        return isExcluded() && exclusion.getUnpublishedChanges() && !exclusion.getReplacementConfirmed();
    }

    /**
     * Whether a profile of this excluded device may access the unit: the profile got access
     * again, or only the device has been removed.
     */
    public final boolean isAccessRestored() {
        return isExcluded() && exclusion.getAccessRestored();
    }

    /**
     * Agrees to lose the changes nobody has received, see
     * {@link #needsReplacementConfirmation()}.
     */
    public final void confirmReplacement() {
        if (needsReplacementConfirmation())
            setExclusion(exclusion.toBuilder().setReplacementConfirmed(true).build());
    }

    /**
     * Whether there is anything but the current state, although the removal of this
     * device has been completed.
     */
    final boolean hasObsoleteHistory() {
        return exclusion.getCompleted() && (operations.log.higherKey(null) != null
                || !baseSnapshot().equals(snapshotTree.lastEntry().key));
    }

    /**
     * Removes all operations and snapshots, and only keeps the current state. Works
     * in steps like {@link #truncate}, and has to be called until it returns false.
     *
     * @param maxOperations how many operations to remove
     */
    final boolean removeObsoleteHistory(int maxOperations) {
        if (!hasObsoleteHistory())
            return false;
        changed = true;
        TimestampP2P last = lastApplied();
        if (!snapshotTree.contains(last))
            createSnapshot(last);
        for (var older = snapshotTree.lowerEntry(last); older != null; older = snapshotTree.lowerEntry(last))
            snapshotTree.remove(older.key);
        incompleteOperations().keySet().forEach(operations::discardReceive);
        for (var waiting = pausedAt(); waiting != null; waiting = pausedAt())
            operations.receiveStates.remove(waiting); // the operation itself is removed below
        activatedVersion = 0;
        for (int i = 0; i < maxOperations; i++) {
            TimestampP2P next = operations.log.higherKey(null);
            if (next == null)
                return false;
            operations.log.remove(next);
            truncatedClocks.put(next.participantId(), next.counter());
        }
        return true;
    }

    /**
     * Whether this device has been removed because none of its profiles may access the
     * unit anymore, according to the current state.
     */
    final boolean isExcludedByState() {
        return isRemoved() && accessProfiles().stream().allMatch(profile -> accessKey(profile) == null);
    }

    /** Whether operations can be exchanged with another device. */
    enum PeerStatus {
        ACCEPTED,
        /** The other device has been removed, or possibly added by a removed one. */
        REMOVED,
        /**
         * The other device has removed the one which removed it before. But the removal
         * has
         * been completed on this device, so its operations cannot be merged anymore.
         */
        CONFLICT
    }

    /**
     * Whether operations can be exchanged with another device. If a removed device
     * could
     * pass on further operations, not all devices would receive them.
     *
     * @param participant the other device, {@code null} if not known
     * @param clocks      what the other device has
     * @param removals    see {@link ParticipantStore#removals()}, of the other device
     */
    final PeerStatus peerStatus(ParticipantId participant, Map<ParticipantId, Long> clocks,
            Map<ParticipantId, TimestampP2P> removals) {
        if (participant != null && participantStore.contains(participant)) {
            if (participantStore.isActive(participant))
                return PeerStatus.ACCEPTED;
            TimestampP2P removal = participantStore.removals().get(participant);
            TimestampP2P earlier = removal == null ? null : removals.get(removal.participantId());
            if (earlier == null || earlier.compareTo(removal) > 0)
                return PeerStatus.REMOVED;
            // The author of the removal had been removed before, so the removal has no
            // effect once the operations of the other device have been merged
            return participantStore.removing().contains(participant) ? PeerStatus.ACCEPTED : PeerStatus.CONFLICT;
        }
        // An unknown device is usually a new one. But it could also have been added by a
        // removed device, and then has operations of this one nobody else has. If it was
        // added before the removal, it joins again unnecessarily.
        return hasMoreOperations(clocks, participantStore::isRemoved) ? PeerStatus.REMOVED : PeerStatus.ACCEPTED;
    }

    private boolean hasMoreOperations(Map<ParticipantId, Long> clocks, Predicate<ParticipantId> authors) {
        return clocks.entrySet().stream()
                .anyMatch(entry -> entry.getValue() > receivedClock(entry.getKey()) && authors.test(entry.getKey()));
    }

    /**
     * Whether another device has been removed and its operations cannot be merged
     * anymore, see {@link #peerStatus}.
     */
    final boolean isRemovalCompleted(ParticipantId participant, Map<ParticipantId, Long> clocks) {
        if (participant != null && participantStore.contains(participant))
            return isRemovalCompleted(participant);
        return hasMoreOperations(clocks, this::isRemovalCompleted);
    }

    private boolean isRemovalCompleted(ParticipantId participant) {
        return participantStore.isRemoved(participant) && !participantStore.removing().contains(participant);
    }

    /**
     * Whether this device has to join again after another one has refused it. Nothing
     * is lost if this device has still been waiting for the other one: this device only
     * removes operations from its log which the other one has acknowledged.
     *
     * <p>
     * Otherwise, both have been removed by the devices on the other side. Then the
     * side with the first removal remains, so not all of them join again.
     *
     * @param participant the other device
     * @param clocks      what the other device has
     * @param removals    see {@link ParticipantStore#removals()}, of the other device
     * @param completed   {@link #isRemovalCompleted} for this device, as seen by the
     *                    other one
     */
    final boolean hasToRejoin(ParticipantId participant, Map<ParticipantId, Long> clocks,
            Map<ParticipantId, TimestampP2P> removals,
            boolean completed) {
        if (!isRemovalCompleted(participant, clocks))
            return true;
        if (!completed)
            return false; // the other device will join again
        var own = participantStore.removals().values();
        var others = removals.values();
        var all = new ArrayList<>(own);
        all.addAll(others);
        return all.stream().filter(removal -> !own.contains(removal) || !others.contains(removal))
                .min(Comparator.naturalOrder()).map(others::contains).orElse(true);
    }

    /**
     * Whether the removal of a profile of this device, reported by another device, remains
     * effective. Otherwise, this device has removed the author of the removal before.
     * The other device then retrieves this operation from this device. Or this device has
     * joined again, and the other one does not know it yet.
     *
     * @param removals  see {@link ParticipantStore#removals()}, of the other device
     * @param completed see {@link #hasToRejoin}
     */
    final boolean isRemovalEffective(Map<ParticipantId, TimestampP2P> removals, boolean completed) {
        TimestampP2P removal = removals.get(participantId);
        if (removal == null)
            return !participantStore.isActive(participantId);
        if (completed)
            return true;
        TimestampP2P earlier = participantStore.removals().get(removal.participantId());
        return earlier == null || earlier.compareTo(removal) > 0;
    }

    /**
     * Prepares joining again after this device has been removed. Has to be called for
     * a new unit. The changes of this device nobody has received are lost.
     *
     * @param previous the unit used so far
     * @param supplier the device which has reported the removal. Others might not
     *                 know it yet. Only required as supplier if it is accepted, see
     *                 {@link #supplyingProfiles()}. Otherwise, joining would never
     *                 complete, so any accepted device can be used.
     * @param hosted   the profiles hosted by this device
     */
    public final void rejoin(OperationBasedSyncUnit<?> previous, ByteString supplier, Set<ProfileId> hosted) {
        if (!joining)
            throw new IllegalStateException("The unit is not being joined");
        changed = true;
        previous.previousIds.forEach(previousIds::put);
        previousIds.put(previous.participantId, 0L);
        // Removed profiles are not included, as they must not supply the new state
        var profiles = previous.isJoining() ? previous.supplyingProfiles() : previous.accessProfiles();
        joinSupplier = JoinSupplierProto.newBuilder()
                .addAllPreviousProfiles(profiles.stream().sorted().map(ProfileId::toProto).toList()).build();
        // depends on the previous profiles
        if (!Collections.disjoint(supplyingProfiles(), hosted))
            joinSupplier = joinSupplier.toBuilder().setPeerId(supplier).build();
    }

    /**
     * The profiles which had access to the unit before this device was removed and started
     * joining again, see {@link #rejoin}. The state is not known while joining, but
     * the supplier has to host a profile known to have access. Empty if this device is
     * not joining again.
     */
    protected final Set<ProfileId> previousProfiles() {
        return joinSupplier.getPreviousProfilesList().stream().map(ProfileId::fromProto).collect(Collectors.toSet());
    }

    /**
     * A participant id this device does not use anymore, but which is still active. This
     * happens if this device had to join again because it did not agree with the
     * others about the removal of a third one. The others would wait for its
     * acknowledgments forever, so it has to be removed using
     * {@link #removePreviousId}.
     */
    final Optional<ParticipantId> activePreviousId() {
        if (joining || !participantStore.isActive(participantId))
            return Optional.empty();
        for (var entry : previousIds) {
            if (participantStore.isActive(entry.key)
                    && participantProfiles(participantId).stream().anyMatch(profile -> canChangeParticipant(entry.key,
                            profile)))
                return Optional.of(entry.key);
        }
        return Optional.empty();
    }

    /** See {@link #activePreviousId()}. */
    final void removePreviousId(ParticipantId previous) {
        recordCommon(ParticipantStore.participantRemoveOperation(previous));
    }

    // ------------------------------------------------------------------
    // Acknowledgments
    // ------------------------------------------------------------------

    /**
     * Whether operations of other devices have been merged since the last
     * acknowledgment. False while there are operations which are not merged, as the
     * devices which authored them might not be known yet.
     */
    public final boolean needsAcknowledgment() {
        return !joining && participantStore.needsAcknowledgment(participantId) && !canMerge();
    }

    /**
     * Records which operations of other devices this device has. Must only be called if
     * {@link #needsAcknowledgment()} returns true.
     */
    public final void acknowledge(long timeMillis) {
        recordCommon(participantStore.acknowledgeOperation(participantId, timeMillis));
    }

    private void recordCommon(CommonOperationProto operation) {
        // the changes of some profiles can be limited
        recordCommon(operation, participantProfiles(participantId).stream().sorted()
                .filter(profile -> accessKey(profile) != null && isEffective(participantId, profile, operation))
                .findFirst()
                .orElseGet(this::defaultProfile));
    }

    /** @throws IllegalArgumentException if the profile may not do this */
    private void recordCommon(CommonOperationProto operation, ProfileId profile) {
        if (!isEffective(participantId, profile, operation))
            throw new IllegalArgumentException("The profile is not allowed to do this");
        record(UnitOperationProto.newBuilder().setCommon(operation).build().toByteString(), profile);
    }

    /**
     * The operation to be handled by this class, {@code null} if it is one of the
     * subclass or malformed.
     */
    private static CommonOperationProto commonOperation(ByteString data) {
        try {
            var operation = UnitOperationProto.parseFrom(data);
            return operation.hasCommon() ? operation.getCommon() : null;
        } catch (InvalidProtocolBufferException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Local operations
    // ------------------------------------------------------------------

    /** Allocates the id of a new object, such as a contact or a draft. */
    public final FullGuid nextGuid() {
        changed = true;
        return new FullGuid(participantId, ++guidCounter);
    }

    /**
     * Records a new local operation: advances the clock, signs the operation with
     * the access key of the profile, appends it to the operation list and applies it to the
     * current
     * state. As it is later than all complete operations, it can be applied
     * directly. The order relative to operations which are not merged yet is
     * established by merging them, see {@link #startMerge()}.
     */
    protected final void record(ByteString data, ProfileId profile) {
        ByteString completed = withCommonFields(data, List.of());
        OperationList.checkDataSize(completed);
        if (commonOperation(data) == null && !dataParts(data).isEmpty())
            throw new IllegalArgumentException("The data parts of the operation are missing");
        PrivKey key = requireAccessKey(profile);
        TimestampP2P timestamp = nextTimestamp();
        operations.append(timestamp, completed, key);
        applyLocal(timestamp);
    }

    /**
     * Records a new local operation with data parts. For the parameters see
     * {@link OperationList#append(TimestampP2P, ByteString, PrivKey, BlobPartMap, Object, List)}.
     */
    protected final <K> void record(ByteString data, ProfileId profile, BlobPartMap<K> source, K sourceKey) {
        record(data, profile, source, sourceKey, dataParts(data));
    }

    /** @param parts see {@link #dataParts}. Differs in tests only */
    final <K> void record(ByteString data, ProfileId profile, BlobPartMap<K> source, K sourceKey,
            List<DataPart> parts) {
        ByteString completed = withCommonFields(data, parts);
        OperationList.checkDataSize(completed);
        PrivKey key = requireAccessKey(profile);
        TimestampP2P timestamp = nextTimestamp();
        operations.append(timestamp, completed, key, source, sourceKey, parts);
        applyLocal(timestamp);
    }

    private PrivKey requireAccessKey(ProfileId profile) {
        PrivKey key = accessKey(profile);
        if (key == null)
            throw new IllegalStateException("Not a profile of this device: " + profile);
        return key;
    }

    private void applyLocal(TimestampP2P timestamp) {
        applyAndCount(timestamp);
        // a unit with a single device is never merged
        if (operationsSinceSnapshot == 0)
            advanceBaseSnapshot();
    }

    private TimestampP2P nextTimestamp() {
        if (joining)
            throw new IllegalStateException("The device is still joining the sync unit");
        if (hasLeft())
            throw new IllegalStateException("The device has left the sync unit");
        if (isExcluded())
            throw new IllegalStateException(isUpdateRequired()
                    ? "This device has been removed. Update the app to use it again"
                    : "The profiles of this device may not access the sync unit anymore");
        changed = true;
        receivedClocks.put(participantId, ++clock);
        return new TimestampP2P(clock, participantId);
    }

    // ------------------------------------------------------------------
    // Operations of other devices
    // ------------------------------------------------------------------

    /**
     * The clock value up to which all operations of an author are complete, 0 if
     * there are none. See {@link #receivedClocks}.
     */
    public final long receivedClock(ParticipantId author) {
        Long result = receivedClocks.get(author);
        return result == null ? 0 : result;
    }

    /**
     * Adds data of an operation retrieved from another device, see
     * {@link OperationList#receive}. The operations of an author have to be
     * received in order. The next one must only be started after calling
     * {@link #completeReceive} for the previous one.
     *
     * @throws IllegalArgumentException if the data is not expected. Nothing is
     *                                  changed in this
     *                                  case.
     */
    public final void receive(TimestampP2P timestamp, int part, long offset, byte[] data) {
        if (timestamp.counter() < 1 || timestamp.counter() > MAX_CLOCK)
            throw new IllegalArgumentException("Invalid clock value " + timestamp.counter());
        if (timestamp.counter() <= receivedClock(timestamp.participantId()))
            throw new IllegalArgumentException("The operation " + timestamp + " or a later one of the same author"
                    + " has been received already");
        if (timestamp.compareTo(baseSnapshot()) <= 0)
            throw new IllegalArgumentException("The operation " + timestamp + " is not after the base snapshot");
        operations.receive(timestamp, part, offset, data);
        changed = true;
    }

    /**
     * Whether an operation of another device can be received: its clock value is
     * valid, it is after the {@link #baseSnapshot()}, and neither it nor a later
     * operation of the same author is complete.
     */
    public final boolean canReceive(TimestampP2P timestamp) {
        return timestamp.counter() >= 1 && timestamp.counter() <= MAX_CLOCK
                && timestamp.counter() > receivedClock(timestamp.participantId())
                && timestamp.compareTo(baseSnapshot()) > 0;
    }

    /**
     * Marks an operation as complete after all of its data has been received, so it
     * is merged by the current or next merge, see {@link #startMerge()}. The caller
     * has to verify it before, see {@link SignedOperations#verify} and
     * {@link #acceptsOperationsOf}.
     */
    public final void completeReceive(TimestampP2P timestamp) {
        operations.completeReceive(timestamp);
        // the operation could show that a later activation has no effect
        if (isPaused()) {
            var waiting = new ArrayList<TimestampP2P>();
            operations.receiveStates.floorIterator(timestamp).forEachRemaining(entry -> {
                if (isWaiting(entry.value))
                    waiting.add(entry.key);
            });
            waiting.forEach(later -> operations.setRequiredVersion(later, 0));
        }
        changed = true;
        receivedClocks.put(timestamp.participantId(), timestamp.counter());
        // local operations have to be later than all operations known when they are
        // authored
        clock = Math.max(clock, timestamp.counter());
        if (activeMerger != null)
            activeMerger.operationCompleted(timestamp);
    }

    /**
     * Removes an operation which is being received, for example because it is not
     * valid.
     */
    public final void discardReceive(TimestampP2P timestamp) {
        operations.discardReceive(timestamp);
        changed = true;
    }

    /**
     * See {@link #receivedClock}, for all authors with at least one complete
     * operation.
     */
    public final Map<ParticipantId, Long> receivedClocks() {
        var result = new HashMap<ParticipantId, Long>();
        receivedClocks.forEach(result::put);
        return result;
    }

    /** Up to where the operations which are not complete have been received. */
    public final Map<TimestampP2P, OperationReceiveStateProto> incompleteOperations() {
        var result = new HashMap<TimestampP2P, OperationReceiveStateProto>();
        operations.receiveStates.forEach((timestamp, state) -> {
            if (!state.getReady())
                result.put(timestamp, state);
        });
        return result;
    }

    /**
     * Has to be called before receiving operations from another device. If it returns
     * true, {@link #endReceiving()} has to be called afterwards, even if the
     * transfer fails. Ensures that operations are only received from one device at a
     * time. Not persistent. Thread safe, the device lock is not required.
     *
     * @return false if operations are being received already
     */
    public final boolean startReceiving() {
        return receiving.compareAndSet(false, true);
    }

    /**
     * See {@link #startReceiving()}. Thread safe, the device lock is not required.
     */
    public final void endReceiving() {
        receiving.set(false);
    }

    // ------------------------------------------------------------------
    // Merging
    // ------------------------------------------------------------------

    /**
     * Whether there are complete operations of other devices which are not merged. Does not
     * consider those which require an update, see {@link #isPaused()}.
     */
    public final boolean canMerge() {
        return firstReady() != null;
    }

    /**
     * Starts merging the complete operations of other devices. Nothing is changed
     * until {@link OperationMerger#next} is called. A previous merge which has not
     * been completed is abandoned, and its merger cannot be used anymore.
     */
    public final OperationMerger startMerge() {
        activeMerger = new OperationMerger();
        return activeMerger;
    }

    /**
     * The first complete operation which is not merged, {@code null} if there is
     * none. See {@link #canMerge()}.
     */
    private TimestampP2P firstReady() {
        for (var entry : operations.receiveStates) {
            if (entry.value.getReady() && !isWaiting(entry.value))
                return entry.key;
        }
        return null;
    }

    /**
     * A single merge of the complete operations of other devices into the current
     * state of the unit, see {@link #startMerge()}. Includes operations completed
     * meanwhile. This happens in steps, so the device lock is never held for long.
     * The unit can be used and modified between the steps.
     *
     * <p>
     * Usually, the operations are later than all those in the current state, and
     * are applied directly. Otherwise, the operations following them have to be
     * <em>replayed</em>: the unit is reverted to an earlier snapshot, and all
     * operations after it are applied again. After each step but the last one, the
     * previous state is restored, so the current state remains as it was until the
     * replay has been completed. The next step continues with the last snapshot
     * created.
     *
     * <p>
     * The progress is not persistent. The operations are marked as not merged until
     * the replay has been completed, so a merge can be abandoned at any time, for
     * example because the application is closed. The next one starts the replay
     * again.
     *
     * <p>
     * An operation activating an unsupported version is skipped, and remains not merged until the
     * application is updated, see {@link #isPaused()}. The merge then replays from there.
     */
    public final class OperationMerger {
        /**
         * The operation at which the replay continues, {@code null} if there is no
         * replay in progress. The snapshots before it are valid, the later ones are
         * not.
         */
        private TimestampP2P replayPosition;

        private OperationMerger() {
        }

        /**
         * Performs the next step. Has to be called until it returns false.
         *
         * @param maxOperations how many operations to apply. When replaying, this is
         *                      rounded up to the next snapshot.
         * @return whether there are more operations to merge. Otherwise, the merge has
         *         been completed.
         * @throws IllegalStateException if the merge has been completed before, or
         *                               another one has been started. Nothing is
         *                               changed.
         */
        public boolean next(int maxOperations) {
            if (activeMerger != this)
                throw new IllegalStateException("The merge is not in progress anymore");
            boolean more = step(maxOperations);
            if (!more) {
                activeMerger = null;
                updateActivatedVersion();
                advanceBaseSnapshot();
            }
            return more;
        }

        private boolean step(int maxOperations) {
            TimestampP2P firstReady = firstReady();
            if (firstReady == null)
                return false;
            changed = true;
            if (replayPosition == null && lastApplied().compareTo(firstReady) < 0)
                return applyReady(firstReady, maxOperations);
            if (replayPosition == null)
                replayPosition = firstReady;
            return replayNext(maxOperations);
        }

        /**
         * Has to be called when an operation has been completed. If it is before the
         * position reached by a replay, this has to go back.
         */
        private void operationCompleted(TimestampP2P timestamp) {
            if (replayPosition != null && timestamp.compareTo(replayPosition) < 0)
                replayPosition = timestamp;
        }

        /** Applies operations which are later than all those in the current state. */
        private boolean applyReady(TimestampP2P firstReady, int maxOperations) {
            int count = 0;
            // the list is not modified by applying the operations, only the receive states
            for (var timestamp = firstReady; timestamp != null; timestamp = operations.log.higherKey(timestamp)) {
                if (!operations.receiveStates.get(timestamp).getReady())
                    continue;
                if (count++ == maxOperations)
                    return true;
                operations.receiveStates.remove(timestamp);
                int requiredVersion = applyAndCount(timestamp);
                if (requiredVersion > 0)
                    setRequiredVersion(timestamp, requiredVersion);
            }
            return false;
        }

        /**
         * Replays operations, beginning with the latest snapshot before
         * {@link #replayPosition}.
         */
        private boolean replayNext(int maxOperations) {
            var previousState = new PreviousState();
            int count = 0;
            var timestamp = operations.log.higherKey(revertBefore(replayPosition));
            for (; timestamp != null; timestamp = operations.log.higherKey(timestamp)) {
                // the last snapshot has to contain the progress
                if (count >= maxOperations && operationsSinceSnapshot == 0)
                    break;
                var state = operations.receiveStates.get(timestamp);
                if (state != null && !state.getReady())
                    continue;
                int requiredVersion = applyAndCount(timestamp);
                // can differ from the previous result
                if (requiredVersion > 0 || state != null && state.getRequiredVersion() > 0)
                    setRequiredVersion(timestamp, requiredVersion);
                count++;
            }
            replayPosition = timestamp;
            if (replayPosition != null) {
                previousState.restore();
                return true;
            }
            previousState.discard();
            for (var ready = firstReady(); ready != null; ready = firstReady())
                operations.receiveStates.remove(ready);
            return false;
        }

        /**
         * Reverts the current state to the latest snapshot before the given operation,
         * and removes the later snapshots.
         *
         * @return the timestamp of the snapshot
         */
        private TimestampP2P revertBefore(TimestampP2P timestamp) {
            var snapshot = snapshotTree.lastEntry();
            while (snapshot.key.compareTo(timestamp) >= 0) {
                snapshotTree.remove(snapshot.key);
                snapshot = snapshotTree.lastEntry();
            }
            setCurrentState(readSnapshot(snapshot.key));
            writeCurrentStateBlock();
            operationsSinceSnapshot = 0;
            return snapshot.key;
        }
    }

    /**
     * Keeps the current state while operations are replayed. Either
     * {@link #restore()} or {@link #discard()} has to be called in the same
     * transaction.
     */
    private final class PreviousState {
        /** Gives the state its own reference. */
        private final long stateBlock = storage.writeNewBlock(currentState());
        private final int previousOperationsSinceSnapshot = operationsSinceSnapshot;
        private final TimestampP2P previousLastApplied = lastApplied();

        /** Replaces the current state with this one. */
        void restore() {
            setCurrentState(storage.readBlock(stateBlock, stateType.blockType));
            operationsSinceSnapshot = previousOperationsSinceSnapshot;
            lastApplied = previousLastApplied;
            releaseCurrentStateBlock();
            currentStateBlock = stateBlock;
        }

        void discard() {
            storage.releaseUnreferencedBlock(new BlockRef(stateBlock, stateType.blockType));
        }
    }

    /**
     * The latest operation contained in the current state. If there is none after
     * the {@link #baseSnapshot()}, this is the state.
     */
    private TimestampP2P lastApplied() {
        if (lastApplied == null) {
            lastApplied = operations.log.lowerKey(null);
            while (lastApplied != null && operations.receiveStates.contains(lastApplied))
                lastApplied = operations.log.lowerKey(lastApplied);
            // the later operations contained in the base snapshot can have been removed
            if (lastApplied == null || lastApplied.compareTo(baseSnapshot()) < 0)
                lastApplied = baseSnapshot();
        }
        return lastApplied;
    }

    private void setRequiredVersion(TimestampP2P timestamp, int version) {
        operations.setRequiredVersion(timestamp, version);
        // determined exactly once the merge is completed
        activatedVersion = Math.max(activatedVersion, version);
    }

    private void updateActivatedVersion() {
        activatedVersion = 0;
        for (var entry : operations.receiveStates) {
            if (isWaiting(entry.value)) {
                activatedVersion = entry.value.getRequiredVersion();
                return;
            }
        }
    }

    /**
     * @return 0 if the operation has been applied. Otherwise, it activates the returned version,
     *         which this device does not support, and nothing has been changed
     */
    private int applyAndCount(TimestampP2P timestamp) {
        var operation = operations.get(timestamp);
        int unitVersion = unitVersion();
        int authoredVersion = authoredVersion(operation.getData());
        var data = operation.getData();
        for (int version = authoredVersion; version < supportedVersion; version++)
            data = converter.convert(data, version, unitVersion);
        var common = commonOperation(data);
        // Once the devices have acknowledged the last change, the base snapshot can
        // advance
        // to this one. The last acknowledgment itself never becomes stable, as it is
        // not
        // acknowledged again.
        if (common != null && common.hasAcknowledge() && operationsSinceSnapshot > 0)
            createSnapshot(lastApplied());
        ProfileId profile = SignedOperations.profile(operation);
        // The author has to be considered active in any case. A later version than the active one
        // is only possible if the author does not adhere to the protocol
        if (authoredVersion > unitVersion
                || common != null && !isEffective(timestamp.participantId(), profile, common))
            common = CommonOperationProto.getDefaultInstance();
        int activated = activatedVersion(common);
        if (activated > supportedVersion && participantStore.canActivate(timestamp.participantId(), activated))
            return activated;
        if (participantStore.apply(timestamp, profile, common) && common == null
                && hasDescribedParts(data, expectedParts(operation.getData())))
            applyOperation(timestamp, profile, data);
        participantStore.updateUnitVersion();
        if (unitVersion() > unitVersion)
            versionActivated(unitVersion);
        if (common != null)
            participantsChanged();
        lastApplied = timestamp;
        if (++operationsSinceSnapshot >= SNAPSHOT_INTERVAL)
            createSnapshot(timestamp);
        return 0;
    }

    // ------------------------------------------------------------------
    // Truncation
    // ------------------------------------------------------------------

    /**
     * Whether operations can be removed from the log, or the base snapshot can be
     * advanced to make this possible.
     */
    public final boolean needsTruncation() {
        // an operation which is not merged yet could add a device
        if (joining || canMerge())
            return false;
        if (snapshotReaders.get() == 0 && (isStateStable() || !latestStableSnapshot().equals(baseSnapshot())))
            return true;
        TimestampP2P first = operations.log.higherKey(null);
        return first != null && first.compareTo(baseSnapshot()) <= 0
                && !(truncationComplete && currentTruncationLimits().equals(truncationLimits));
    }

    /**
     * Removes the operations which are not needed anymore: they are not after the
     * {@link #baseSnapshot()}, so they are never replayed, and all active devices
     * have
     * acknowledged them, so none of them is going to request them. This also frees
     * the content of messages which have been deleted. Works in steps, so the device
     * lock is not held for long. Has to be called until it returns false.
     *
     * @param maxOperations how many operations to examine
     * @return whether there are more operations to examine
     */
    public final boolean truncate(int maxOperations) {
        if (!needsTruncation())
            return false;
        // a unit with a single device, or which is rarely changed, is not merged
        advanceBaseSnapshot();
        var limits = currentTruncationLimits();
        if (truncationComplete || !limits.equals(truncationLimits)) {
            truncationLimits = limits;
            truncationPosition = null;
            truncationComplete = false;
        }
        TimestampP2P base = baseSnapshot();
        for (int i = 0; i < maxOperations; i++) {
            TimestampP2P next = operations.log.higherKey(truncationPosition);
            if (next == null || next.compareTo(base) > 0) {
                truncationComplete = true;
                return false;
            }
            truncationPosition = next;
            if (next.counter() <= limits.getOrDefault(next.participantId(), 0L)) {
                changed = true;
                operations.log.remove(next);
                truncatedClocks.put(next.participantId(), next.counter());
            }
        }
        return true;
    }

    /** The clock values up to which operations can be removed. */
    private Map<ParticipantId, Long> currentTruncationLimits() {
        var result = new HashMap<ParticipantId, Long>();
        TimestampP2P base = baseSnapshot();
        receivedClocks.forEach((author, clock) -> result.put(author,
                Math.min(highestClock(author, base), participantStore.acknowledgedByOthers(author, participantId))));
        return result;
    }

    /**
     * Whether operations following the given ones are not in the log anymore, or
     * never have been as this device joined later.
     *
     * @param clocks the {@link #receivedClocks()} of another device
     */
    public final boolean isTruncatedAfter(Map<ParticipantId, Long> clocks) {
        for (var entry : truncatedClocks) {
            if (entry.value > clocks.getOrDefault(entry.key, 0L))
                return true;
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Snapshots
    // ------------------------------------------------------------------

    /**
     * The oldest snapshot. No operation before it can arrive anymore, so it is
     * never necessary to revert further back. The {@link #INITIAL_SNAPSHOT} until
     * the first operations are stable.
     */
    public final TimestampP2P baseSnapshot() {
        return snapshotTree.iterator().next().key;
    }

    /**
     * The clock value up to which no more operations can arrive. As the operations
     * of an author are received in order, this is the minimum of the received
     * clocks of the active devices. Must only be called if all complete operations
     * are merged, as they could add further devices.
     */
    private long stableClock() {
        // the next operation of this device is later than all known ones
        long result = clock;
        for (ParticipantId author : participantStore.awaited()) {
            if (!author.equals(participantId))
                result = Math.min(result, receivedClock(author));
        }
        return result;
    }

    /**
     * Uses the latest snapshot whose operations are all stable as base, and removes
     * the earlier ones. Does nothing while there are operations to be merged, or
     * the current one is being sent to another device.
     */
    private void advanceBaseSnapshot() {
        if (joining || snapshotReaders.get() > 0 || canMerge())
            return;
        // otherwise, the base of a unit which is rarely changed would remain far behind
        if (isStateStable())
            createSnapshot(lastApplied());
        TimestampP2P base = latestStableSnapshot();
        if (base.equals(baseSnapshot()))
            return;
        changed = true;
        for (var older = snapshotTree.lowerEntry(base); older != null; older = snapshotTree.lowerEntry(base))
            snapshotTree.remove(older.key);
        // only exist if an author is not active or did not adhere to the order
        for (var timestamp : incompleteOperations().keySet()) {
            if (timestamp.compareTo(base) <= 0)
                operations.discardReceive(timestamp);
        }
    }

    /** The latest snapshot before which no operation can arrive anymore. */
    private TimestampP2P latestStableSnapshot() {
        // all timestamps with the stable clock value are lower than this
        var limit = new TimestampP2P(stableClock() + 1, ParticipantId.fromBytes(new byte[ParticipantId.LENGTH]));
        // everything after it is replayed once the application is updated
        var pausedAt = pausedAt();
        if (pausedAt != null && pausedAt.compareTo(limit) < 0)
            limit = pausedAt;
        var result = snapshotTree.lowerEntry(limit);
        // there is none if a device has been added which has not authored anything yet
        return result == null ? baseSnapshot() : result.key;
    }

    /**
     * Whether no operation before the current state can arrive anymore, and there
     * is
     * no snapshot of it yet.
     */
    private boolean isStateStable() {
        var pausedAt = pausedAt();
        return operationsSinceSnapshot > 0 && lastApplied().counter() <= stableClock()
                && (pausedAt == null || lastApplied().compareTo(pausedAt) < 0);
    }

    /** Reads the state of an existing snapshot from the storage. */
    final S readSnapshot(TimestampP2P timestamp) {
        return storage.readBlock(snapshotTree.get(timestamp), stateType.blockType);
    }

    /**
     * Creates a snapshot of the current state, which is the one after applying the
     * given operation.
     */
    private void createSnapshot(TimestampP2P timestamp) {
        snapshotTree.put(timestamp, storage.writeNewBlock(currentState()));
        writeCurrentStateBlock();
        operationsSinceSnapshot = 0;
        removeRedundantSnapshots();
    }

    /**
     * Writes the current state to {@link #currentStateBlock}, replacing the
     * previous one. Has to be called whenever the current state is the same as a
     * snapshot.
     *
     * <p>
     * If the root of a tree has only a single reference, modifying the tree changes
     * the root in place, or takes over the blocks it references. The current state
     * in memory is not counted as reference. Without this block, the snapshot would
     * be the only one referencing the roots, and would be damaged by the next
     * operation applied. Saving the unit writes a block referencing the state as
     * well, so this one is released then.
     */
    private void writeCurrentStateBlock() {
        long previous = currentStateBlock;
        currentStateBlock = storage.writeNewBlock(currentState());
        // released after writing the new block, such that trees referenced by both
        // always keep a reference
        storage.releaseUnreferencedBlock(new BlockRef(previous, stateType.blockType));
    }

    private void releaseCurrentStateBlock() {
        storage.releaseUnreferencedBlock(new BlockRef(currentStateBlock, stateType.blockType));
        currentStateBlock = 0;
    }

    /**
     * Removes snapshots such that the distance between them grows with their age. A
     * snapshot is not needed if the distance between its neighbors is at most half
     * of their age. Thus, reverting by a number of clock values replays at most
     * about 1.5 times as many, plus those between the latest snapshots, while the
     * number of snapshots only grows logarithmically. The first one, which is the
     * {@link #baseSnapshot()}, and the last one are always kept.
     */
    private void removeRedundantSnapshots() {
        var newer = snapshotTree.lastEntry();
        long latest = newer.key.counter();
        var candidate = snapshotTree.lowerEntry(newer.key);
        while (candidate != null) {
            var older = snapshotTree.lowerEntry(candidate.key);
            if (older == null)
                return;
            if (newer.key.counter() - older.key.counter() <= (latest - newer.key.counter()) / 2)
                snapshotTree.remove(candidate.key);
            else
                newer = candidate;
            candidate = older;
        }
    }
}
