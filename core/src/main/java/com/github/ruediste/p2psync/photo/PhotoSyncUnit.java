package com.github.ruediste.p2psync.photo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Photo.PhotoAddOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoAddProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoDeleteOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoDeviceProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoHoldOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoLostOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoPurgeOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoPurgeProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoRestoreOperationProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoSettingsProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoStorageProto;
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
 * The sync unit of the photo library of a profile, see {@code doc/photos.md}. The state
 * describes the photos and which devices store the full files. These are not part of
 * the unit, but in the {@link PhotoContentStore}. Must only be accessed while holding
 * the device lock, as all device state.
 */
public final class PhotoSyncUnit extends OperationBasedSyncUnit<PhotoSyncUnit.StateBlock> {
    /** The number of photos which can be added by a single operation. */
    public static final int MAX_ADDED_PHOTOS = 50;
    /** Limits the size of the other operations, which contain a hash per photo. */
    static final int MAX_HASHES = 500;

    private static final BlobPartMap.Config<Long> THUMBNAILS_CONFIG = new BlobPartMap.Config<>(Area.META,
            KeyType.longs());

    /** The profile owning the library. */
    public final ProfileId owner;
    public final PhotoStore photos;
    public final PhotoHoldingStore holdings;

    private final DataStorage storage;
    private final PrivKey accessKey;

    private PhotoSyncUnit(DataStorage storage, ProfileId owner, ParticipantId participantId, PrivKey accessKey) {
        super(SyncUnitType.PHOTO_LIBRARY, storage, StateBlock.STATE_TYPE, libraryId(owner), participantId);
        this.storage = storage;
        this.owner = Objects.requireNonNull(owner, "owner");
        this.accessKey = Objects.requireNonNull(accessKey, "accessKey");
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
        var unit = new PhotoSyncUnit(storage, owner, ParticipantId.generate(), accessKey);
        unit.initialize(joining, deviceName);
        return unit;
    }

    /** Loads a sync unit saved by {@link #save}. */
    public static PhotoSyncUnit load(DataStorage storage, ProfileId owner, PrivKey accessKey, long rootBlockOffset) {
        RootBlock rootBlock = storage.readBlock(rootBlockOffset, RootBlock.TYPE);
        var unit = new PhotoSyncUnit(storage, owner, participantId(rootBlock.common), accessKey);
        unit.load(rootBlock.common);
        return unit;
    }

    // ------------------------------------------------------------------
    // Profile
    // ------------------------------------------------------------------

    @Override
    public Set<ProfileId> accessProfiles() {
        return Set.of(owner);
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
    public PhotoSyncUnit createSuccessor(String deviceName) {
        return create(storage, owner, accessKey, true, deviceName);
    }

    /** Whether this device can make changes at the moment. */
    public boolean canRecord() {
        return !isJoining() && !hasLeft() && !isExcluded() && !isRemoved();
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
        return holdings.holders(photo.fullHash(), false).size() >= PhotoHoldingStore.REQUIRED_COPIES;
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
                    if (!used.equals(fullHash) && holders.contains(removed))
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
    void add(List<Addition> photos, boolean backup) {
        if (photos.isEmpty() || photos.size() > MAX_ADDED_PHOTOS)
            throw new IllegalArgumentException("Invalid number of photos " + photos.size());
        var operation = PhotoAddOperationProto.newBuilder().setBackup(backup);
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
        record(PhotoOperationProto.newBuilder().setAdd(operation).build().toByteString(), owner, thumbnails, 0L);
        thumbnails.remove(0L);
    }

    /** Moves photos to the recycle bin. */
    void delete(List<PhotoHash> originals, long now) {
        record(PhotoOperationProto.newBuilder().setDelete(PhotoDeleteOperationProto.newBuilder()
                .addAllOriginalHashes(toProto(originals)).setDeletedAt(now)));
    }

    void restore(List<PhotoHash> originals) {
        record(PhotoOperationProto.newBuilder().setRestore(PhotoRestoreOperationProto.newBuilder()
                .addAllOriginalHashes(toProto(originals))));
    }

    /** Removes photos from the recycle bin for good. Those which are not there are ignored. */
    void purge(List<PhotoHash> originals) {
        checkCount(originals);
        var operation = PhotoPurgeOperationProto.newBuilder();
        for (var original : originals) {
            var entry = photos.entry(original);
            if (entry != null && entry.hasDeletion())
                operation.addPhotos(PhotoPurgeProto.newBuilder().setOriginalHash(original.toProto())
                        .setDeletedBy(entry.getDeletion().getOperation()));
        }
        if (operation.getPhotosCount() > 0)
            record(PhotoOperationProto.newBuilder().setPurge(operation));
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

    void setSmallerFiles(boolean smallerFiles) {
        record(PhotoOperationProto.newBuilder().setSettings(PhotoSettingsProto.newBuilder()
                .setSmallerFiles(smallerFiles)));
    }

    /** Changes what this device keeps and accepts. */
    void setDevice(PhotoKeep keep, boolean noSpace) {
        setDevice(keep, noSpace, holdings.profileParticipant(participantId));
    }

    /** @param profileParticipant see {@link PhotoHoldingStore#profileParticipant} */
    void setDevice(PhotoKeep keep, boolean noSpace, ParticipantId profileParticipant) {
        var device = PhotoDeviceProto.newBuilder().setKeep(keep.toProto()).setNoSpace(noSpace);
        if (profileParticipant != null)
            device.setProfileParticipantId(ByteString.copyFrom(profileParticipant.bytes()));
        record(PhotoOperationProto.newBuilder().setDevice(device));
    }

    private void record(PhotoOperationProto.Builder operation) {
        record(operation.build().toByteString(), owner);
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
            var operation = PhotoOperationProto.parseFrom(data);
            switch (operation.getOperationCase()) {
                case ADD -> {
                    if (operation.getAdd().getPhotosCount() <= MAX_ADDED_PHOTOS)
                        photos.applyAdd(timestamp, profile, operation.getAdd());
                }
                case DELETE -> photos.applyDelete(timestamp, operation.getDelete());
                case RESTORE -> photos.applyRestore(operation.getRestore().getOriginalHashesList());
                case PURGE -> photos.applyPurge(timestamp, operation.getPurge().getPhotosList());
                case HOLD -> photos.applyHold(author, operation.getHold().getFullHashesList(),
                        operation.getHold().getKeep());
                case LOST -> photos.applyLost(author, operation.getLost().getFullHashesList());
                case SETTINGS -> photos.applySettings(operation.getSettings());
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
        photos.save(state.photos);
        holdings.save(state.holdings);
        return state;
    }

    @Override
    protected void loadState(StateBlock state) {
        photos.load(state.photos);
        holdings.load(state.holdings);
    }

    @Override
    protected void addChecks(List<StateCheck<?>> checks) {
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

        final PhotoStore.Slots photos = new PhotoStore.Slots(this);
        final PhotoHoldingStore.Slots holdings = new PhotoHoldingStore.Slots(this);

        @Override
        public BlockType<StateBlock> getBlockType() {
            return TYPE;
        }
    }
}
