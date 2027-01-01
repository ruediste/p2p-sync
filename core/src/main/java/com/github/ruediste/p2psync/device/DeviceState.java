package com.github.ruediste.p2psync.device;

import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.folder.SharedFolderSyncUnit;
import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.photo.PhotoContentStore;
import com.github.ruediste.p2psync.photo.PhotoSourceStore;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Device.DeviceConfigurationProto;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationProto;
import com.github.ruediste.p2psync.proto.Device.DeviceProfileConfigurationsProto;
import com.github.ruediste.p2psync.sharing.SharedUnitListStore;
import com.github.ruediste.p2psync.sharing.SharedUnitProfiles;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTree.NodeBlock;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.ValueType;
import com.github.ruediste.p2psync.storage.BlockChain;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage.RootRefHandle;
import com.github.ruediste.p2psync.storage.NewerVersionException;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;
import com.github.ruediste.p2psync.sync.SaveArgs;
import com.github.ruediste.p2psync.sync.SyncUnit;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.google.protobuf.InvalidProtocolBufferException;

public class DeviceState {

    public boolean deviceProfileConfigurationsChanged;
    public DeviceProfileConfigurationsProto deviceProfileConfigurations;

    /**
     * The device configuration. Never changes after the device database was created.
     */
    public DeviceConfigurationProto deviceConfiguration;
    /**
     * The private key of the device key pair, derived from
     * {@link #deviceConfiguration}.
     */
    public PrivKey devicePrivateKey;
    /** The id of this device, derived from {@link #deviceConfiguration}. */
    public DeviceId deviceId;

    public Map<FullGuid, SyncUnit> syncUnits = new HashMap<>();
    /**
     * Sync units removed from {@link #syncUnits}, to be removed from storage on the
     * next save.
     */
    public Set<FullGuid> removedSyncUnits = new HashSet<>();
    public BTree<FullGuid, SyncUnitEntry> syncUnitTree;

    /** A profile of this device. */
    public record LocalProfile(ProfileId id, PrivKey key, DeviceProfileConfigurationProto config) {
    }

    /**
     * Derived from {@link #deviceProfileConfigurations}, as this takes some time.
     * {@code null} if not known yet.
     */
    private List<LocalProfile> localProfiles;

    /** Passed to the folders. */
    final SharedUnitProfiles folderProfiles = profiles(unit -> unit.folders);
    final SharedUnitProfiles albumProfiles = profiles(unit -> unit.albums);

    private SharedUnitProfiles profiles(Function<ProfileSyncUnit, SharedUnitListStore> list) {
        return new SharedUnitProfiles() {
            @Override
            public PrivKey accessKey(ProfileId profile) {
                return DeviceState.this.accessKey(profile);
            }

            @Override
            public Set<ProfileId> localProfiles(FullGuid id) {
                return DeviceState.this.localProfiles().stream().map(LocalProfile::id)
                        .filter(profile -> syncUnits.get(ProfileSyncUnit.syncUnitId(
                                profile)) instanceof ProfileSyncUnit unit && list.apply(unit).get(id) != null)
                        .collect(Collectors.toSet());
            }

            @Override
            public Set<ProfileId> invitingMembers(FullGuid id) {
                return localProfiles(id).stream()
                        .map(profile -> (ProfileSyncUnit) syncUnits.get(ProfileSyncUnit.syncUnitId(profile)))
                        .flatMap(unit -> list.apply(unit).get(id).members().stream()).collect(Collectors.toSet());
            }
        };
    }

    public RootRefHandle<?> deviceProfileConfigurationsRef;
    public RootRefHandle<NodeBlock> syncUnitMapRef;
    public RootRefHandle<?> deviceConfigurationRef;
    private final RootRefHandle<?> photoContentsRef;
    private final RootRefHandle<?> photoSourcesRef;
    /** The full files and previews of the photos. */
    public final PhotoContentStore photoContents;
    /** Which photos were imported on this device, and the settings. */
    public final PhotoSourceStore photoSources;
    private DataStorage storage;

    public DeviceState(DataStorage storage) {
        this.storage = storage;
        syncUnitTree = new BTree<>(storage, syncUnitTreeConfig, 0);
        deviceProfileConfigurationsRef = storage.getRootRefHandle(1, BlockChain.TYPE);
        syncUnitMapRef = storage.getRootRefHandle(2, DeviceState.syncUnitTreeConfig.blockType);
        deviceConfigurationRef = storage.getRootRefHandle(3, BlockChain.TYPE);
        photoContentsRef = storage.getRootRefHandle(4, PhotoContentStore.rootBlockType());
        photoSourcesRef = storage.getRootRefHandle(5, PhotoSourceStore.rootBlockType());
        photoContents = new PhotoContentStore(storage);
        photoSources = new PhotoSourceStore(storage);
    }

    /**
     * Writes the initial content of a newly created device database. Called by
     * {@link DataStorage#newFileInitialized} while the storage formats a new file,
     * before {@link #load()}; the storage commits the result. Must not commit.
     *
     * <p>
     * A new device starts without profiles (the application asks to create or import
     * one) and without sync units, both represented by root offsets of 0. The device
     * key pair is generated here and never changes afterwards.
     */
    void initializeNewStorage() {
        deviceProfileConfigurationsRef.blockOffset = 0;
        syncUnitMapRef.blockOffset = 0;
        var config = DeviceConfigurationProto.newBuilder()
                .setKeyPair(DeviceProfileConfigs.toProto(PrivKey.generate(KeyType.ED25519)))
                .build();
        deviceConfigurationRef.blockOffset = BlockChain.write(storage, config.toByteArray());
    }

    void load() {
        // Offset 0 stands for an empty configuration list, which serializes to no
        // bytes. A fresh device has no profiles: the application asks to create a new
        // profile or to import one.
        if (deviceProfileConfigurationsRef.blockOffset == 0) {
            deviceProfileConfigurations = DeviceProfileConfigurationsProto.getDefaultInstance();
        } else {
            try {
                deviceProfileConfigurations = DeviceProfileConfigurationsProto.parseFrom(
                        BlockChain.read(storage, deviceProfileConfigurationsRef.blockOffset));
            } catch (InvalidProtocolBufferException e) {
                throw new UncheckedIOException(e);
            }
        }
        if (deviceConfigurationRef.blockOffset == 0)
            throw new IllegalStateException("The device database does not contain a device key pair");
        try {
            deviceConfiguration = DeviceConfigurationProto.parseFrom(
                    BlockChain.read(storage, deviceConfigurationRef.blockOffset));
        } catch (InvalidProtocolBufferException e) {
            throw new UncheckedIOException(e);
        }
        devicePrivateKey = DeviceProfileConfigs.privateKey(deviceConfiguration.getKeyPair());
        deviceId = DeviceId.fromPublicKey(devicePrivateKey.publicKey());

        photoContents.load(photoContentsRef.blockOffset);
        photoSources.load(photoSourcesRef.blockOffset);
        photoContents.initializeCacheLimit(photoSources.cacheBytes());
        syncUnitTree.rootOffset = syncUnitMapRef.blockOffset;
        syncUnits.clear();
        removedSyncUnits.clear();
        localProfilesChanged();
        for (var entry : syncUnitTree) {
            switch (entry.value.type()) {
                case PROFILE -> {
                    var owner = ProfileSyncUnit.owner(entry.key);
                    var accessKey = requireAccessKey(owner, entry.value.type);
                    syncUnits.put(entry.key,
                            ProfileSyncUnit.load(storage, owner, accessKey, entry.value.rootBlockOffset()));
                }
                case PHOTO_LIBRARY -> {
                    var owner = PhotoSyncUnit.owner(entry.key);
                    syncUnits.put(entry.key, PhotoSyncUnit.load(storage, owner,
                            requireAccessKey(owner, entry.value.type), entry.value.rootBlockOffset()));
                }
                case PHOTO_ALBUM -> syncUnits.put(entry.key,
                        PhotoSyncUnit.loadAlbum(storage, entry.key, albumProfiles, entry.value.rootBlockOffset()));
                case SHARED_FOLDER -> syncUnits.put(entry.key,
                        SharedFolderSyncUnit.load(storage, entry.key, folderProfiles, entry.value.rootBlockOffset()));
            }
        }
        // the operations of a later version would be lost if they were treated as unknown ones
        for (var unit : syncUnits.values()) {
            if (unit instanceof OperationBasedSyncUnit<?> operationBased
                    && operationBased.announcedVersion() > operationBased.supportedVersion())
                throw new NewerVersionException("version of " + unit.type, operationBased.announcedVersion(),
                        operationBased.supportedVersion());
        }
    }

    private PrivKey requireAccessKey(ProfileId owner, SyncUnitType type) {
        var accessKey = accessKey(owner);
        if (accessKey == null)
            throw new IllegalStateException("The device database contains the " + type + " sync unit of profile "
                    + owner + ", which is not a profile of this device");
        return accessKey;
    }

    /**
     * The access key of the given profile, or {@code null} if this device has no such
     * profile.
     */
    public PrivKey accessKey(ProfileId profileId) {
        return localProfiles().stream().filter(profile -> profile.id.equals(profileId)).map(LocalProfile::key)
                .findFirst()
                .orElse(null);
    }

    /** Has to be called when {@link #deviceProfileConfigurations} changed. */
    void localProfilesChanged() {
        localProfiles = null;
    }

    List<LocalProfile> localProfiles() {
        if (localProfiles == null)
            localProfiles = deviceProfileConfigurations.getConfigsList().stream()
                    .map(config -> new LocalProfile(DeviceProfileConfigs.profileId(config),
                            DeviceProfileConfigs.privateKey(config.getAccessKey()), config))
                    .toList();
        return localProfiles;
    }

    /**
     * Whether there are changes which have not been passed to the storage yet by
     * {@link #save}.
     */
    boolean hasUnsavedChanges() {
        return deviceProfileConfigurationsChanged || !removedSyncUnits.isEmpty() || photoContents.hasUnsavedChanges()
                || photoSources.hasUnsavedChanges() || syncUnits.values().stream().anyMatch(SyncUnit::hasUnsavedChanges);
    }

    public void save(SaveArgs args) {
        // update profile configs
        if (deviceProfileConfigurationsChanged) {
            byte[] data = deviceProfileConfigurations.toByteArray();
            deviceProfileConfigurationsRef.blockOffset = data.length == 0 ? 0 : BlockChain.write(storage, data);
            deviceProfileConfigurationsChanged = false;
        }

        photoContentsRef.blockOffset = photoContents.save();
        photoSourcesRef.blockOffset = photoSources.save();

        // save sync units
        for (var id : removedSyncUnits)
            syncUnitTree.remove(id);
        removedSyncUnits.clear();
        for (var entry : syncUnits.entrySet()) {
            entry.getValue().save(args).ifPresent(
                    offset -> syncUnitTree.put(entry.getKey(), new SyncUnitEntry(entry.getValue().type,
                            entry.getValue().type.stateFormat, offset)));
        }
        syncUnitMapRef.blockOffset = syncUnitTree.rootOffset;
    }

    /** @param stateFormat see {@link SyncUnitType#stateFormat} */
    public static record SyncUnitEntry(SyncUnitType type, int stateFormat, long rootBlockOffset) {
    }

    public static BTreeConfig<FullGuid, SyncUnitEntry> syncUnitTreeConfig = BTreeConfig.create(
            Area.META,
            FullGuid.KEY_TYPE,
            new ValueType<Object, SyncUnitEntry>() {

                @Override
                public ByteBuffer serialize(Object key, SyncUnitEntry value) {
                    ByteBuffer buffer = ByteBuffer.allocate(Long.BYTES + 2 * Integer.BYTES);
                    buffer.putInt(value.type.id);
                    buffer.putInt(value.stateFormat);
                    buffer.putLong(value.rootBlockOffset);
                    buffer.flip();
                    return buffer;
                }

                @Override
                public SyncUnitEntry deserialize(Object key, ByteBuffer buffer) {
                    int typeId = buffer.getInt();
                    int stateFormat = buffer.getInt();
                    long rootBlockOffset = buffer.getLong();
                    return new SyncUnitEntry(SyncUnitType.fromId(typeId), stateFormat, rootBlockOffset);
                }

                @Override
                public List<BlockRef> getReferencedBlocks(Object key, SyncUnitEntry value, DataStorage storage) {
                    // once there are several state formats, the earlier ones need their own types
                    switch (value.type) {
                        case PROFILE:
                            return List.of(new BlockRef(value.rootBlockOffset, ProfileSyncUnit.rootBlockType()));
                        case PHOTO_LIBRARY, PHOTO_ALBUM:
                            return List.of(new BlockRef(value.rootBlockOffset, PhotoSyncUnit.rootBlockType()));
                        case SHARED_FOLDER:
                            return List.of(
                                    new BlockRef(value.rootBlockOffset, SharedFolderSyncUnit.rootBlockType()));
                        default:
                            throw new IllegalStateException("Unsupported sync unit type " + value.type);
                    }
                }

            });
}
