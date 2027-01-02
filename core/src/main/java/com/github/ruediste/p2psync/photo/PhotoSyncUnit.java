package com.github.ruediste.p2psync.photo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Photo.PhotoAddOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoAddProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoDeleteOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoDeviceProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoEntryProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoHoldOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoLostOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoPurgeOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoPurgeProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoRestoreOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoStorageProto;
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
 * The sync unit of the photo library of a profile, or of an album, see
 * {@code doc/photos.md}. They only differ in who may do what: a library belongs to a
 * single profile, and an album has members. The state describes the photos and which devices store the full files. These are not part of
 * the unit, but in the {@link PhotoContentStore}. Must only be accessed while holding
 * the device lock, as all device state.
 */
public final class PhotoSyncUnit extends SharedSyncUnit<PhotoSyncUnit.StateBlock> {
    /** The number of photos which can be added by a single operation. */
    public static final int MAX_ADDED_PHOTOS = 50;
    /** Limits the size of the other operations, which contain a hash per photo. */
    static final int MAX_HASHES = 500;

    private static final BlobPartMap.Config<Long> THUMBNAILS_CONFIG = new BlobPartMap.Config<>(Area.META,
            KeyType.longs());

    /** The profile owning the library, {@code null} for an album. */
    private final ProfileId owner;
    public final PhotoStore photos;
    public final PhotoHoldingStore holdings;

    private final DataStorage storage;

    private PhotoSyncUnit(SyncUnitType type, DataStorage storage, FullGuid id, ParticipantId participantId,
            SharedUnitProfiles profiles) {
        super(type, storage, StateBlock.STATE_TYPE, id, participantId, profiles);
        this.storage = storage;
        owner = type == SyncUnitType.PHOTO_LIBRARY ? owner(id) : null;
        holdings = new PhotoHoldingStore(storage, this);
        photos = new PhotoStore(storage, this, holdings);
    }

    /**
     * The id of the library of a profile. Like the one of the PROFILE sync unit, every
     * device of the profile arrives at the same id. The counter is 1.
     */
    public static FullGuid libraryId(ProfileId profile) {
        return new FullGuid(ParticipantId.fromBytes(profile.bytes()), 1);
    }

    /** The inverse of {@link #libraryId(ProfileId)}. */
    public static ProfileId owner(FullGuid libraryId) {
        return ProfileId.fromBytes(libraryId.participantId().bytes());
    }

    /**
     * Creates an empty library with a new participant id.
     *
     * @param joining    whether the library exists on other devices already
     * @param deviceName the name of this device shown to the user
     */
    public static PhotoSyncUnit create(DataStorage storage, ProfileId owner, PrivKey accessKey, boolean joining,
            String deviceName) {
        return create(SyncUnitType.PHOTO_LIBRARY, storage, libraryId(owner), new LibraryProfiles(owner, accessKey),
                joining, deviceName);
    }

    /**
     * Creates an empty album with a new participant id.
     *
     * @param joining    whether the album exists on other devices already
     * @param deviceName the name of this device shown to the user
     */
    public static PhotoSyncUnit createAlbum(DataStorage storage, FullGuid id, SharedUnitProfiles profiles,
            boolean joining, String deviceName) {
        return create(SyncUnitType.PHOTO_ALBUM, storage, id, profiles, joining, deviceName);
    }

    private static PhotoSyncUnit create(SyncUnitType type, DataStorage storage, FullGuid id,
            SharedUnitProfiles profiles, boolean joining, String deviceName) {
        var unit = new PhotoSyncUnit(type, storage, id, ParticipantId.generate(), profiles);
        if (!joining)
            unit.members.initialize(creator(id));
        unit.initialize(joining, deviceName);
        return unit;
    }

    /** Loads a library saved by {@link #save}. */
    public static PhotoSyncUnit load(DataStorage storage, ProfileId owner, PrivKey accessKey, long rootBlockOffset) {
        return load(SyncUnitType.PHOTO_LIBRARY, storage, libraryId(owner), new LibraryProfiles(owner, accessKey),
                rootBlockOffset);
    }

    /** Loads an album saved by {@link #save}. */
    public static PhotoSyncUnit loadAlbum(DataStorage storage, FullGuid id, SharedUnitProfiles profiles,
            long rootBlockOffset) {
        return load(SyncUnitType.PHOTO_ALBUM, storage, id, profiles, rootBlockOffset);
    }

    private static PhotoSyncUnit load(SyncUnitType type, DataStorage storage, FullGuid id,
            SharedUnitProfiles profiles, long rootBlockOffset) {
        RootBlock rootBlock = storage.readBlock(rootBlockOffset, RootBlock.TYPE);
        var unit = new PhotoSyncUnit(type, storage, id, participantId(rootBlock.common), profiles);
        unit.load(rootBlock.common);
        return unit;
    }

    // ------------------------------------------------------------------
    // Profiles
    // ------------------------------------------------------------------

    /** The owner is the only member of a library. */
    private record LibraryProfiles(ProfileId owner, PrivKey accessKey) implements SharedUnitProfiles {
        private LibraryProfiles {
            Objects.requireNonNull(accessKey, "accessKey");
        }

        @Override
        public PrivKey accessKey(ProfileId profile) {
            return profile.equals(owner) ? accessKey : null;
        }

        @Override
        public Set<ProfileId> localProfiles(FullGuid id) {
            return Set.of(owner);
        }

        @Override
        public Set<ProfileId> invitingMembers(FullGuid id) {
            return Set.of();
        }
    }

    /** Whether this is a library, and not an album. */
    public boolean isLibrary() {
        return owner != null;
    }

    @Override
    public Set<ProfileId> accessProfiles() {
        return isLibrary() ? Set.of(owner) : super.accessProfiles();
    }

    @Override
    protected boolean isEffective(ParticipantId author, ProfileId profile, CommonOperationProto operation) {
        return isLibrary() || super.isEffective(author, profile, operation);
    }

    @Override
    protected boolean acceptsOperationsOf(ProfileId profile) {
        return isLibrary() ? profile.equals(owner) : super.acceptsOperationsOf(profile);
    }

    @Override
    protected ProfileId defaultProfile() {
        return isLibrary() ? owner : super.defaultProfile();
    }

    @Override
    public PhotoSyncUnit createSuccessor(String deviceName) {
        return create(type, storage, id, profiles, true, deviceName);
    }

    /** Whether this device can make changes at the moment. */
    public boolean canRecord() {
        return isActive() && (isLibrary() || deviceProfile() != null);
    }

    /**
     * The profile signing what this device stores. {@code null} if no profile takes part in
     * the album yet, or anymore.
     */
    private ProfileId deviceProfile() {
        return isLibrary() ? owner : participatingProfiles().stream().sorted().findFirst().orElse(null);
    }

    /** The profiles of this device which are members at the moment. */
    Set<ProfileId> participatingProfiles() {
        return participantProfiles(participantId).stream()
                .filter(profile -> members.role(profile) != null && accessKey(profile) != null)
                .collect(Collectors.toSet());
    }

    /** Whether a profile may delete, restore and purge a photo. */
    boolean mayModify(PhotoEntryProto photo, ProfileId profile) {
        var role = members.role(profile);
        return isLibrary() || role == SharedUnitRole.MANAGER
                || role == SharedUnitRole.EDITOR && profile.toProto().equals(photo.getAddedBy());
    }

    /**
     * Whether the full files stored by a device ensure that a photo is not lost. In an
     * album, only the devices of the user who has added it do.
     */
    boolean isCounted(PhotoEntryProto photo, ParticipantId device) {
        if (isLibrary())
            return true;
        var addedBy = ProfileId.fromProto(photo.getAddedBy());
        return members.role(addedBy) == null || participantProfiles(device).contains(addedBy);
    }

    // ------------------------------------------------------------------
    // Copies
    // ------------------------------------------------------------------

    /** What this device stores permanently. */
    public PhotoKeep keep() {
        return holdings.keep(participantId);
    }

    /** Whether two devices store the full file of a photo. */
    public boolean isBackedUp(PhotoEntry photo) {
        var entry = photos.entry(photo.id());
        return entry != null && holdings.holders(photo.fullHash(), false).stream()
                .filter(device -> isCounted(entry, device)).count() >= PhotoHoldingStore.REQUIRED_COPIES;
    }

    /**
     * Whether a device could still supply the full file of a photo, possibly once it can be
     * reached. Not the case if the member who has added the photo is not a member anymore,
     * and no other device stores it.
     */
    boolean canBeSupplied(PhotoEntryProto photo) {
        if (isLibrary())
            return true;
        if (isExcluded() && !isAccessRestored())
            return false;
        return members.role(ProfileId.fromProto(photo.getAddedBy())) != null
                || !holdings.holders(PhotoHash.fromProto(photo.getPhoto().getFullHash()), false).isEmpty();
    }

    /**
     * The photos of an album nobody can supply anymore once a member has been removed, the
     * latest first. Without those in the recycle bin.
     */
    List<PhotoHash> onlyFrom(ProfileId member) {
        return photos.timeline(null, Integer.MAX_VALUE).stream().map(PhotoStore.Position::original).filter(original -> {
            var entry = photos.entry(original);
            var holders = holdings.holders(PhotoHash.fromProto(entry.getPhoto().getFullHash()), false);
            // devices with another profile remain
            if (holders.stream().anyMatch(device -> !participantProfiles(device).equals(Set.of(member))))
                return false;
            // the holding could not have been recorded yet
            return !holders.isEmpty() || member.toProto().equals(entry.getAddedBy());
        }).toList();
    }

    @Override
    protected boolean hasOnlyCopies(Set<ParticipantId> removed) {
        return !onlyCopies(removed, 1).isEmpty();
    }

    /**
     * The number of photos which are lost if this device does not store them anymore.
     */
    public int countOnlyCopies() {
        return onlyCopies().size();
    }

    /** The photos no other device stores. */
    List<PhotoHash> onlyCopies() {
        return onlyCopies(Set.of(), Integer.MAX_VALUE);
    }

    /**
     * What happens to the photos stored by a device if it does not take part anymore.
     *
     * @param lost   the number of photos no other device stores
     * @param single the number of photos of which only one copy remains
     */
    public record Remaining(int lost, int single) {
    }

    /** What happens if a device, possibly this one, is removed. */
    public Remaining remainingWithout(ParticipantId removed) {
        return remainingWithout(removed, null);
    }

    /** @param other the photos in this unit are not counted, can be {@code null} */
    Remaining remainingWithout(ParticipantId removed, PhotoSyncUnit other) {
        int lost = 0;
        int single = 0;
        PhotoHash position = null;
        do {
            var step = holdings.next(removed, position, MAX_HASHES);
            for (var fullHash : step.fullHashes()) {
                for (var entry : photos.entriesOf(fullHash)) {
                    var used = PhotoHash.fromProto(entry.getPhoto().getFullHash());
                    var holders = holdings.holders(used, false);
                    // otherwise, the photo is counted for the other full file
                    if (!used.equals(fullHash) && holders.contains(removed)
                            || other != null && !other.photos.entriesOf(used).isEmpty())
                        continue;
                    long others = holders.stream().filter(device -> !device.equals(removed)).count();
                    if (others == 0)
                        lost++;
                    else if (others == 1 && holders.contains(removed))
                        single++;
                }
            }
            position = step.position();
        } while (position != null);
        return new Remaining(lost, single);
    }

    private List<PhotoHash> onlyCopies(Set<ParticipantId> removed, int limit) {
        var ignored = new HashSet<>(removed);
        ignored.add(participantId);
        var result = new ArrayList<PhotoHash>();
        PhotoHash position = null;
        do {
            var step = holdings.next(participantId, position, MAX_HASHES);
            for (var fullHash : step.fullHashes()) {
                // otherwise, others have another version of the photo
                if (!ignored.containsAll(holdings.holders(fullHash, false)))
                    continue;
                for (var entry : photos.entriesOf(fullHash)) {
                    if (ignored.containsAll(holdings.holders(PhotoHash.fromProto(entry.getPhoto().getFullHash()),
                            false)))
                        result.add(PhotoHash.fromProto(entry.getPhoto().getOriginalHash()));
                }
                if (result.size() >= limit)
                    return result;
            }
            position = step.position();
        } while (position != null);
        return result;
    }

    // ------------------------------------------------------------------
    // Local operations
    // ------------------------------------------------------------------

    /**
     * A photo to be added.
     *
     * @param thumbnail the JPEG file
     */
    record Addition(PhotoProto photo, byte[] thumbnail, PhotoStorageProto storage) {
    }

    /**
     * Adds photos, up to {@link #MAX_ADDED_PHOTOS}.
     *
     * @param backup whether to ignore photos which were deleted. Otherwise, they are
     *               restored
     */
    void add(ProfileId profile, List<Addition> photos, boolean backup) {
        if (photos.isEmpty() || photos.size() > MAX_ADDED_PHOTOS)
            throw new IllegalArgumentException("Invalid number of photos " + photos.size());
        var operation = PhotoAddOperationProto.newBuilder().setBackup(backup)
                .setAddedAt(System.currentTimeMillis());
        for (var photo : photos) {
            if (!PhotoStore.isValid(photo.photo))
                throw new IllegalArgumentException("Invalid photo");
            operation.addPhotos(PhotoAddProto.newBuilder().setPhoto(photo.photo).setStorage(photo.storage)
                    .setThumbnail(DataPart.of(photo.thumbnail).toProto()));
        }
        // only used within the transaction
        var thumbnails = new BlobPartMap<Long>(storage, THUMBNAILS_CONFIG);
        for (int i = 0; i < photos.size(); i++)
            thumbnails.write(0L, i + 1, 0, photos.get(i).thumbnail);
        record(PhotoOperationProto.newBuilder().setAdd(operation).build().toByteString(), profile, thumbnails, 0L);
        thumbnails.remove(0L);
    }

    /** Moves photos to the recycle bin. */
    void delete(ProfileId profile, List<PhotoHash> originals, long now) {
        record(profile, PhotoOperationProto.newBuilder().setDelete(PhotoDeleteOperationProto.newBuilder()
                .addAllOriginalHashes(toProto(originals)).setDeletedAt(now)));
    }

    void restore(ProfileId profile, List<PhotoHash> originals) {
        record(profile, PhotoOperationProto.newBuilder().setRestore(PhotoRestoreOperationProto.newBuilder()
                .addAllOriginalHashes(toProto(originals))));
    }

    /** Removes photos from the recycle bin for good. Those which are not there are ignored. */
    void purge(ProfileId profile, List<PhotoHash> originals) {
        checkCount(originals);
        var operation = PhotoPurgeOperationProto.newBuilder();
        for (var original : originals) {
            var entry = photos.entry(original);
            if (entry != null && entry.hasDeletion() && mayModify(entry, profile))
                operation.addPhotos(PhotoPurgeProto.newBuilder().setOriginalHash(original.toProto())
                        .setDeletedBy(entry.getDeletion().getOperation()));
        }
        if (operation.getPhotosCount() > 0)
            record(profile, PhotoOperationProto.newBuilder().setPurge(operation));
    }

    /** Records that this device stores full files. */
    void hold(List<PhotoHash> fullHashes, boolean keep) {
        record(PhotoOperationProto.newBuilder().setHold(PhotoHoldOperationProto.newBuilder()
                .addAllFullHashes(toProto(fullHashes)).setKeep(keep)));
    }

    /** Records that this device does not store full files anymore. */
    void lost(List<PhotoHash> fullHashes) {
        record(PhotoOperationProto.newBuilder().setLost(PhotoLostOperationProto.newBuilder()
                .addAllFullHashes(toProto(fullHashes))));
    }

    void setQuality(PhotoQuality quality) {
        record(PhotoOperationProto.newBuilder().setSettings(quality.toProto()));
    }

    /** Changes what this device keeps and accepts. */
    void setDevice(PhotoKeep keep, boolean noSpace) {
        setDevice(keep, noSpace, holdings.profileParticipant(participantId));
    }

    /** @param profileParticipant see {@link PhotoHoldingStore#profileParticipant} */
    void setDevice(PhotoKeep keep, boolean noSpace, ParticipantId profileParticipant) {
        var device = PhotoDeviceProto.newBuilder().setKeep(keep.toProto()).setNoSpace(noSpace);
        if (keep == PhotoKeep.ALL) {
            var previous = holdings.device(participantId);
            device.setKeepsSince(previous != null && this.keep() == PhotoKeep.ALL ? previous.getKeepsSince()
                    : System.currentTimeMillis());
        }
        if (profileParticipant != null)
            device.setProfileParticipantId(ByteString.copyFrom(profileParticipant.bytes()));
        record(PhotoOperationProto.newBuilder().setDevice(device));
    }

    private void record(PhotoOperationProto.Builder operation) {
        record(deviceProfile(), operation);
    }

    private void record(ProfileId profile, PhotoOperationProto.Builder operation) {
        record(operation.build().toByteString(), profile);
    }

    @Override
    protected void recordSetMember(ProfileId profile, SharedUnitMemberSetOperationProto operation) {
        record(profile, PhotoOperationProto.newBuilder().setMemberSet(operation));
    }

    @Override
    protected void recordRemoveMember(ProfileId profile, SharedUnitMemberRemoveOperationProto operation) {
        record(profile, PhotoOperationProto.newBuilder().setMemberRemove(operation));
    }

    private static List<ByteString> toProto(List<PhotoHash> hashes) {
        checkCount(hashes);
        return hashes.stream().map(PhotoHash::toProto).toList();
    }

    private static void checkCount(List<PhotoHash> hashes) {
        if (hashes.isEmpty() || hashes.size() > MAX_HASHES)
            throw new IllegalArgumentException("Invalid number of photos " + hashes.size());
    }

    // ------------------------------------------------------------------
    // Applying operations
    // ------------------------------------------------------------------

    @Override
    protected List<DataPart> dataParts(ByteString data) {
        try {
            var operation = PhotoOperationProto.parseFrom(data);
            return operation.getAdd().getPhotosList().stream()
                    .map(photo -> DataPart.fromProto(photo.getThumbnail())).toList();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("Malformed operation", e);
        }
    }

    @Override
    protected void applyOperation(TimestampP2P timestamp, ProfileId profile, ByteString data) {
        var author = timestamp.participantId();
        try {
            // the signature only proves that the profile has made the change
            if (!isLibrary() && (members.role(profile) == null || !participantProfiles(author).contains(profile)))
                return;
            var operation = PhotoOperationProto.parseFrom(data);
            switch (operation.getOperationCase()) {
                case ADD -> {
                    if (operation.getAdd().getPhotosCount() <= MAX_ADDED_PHOTOS
                            && (isLibrary() || members.canWrite(profile)))
                        photos.applyAdd(timestamp, profile, operation.getAdd());
                }
                case DELETE -> photos.applyDelete(timestamp, profile, operation.getDelete());
                case RESTORE -> photos.applyRestore(profile, operation.getRestore().getOriginalHashesList());
                case PURGE -> photos.applyPurge(timestamp, profile, operation.getPurge().getPhotosList());
                case HOLD -> photos.applyHold(author, operation.getHold().getFullHashesList(),
                        operation.getHold().getKeep());
                case LOST -> photos.applyLost(author, operation.getLost().getFullHashesList());
                case SETTINGS -> {
                    if (isLibrary() || members.role(profile) == SharedUnitRole.MANAGER)
                        photos.applySettings(operation.getSettings());
                }
                case MEMBERSET -> {
                    if (!isLibrary())
                        applySetMember(profile, operation.getMemberSet());
                }
                case MEMBERREMOVE -> {
                    if (!isLibrary())
                        applyRemoveMember(timestamp, profile, operation.getMemberRemove());
                }
                case DEVICE -> {
                    PhotoKeep.fromProto(operation.getDevice().getKeep());
                    holdings.setDevice(author, operation.getDevice());
                }
                default -> {
                    // unknown: ignore
                }
            }
        } catch (InvalidProtocolBufferException | IllegalArgumentException e) {
            // malformed: ignore. Thrown before changing the state.
        }
    }

    @Override
    protected void participantsChanged() {
        photos.removeAcknowledged();
    }

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    @Override
    protected StateBlock createStateBlock() {
        var state = new StateBlock();
        members.save(state.members);
        photos.save(state.photos);
        holdings.save(state.holdings);
        return state;
    }

    @Override
    protected void loadState(StateBlock state) {
        members.load(state.members);
        photos.load(state.photos);
        holdings.load(state.holdings);
    }

    @Override
    protected void addChecks(List<StateCheck<?>> checks) {
        members.addChecks(checks);
        photos.addChecks(checks);
        holdings.addChecks(checks, photos::isUsed);
    }

    @Override
    protected void restoreDerivedValues() {
        // there are none
    }

    @Override
    protected long writeRootBlock(Consumer<Slots> fillCommonSlots) {
        var rootBlock = new RootBlock();
        fillCommonSlots.accept(rootBlock.common);
        return storage.writeNewBlock(rootBlock);
    }

    /** The type of the block stored by {@link #save}. */
    public static BlockType<?> rootBlockType() {
        return RootBlock.TYPE;
    }

    static class RootBlock extends SlotBlock<RootBlock> {
        static final BlockType<RootBlock> TYPE = new SlotBlockType<>(Area.DATA, false, RootBlock::new);

        final Slots common = new Slots(this, StateBlock.STATE_TYPE);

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
        final PhotoStore.Slots photos = new PhotoStore.Slots(this);
        final PhotoHoldingStore.Slots holdings = new PhotoHoldingStore.Slots(this);

        @Override
        public BlockType<StateBlock> getBlockType() {
            return TYPE;
        }
    }
}
