package com.github.ruediste.p2psync.sync;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Sync.ParticipantRemovalProto;
import com.github.ruediste.p2psync.proto.Unit.AcknowledgeOperationProto;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantAddOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantLeaveOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantRemoveOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantRenameOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantProfileAddOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantProfileRemoveOperationProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantStatusProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantVersionOperationProto;
import com.github.ruediste.p2psync.proto.Unit.VersionActivateOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock.IntSlot;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.google.protobuf.ByteString;

/**
 * The participants of a sync unit and what they have acknowledged, see
 * {@code doc/core-concepts.md}. This is the part of the replicated state which
 * is common to all operation based units. Only changed by applying operations. Also contains
 * the unit version, which depends on the versions supported by the participants.
 */
public final class ParticipantStore {
    /** Limits the size of the entries. More than any valid host name. */
    static final int MAX_NAME_BYTES = 256;

    /**
     * @param participant the device which authored the acknowledgment
     * @param author      the author of the operations acknowledged
     */
    public record AcknowledgmentKey(ParticipantId participant, ParticipantId author) {
        static final KeyType<AcknowledgmentKey> KEY_TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return 2 * ParticipantId.LENGTH;
            }

            @Override
            public ByteBuffer serialize(AcknowledgmentKey value) {
                return ByteBuffer.allocate(keySize()).put(value.participant.bytes()).put(value.author.bytes()).flip();
            }

            @Override
            public AcknowledgmentKey deserialize(ByteBuffer buffer) {
                return new AcknowledgmentKey(ParticipantId.KEY_TYPE.deserialize(buffer),
                        ParticipantId.KEY_TYPE.deserialize(buffer));
            }
        };
    }

    private static final BTreeConfig<ParticipantId, ParticipantProto> PARTICIPANTS_CONFIG = BTreeConfig
            .create(Area.META, ParticipantId.KEY_TYPE, ParticipantProto.parser());
    private static final BTreeConfig<AcknowledgmentKey, Long> ACKNOWLEDGMENTS_CONFIG = BTreeConfig.create(Area.META,
            AcknowledgmentKey.KEY_TYPE, BTreeConfig.valueType(DataStorage.LONG_SERIALIZER));

    /** The slots of a block referencing the participants. */
    static final class Slots {
        private final RefSlot entries;
        private final RefSlot acknowledgments;
        final IntSlot unitVersion;

        Slots(SlotBlock<?> block) {
            entries = block.refSlot(PARTICIPANTS_CONFIG);
            acknowledgments = block.refSlot(ACKNOWLEDGMENTS_CONFIG);
            unitVersion = block.intSlot();
        }
    }

    /** All participants ever added, including those not active anymore. */
    final BTree<ParticipantId, ParticipantProto> entries;
    /**
     * The clock value up to which a device has acknowledged the operations of an
     * author.
     */
    final BTree<AcknowledgmentKey, Long> acknowledgments;
    /** See {@link #unitVersion()}, 0 before the first operation. */
    private int unitVersion;
    /** Whether the participants or their versions have changed since {@link #updateUnitVersion}. */
    private boolean participantsChanged;

    ParticipantStore(DataStorage storage) {
        entries = new BTree<>(storage, PARTICIPANTS_CONFIG, 0);
        acknowledgments = new BTree<>(storage, ACKNOWLEDGMENTS_CONFIG, 0);
    }

    void load(Slots slots) {
        entries.rootOffset = slots.entries.blockOffset;
        acknowledgments.rootOffset = slots.acknowledgments.blockOffset;
        unitVersion = slots.unitVersion.value;
        participantsChanged = false;
    }

    void save(Slots slots) {
        slots.entries.blockOffset = entries.rootOffset;
        slots.acknowledgments.blockOffset = acknowledgments.rootOffset;
        slots.unitVersion.value = unitVersion;
    }

    /**
     * Determines which operations can be used, and by which rules they are applied. The
     * same on all devices after the same operation.
     */
    int unitVersion() {
        return Math.max(1, unitVersion);
    }

    /** Has to be called when starting to receive a snapshot, as it is not part of the trees. */
    void setUnitVersion(int unitVersion) {
        this.unitVersion = unitVersion;
    }

    /**
     * Activates the highest version which all devices support whose operations can still
     * arrive. Has to be called after applying each operation.
     */
    void updateUnitVersion() {
        if (!participantsChanged)
            return;
        participantsChanged = false;
        awaited().stream().mapToInt(this::supportedVersion).min()
                .ifPresent(version -> unitVersion = Math.max(unitVersion, version));
    }

    /** Whether a device can activate a version: it takes part, and has announced to support it. */
    boolean canActivate(ParticipantId author, int version) {
        return isActive(author) && version <= supportedVersion(author);
    }

    /** The version a device has announced, 0 if it is not known. */
    int supportedVersion(ParticipantId id) {
        ParticipantProto participant = entries.get(id);
        return participant == null ? 0 : participant.getSupportedVersion();
    }

    /**
     * Whether the operations of the participant are applied, and other devices have to
     * wait for its acknowledgments.
     */
    public boolean isActive(ParticipantId id) {
        return isActive(entries.get(id));
    }

    private static boolean isActive(ParticipantProto participant) {
        return participant != null && participant.getStatus() == ParticipantStatusProto.PARTICIPANT_ACTIVE;
    }

    /** Whether operations of the device are still applied. */
    private static boolean isApplied(ParticipantProto participant) {
        return isActive(participant) || isRemoving(participant);
    }

    private static boolean isRemoving(ParticipantProto participant) {
        return participant != null && participant.getStatus() == ParticipantStatusProto.PARTICIPANT_REMOVING;
    }

    /** Whether another device has removed this one, even if not confirmed yet. */
    boolean isRemoved(ParticipantId id) {
        ParticipantProto participant = entries.get(id);
        return participant != null
                && (isRemoving(participant) || participant.getStatus() == ParticipantStatusProto.PARTICIPANT_REMOVED);
    }

    boolean hasLeft(ParticipantId id) {
        ParticipantProto participant = entries.get(id);
        return participant != null && participant.getStatus() == ParticipantStatusProto.PARTICIPANT_LEFT;
    }

    /** All active participants, including the local one. */
    List<ParticipantId> active() {
        return find(ParticipantStore::isActive);
    }

    /**
     * The profiles of a device which take part in the unit. If the device is not active
     * anymore, the last ones.
     */
    Set<ProfileId> profiles(ParticipantId id) {
        ParticipantProto participant = entries.get(id);
        return participant == null ? Set.of() : profiles(participant);
    }

    private static Set<ProfileId> profiles(ParticipantProto participant) {
        return participant.getProfilesList().stream().map(ProfileId::fromProto).collect(Collectors.toSet());
    }

    /** The profiles of the devices which are not active anymore. */
    Set<ProfileId> profilesOfInactive() {
        var result = new HashSet<ProfileId>();
        entries.forEach((id, participant) -> {
            if (!isActive(participant))
                result.addAll(profiles(participant));
        });
        return result;
    }

    /** The profiles of the devices which are being removed, or have left. */
    Set<ProfileId> profilesOfRemovingAndLeft() {
        var result = new HashSet<ProfileId>();
        entries.forEach((id, participant) -> {
            if (isRemoving(participant) || participant.getStatus() == ParticipantStatusProto.PARTICIPANT_LEFT)
                result.addAll(profiles(participant));
        });
        return result;
    }

    /** Whether there is an active device with another profile. */
    boolean hasOtherProfiles(ProfileId profile) {
        return active().stream()
                .anyMatch(participant -> profiles(participant).stream().anyMatch(other -> !other.equals(profile)));
    }

    /** The profiles of the devices being removed. */
    Set<ProfileId> profilesOfRemoving() {
        return removing().stream().flatMap(participant -> profiles(participant).stream()).collect(Collectors.toSet());
    }

    /** The participants being removed, see {@link #completeRemovals()}. */
    List<ParticipantId> removing() {
        return find(ParticipantStore::isRemoving);
    }

    /**
     * The devices of which operations can still arrive, and which can have added
     * devices the local one does not know yet: the active ones and those being
     * removed.
     */
    List<ParticipantId> awaited() {
        return find(ParticipantStore::isApplied);
    }

    private List<ParticipantId> find(Predicate<ParticipantProto> predicate) {
        var result = new ArrayList<ParticipantId>();
        entries.forEach((id, participant) -> {
            if (predicate.test(participant))
                result.add(id);
        });
        return result;
    }

    /** The participants which have been removed, and the operation which removed them. */
    Map<ParticipantId, TimestampP2P> removals() {
        var result = new HashMap<ParticipantId, TimestampP2P>();
        entries.forEach((id, participant) -> {
            if (participant.hasRemovedBy())
                result.put(id, TimestampP2P.fromProto(participant.getRemovedBy()));
        });
        return result;
    }

    static List<ParticipantRemovalProto> toProto(Map<ParticipantId, TimestampP2P> removals) {
        return removals.entrySet().stream().map(entry -> ParticipantRemovalProto.newBuilder()
                .setParticipantId(ByteString.copyFrom(entry.getKey().bytes()))
                .setRemovedBy(entry.getValue().toProto()).build()).toList();
    }

    /** @throws IllegalArgumentException if an entry is malformed */
    static Map<ParticipantId, TimestampP2P> fromProto(List<ParticipantRemovalProto> removals) {
        var result = new HashMap<ParticipantId, TimestampP2P>();
        for (var removal : removals)
            result.put(ParticipantId.fromBytes(removal.getParticipantId().toByteArray()),
                    TimestampP2P.fromProto(removal.getRemovedBy()));
        return result;
    }

    /** Whether the participant has ever been added, even if it is not active anymore. */
    boolean contains(ParticipantId id) {
        return entries.contains(id);
    }

    /** The devices shown to the user, the local one first. */
    List<Participant> list(ParticipantId self) {
        int latestVersion = active().stream().mapToInt(this::supportedVersion).max().orElse(0);
        var result = new ArrayList<Participant>();
        entries.forEach((id, participant) -> {
            if (isApplied(participant))
                result.add(new Participant(id, participant.getName(), profiles(participant), id.equals(self),
                        isRemoving(participant),
                        participant.getAcknowledgedAtMillis(), !id.equals(self) && isMissingAcknowledgment(id),
                        participant.getSupportedVersion() < latestVersion));
        });
        result.sort(Comparator.comparing((Participant participant) -> !participant.local())
                .thenComparing(Participant::name)
                .thenComparing(participant -> participant.id().toString()));
        return result;
    }

    /** Whether a device has not acknowledged all changes. */
    private boolean isMissingAcknowledgment(ParticipantId id) {
        for (var entry : entries) {
            if (!entry.key.equals(id) && entry.value.getLastChangeClock() > acknowledged(id, entry.key))
                return true;
        }
        return false;
    }

    /**
     * The clock values of the last operation of each device which has authored any.
     */
    Map<ParticipantId, Long> lastClocks() {
        var result = new HashMap<ParticipantId, Long>();
        entries.forEach((id, participant) -> {
            if (participant.getLastClock() > 0)
                result.put(id, participant.getLastClock());
        });
        return result;
    }

    /**
     * The clock value up to which a device has acknowledged the operations of an
     * author, 0 if there is no acknowledgment.
     */
    public long acknowledged(ParticipantId participant, ParticipantId author) {
        Long result = acknowledgments.get(new AcknowledgmentKey(participant, author));
        return result == null ? 0 : result;
    }

    /**
     * See {@link OperationBasedSyncUnit#addChecks}.
     *
     * @param clocks see {@link SnapshotReader#clocks}
     */
    void addChecks(List<StateCheck<?>> checks, Map<ParticipantId, Long> clocks) {
        checks.add(new StateCheck<>(entries, id -> {
            ParticipantProto participant = entries.get(id);
            // all operations applied are contained in the snapshot
            return isValidName(participant.getName()) && participant.getLastClock() >= 0
                    && participant.getLastClock() <= clocks.getOrDefault(id, 0L)
                    && isValidRemoval(participant) && hasValidProfiles(participant)
                    && participant.getSupportedVersion() >= 1
                    && switch (participant.getStatus()) {
                        case PARTICIPANT_ACTIVE, PARTICIPANT_REMOVED, PARTICIPANT_LEFT, PARTICIPANT_REMOVING -> true;
                        default -> false;
                    };
        }));
        checks.add(new StateCheck<>(acknowledgments,
                key -> entries.contains(key.participant()) && entries.contains(key.author())));
    }

    private static boolean hasValidProfiles(ParticipantProto participant) {
        try {
            return !profiles(participant).isEmpty();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean isValidRemoval(ParticipantProto participant) {
        if (!participant.hasRemovedBy())
            return !isRemoving(participant);
        try {
            return entries.contains(TimestampP2P.fromProto(participant.getRemovedBy()).participantId());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * The clock value up to which all awaited devices have acknowledged the
     * operations
     * of an author, not considering the author and the local device.
     * {@link Long#MAX_VALUE} if there are no other devices.
     */
    long acknowledgedByOthers(ParticipantId author, ParticipantId self) {
        return awaited().stream().filter(participant -> !participant.equals(author) && !participant.equals(self))
                .mapToLong(participant -> acknowledged(participant, author)).min().orElse(Long.MAX_VALUE);
    }

    // ------------------------------------------------------------------
    // Creating operations
    // ------------------------------------------------------------------

    /** @throws IllegalArgumentException if the name is too long */
    static CommonOperationProto participantAddOperation(ParticipantId participant, String deviceName,
            ProfileId profile, int supportedVersion) {
        Objects.requireNonNull(deviceName, "deviceName");
        if (!isValidName(deviceName))
            throw new IllegalArgumentException("The device name is too long");
        if (supportedVersion < 1)
            throw new IllegalArgumentException("Invalid version " + supportedVersion);
        return CommonOperationProto.newBuilder().setParticipantAdd(ParticipantAddOperationProto.newBuilder()
                .setParticipantId(ByteString.copyFrom(participant.bytes())).setDeviceName(deviceName)
                .setProfileId(profile.toProto()).setSupportedVersion(supportedVersion))
                .build();
    }

    static CommonOperationProto participantVersionOperation(int supportedVersion) {
        return CommonOperationProto.newBuilder().setParticipantVersion(
                ParticipantVersionOperationProto.newBuilder().setSupportedVersion(supportedVersion)).build();
    }

    static CommonOperationProto versionActivateOperation(int unitVersion) {
        return CommonOperationProto.newBuilder()
                .setVersionActivate(VersionActivateOperationProto.newBuilder().setUnitVersion(unitVersion)).build();
    }

    static CommonOperationProto participantProfileAddOperation() {
        return CommonOperationProto.newBuilder()
                .setParticipantProfileAdd(ParticipantProfileAddOperationProto.getDefaultInstance())
                .build();
    }

    static CommonOperationProto participantProfileRemoveOperation(ProfileId profile) {
        return CommonOperationProto.newBuilder()
                .setParticipantProfileRemove(ParticipantProfileRemoveOperationProto.newBuilder()
                        .setProfileId(profile.toProto()))
                .build();
    }

    static CommonOperationProto participantLeaveOperation() {
        return CommonOperationProto.newBuilder()
                .setParticipantLeave(ParticipantLeaveOperationProto.getDefaultInstance()).build();
    }

    static CommonOperationProto participantRemoveOperation(ParticipantId participant) {
        return CommonOperationProto.newBuilder().setParticipantRemove(ParticipantRemoveOperationProto.newBuilder()
                .setParticipantId(ByteString.copyFrom(participant.bytes()))).build();
    }

    /** @throws IllegalArgumentException if the name is blank or too long */
    static CommonOperationProto participantRenameOperation(ParticipantId participant, String deviceName) {
        if (deviceName.isBlank())
            throw new IllegalArgumentException("The device name is empty");
        if (!isValidName(deviceName))
            throw new IllegalArgumentException("The device name is too long");
        return CommonOperationProto.newBuilder().setParticipantRename(ParticipantRenameOperationProto.newBuilder()
                .setParticipantId(ByteString.copyFrom(participant.bytes())).setDeviceName(deviceName)).build();
    }

    static boolean isValidName(String name) {
        return name.getBytes(StandardCharsets.UTF_8).length <= MAX_NAME_BYTES;
    }

    /**
     * Whether the state contains operations of other devices which are not
     * acknowledged by the given one, or it has not confirmed a removal.
     * Acknowledgments are not considered. Otherwise,
     * the devices would acknowledge each other's acknowledgments forever.
     */
    boolean needsAcknowledgment(ParticipantId self) {
        ParticipantProto selfParticipant = entries.get(self);
        if (!isActive(selfParticipant))
            return false;
        for (var entry : entries) {
            if (!entry.key.equals(self) && entry.value.getLastChangeClock() > acknowledged(self, entry.key)
                    || isRemoving(entry.value) && !hasConfirmed(self, selfParticipant, entry.value))
                return true;
        }
        return false;
    }

    /**
     * The acknowledgment of all operations contained in the state, including the
     * acknowledgments of other devices.
     */
    CommonOperationProto acknowledgeOperation(ParticipantId self, long timeMillis) {
        var clocks = new HashMap<ParticipantId, Long>();
        for (var entry : entries) {
            if (!entry.key.equals(self) && entry.value.getLastClock() > acknowledged(self, entry.key))
                clocks.put(entry.key, entry.value.getLastClock());
        }
        return CommonOperationProto.newBuilder().setAcknowledge(AcknowledgeOperationProto.newBuilder()
                .addAllClocks(AuthorClocksHelper.toProto(clocks)).setAcknowledgedAtMillis(timeMillis)).build();
    }

    // ------------------------------------------------------------------
    // Applying operations
    // ------------------------------------------------------------------

    /**
     * Has to be called for each operation of the unit when it is applied. Malformed
     * operations have no effect.
     *
     * @param profile   the one which has signed the operation
     * @param operation {@code null} if it is an operation of the subclass of the
     *                  unit
     * @return false if the author is not active, so the operation has to be ignored
     */
    boolean apply(TimestampP2P timestamp, ProfileId profile, CommonOperationProto operation) {
        ParticipantId author = timestamp.participantId();
        if (operation != null && operation.hasParticipantAdd())
            addParticipant(author, operation.getParticipantAdd());
        ParticipantProto participant = entries.get(author);
        if (!isApplied(participant))
            return false;
        var updated = participant.toBuilder().setLastClock(timestamp.counter());
        if (operation != null && operation.hasAcknowledge()) {
            updated.setAcknowledgedAtMillis(operation.getAcknowledge().getAcknowledgedAtMillis())
                    .setAcknowledgeClock(timestamp.counter());
            acknowledge(timestamp, operation.getAcknowledge());
        } else
            updated.setLastChangeClock(timestamp.counter());
        // Devices can leave concurrently. The last one keeps the data and remains active
        if (operation != null && operation.hasParticipantLeave()
                && active().stream().anyMatch(other -> !other.equals(author))) {
            updated.setStatus(ParticipantStatusProto.PARTICIPANT_LEFT);
            participantsChanged = true;
        }
        if (operation != null && operation.hasParticipantVersion()
                && operation.getParticipantVersion().getSupportedVersion() > participant.getSupportedVersion()) {
            updated.setSupportedVersion(operation.getParticipantVersion().getSupportedVersion());
            participantsChanged = true;
        }
        entries.put(author, updated.build());
        // otherwise, two devices removing each other would both be removed
        if (operation != null && operation.hasParticipantRemove() && isActive(participant))
            removeParticipant(timestamp, operation.getParticipantRemove());
        if (operation != null && operation.hasParticipantRename() && isActive(participant))
            renameParticipant(operation.getParticipantRename());
        if (operation != null && operation.hasParticipantProfileAdd() && isActive(participant))
            addProfile(author, profile);
        if (operation != null && operation.hasParticipantProfileRemove() && isActive(participant))
            removeProfile(author, operation.getParticipantProfileRemove());
        if (operation != null && operation.hasVersionActivate() && isActive(participant)
                && canActivate(author, operation.getVersionActivate().getUnitVersion()))
            unitVersion = Math.max(unitVersion, operation.getVersionActivate().getUnitVersion());
        if (operation != null)
            completeRemovals();
        return true;
    }

    private void addProfile(ParticipantId author, ProfileId profile) {
        ParticipantProto participant = entries.get(author);
        if (isActive(participant) && !profiles(participant).contains(profile))
            entries.put(author, participant.toBuilder().addProfiles(profile.toProto()).build());
    }

    private void removeProfile(ParticipantId author, ParticipantProfileRemoveOperationProto operation) {
        ParticipantProto participant = entries.get(author);
        try {
            var profile = ProfileId.fromProto(operation.getProfileId());
            if (isActive(participant) && participant.getProfilesCount() > 1)
                entries.put(author, withoutProfile(participant, profile));
        } catch (IllegalArgumentException e) {
            // malformed
        }
    }

    private static ParticipantProto withoutProfile(ParticipantProto participant, ProfileId profile) {
        return participant.toBuilder().clearProfiles()
                .addAllProfiles(participant.getProfilesList().stream()
                        .filter(other -> !other.equals(profile.toProto())).toList())
                .build();
    }

    /**
     * Has to be called when applying an operation after which a profile may not access
     * the unit anymore. The devices of which this was the only profile are removed. If
     * the operation has been authored by one of them, that device has left: it still
     * passes on the operation. There must be an active device with another profile, see
     * {@link #hasOtherProfiles}.
     */
    void removeProfile(TimestampP2P timestamp, ProfileId profile) {
        for (ParticipantId id : active()) {
            ParticipantProto participant = entries.get(id);
            if (!profiles(participant).contains(profile))
                continue;
            if (participant.getProfilesCount() > 1)
                entries.put(id, withoutProfile(participant, profile));
            else if (id.equals(timestamp.participantId())) {
                entries.put(id, participant.toBuilder().setStatus(ParticipantStatusProto.PARTICIPANT_LEFT).build());
                participantsChanged = true;
            } else
                removeParticipant(timestamp, id);
        }
    }

    private void renameParticipant(ParticipantRenameOperationProto operation) {
        String name = operation.getDeviceName();
        if (name.isBlank() || !isValidName(name))
            return;
        ParticipantId renamed;
        try {
            renamed = ParticipantId.fromBytes(operation.getParticipantId().toByteArray());
        } catch (IllegalArgumentException e) {
            return;
        }
        ParticipantProto participant = entries.get(renamed);
        if (participant != null)
            entries.put(renamed, participant.toBuilder().setName(name).build());
    }

    private void removeParticipant(TimestampP2P timestamp, ParticipantRemoveOperationProto operation) {
        ParticipantId removed;
        try {
            removed = ParticipantId.fromBytes(operation.getParticipantId().toByteArray());
        } catch (IllegalArgumentException e) {
            return;
        }
        removeParticipant(timestamp, removed);
    }

    private void removeParticipant(TimestampP2P timestamp, ParticipantId removed) {
        ParticipantProto participant = entries.get(removed);
        if (isActive(participant) && !removed.equals(timestamp.participantId()))
            entries.put(removed, participant.toBuilder().setStatus(ParticipantStatusProto.PARTICIPANT_REMOVING)
                    .setRemovedBy(timestamp.toProto()).build());
    }

    /**
     * Completes the removal of devices once all active devices have confirmed it by an
     * acknowledgment. From then on, a device does not exchange operations with the
     * removed one. So no further operations of the removed device can reach the
     * active
     * ones, and whoever has all confirmations also has all operations which did.
     */
    private void completeRemovals() {
        for (ParticipantId removing : removing()) {
            ParticipantProto participant = entries.get(removing);
            if (active().stream().allMatch(active -> hasConfirmed(active, entries.get(active), participant))) {
                entries.put(removing,
                        participant.toBuilder().setStatus(ParticipantStatusProto.PARTICIPANT_REMOVED).build());
                participantsChanged = true;
            }
        }
    }

    /** Whether a device has authored an acknowledgment after applying the removal. */
    private boolean hasConfirmed(ParticipantId id, ParticipantProto participant, ParticipantProto removing) {
        TimestampP2P removal = TimestampP2P.fromProto(removing.getRemovedBy());
        // devices do not acknowledge their own operations
        return id.equals(removal.participantId()) ? participant.getAcknowledgeClock() > removal.counter()
                : acknowledged(id, removal.participantId()) >= removal.counter();
    }

    private void addParticipant(ParticipantId author, ParticipantAddOperationProto operation) {
        ParticipantId added;
        ProfileId profile;
        try {
            added = ParticipantId.fromBytes(operation.getParticipantId().toByteArray());
            profile = ProfileId.fromProto(operation.getProfileId());
        } catch (IllegalArgumentException e) {
            return;
        }
        // The device creating the unit adds itself, all others are added by an active
        // one.
        // If its device returns, it has to join as a new participant
        boolean first = added.equals(author) && !entries.iterator().hasNext();
        // A device which does not support what its author has announced could otherwise undo an
        // activation which is based on the announcement, if the operation arrives later
        if (!isValidName(operation.getDeviceName()) || entries.contains(added)
                || operation.getSupportedVersion() < Math.max(1, supportedVersion(author))
                || !first && !isApplied(entries.get(author)))
            return;
        entries.put(added, ParticipantProto.newBuilder().setStatus(ParticipantStatusProto.PARTICIPANT_ACTIVE)
                .setName(operation.getDeviceName()).addProfiles(profile.toProto())
                .setSupportedVersion(operation.getSupportedVersion()).build());
        participantsChanged = true;
    }

    private void acknowledge(TimestampP2P timestamp, AcknowledgeOperationProto operation) {
        Map<ParticipantId, Long> clocks;
        try {
            clocks = AuthorClocksHelper.fromProto(operation.getClocksList());
        } catch (IllegalArgumentException e) {
            return;
        }
        clocks.forEach((author, clock) -> {
            // a device can only have received earlier operations
            if (clock < timestamp.counter() && entries.contains(author)
                    && clock > acknowledged(timestamp.participantId(), author))
                acknowledgments.put(new AcknowledgmentKey(timestamp.participantId(), author), clock);
        });
    }
}
