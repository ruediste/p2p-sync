package com.github.ruediste.p2psync.device;

import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.folder.FolderUsers;
import com.github.ruediste.p2psync.folder.SharedFolderSyncUnit;
import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Device.DeviceConfigurationProto;
import com.github.ruediste.p2psync.proto.Device.DeviceUserConfigurationProto;
import com.github.ruediste.p2psync.proto.Device.DeviceUserConfigurationsProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTree.NodeBlock;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.ValueType;
import com.github.ruediste.p2psync.storage.BlockChain;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage.RootRefHandle;
import com.github.ruediste.p2psync.sync.SaveArgs;
import com.github.ruediste.p2psync.sync.SyncUnit;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.github.ruediste.p2psync.user.DeviceUserConfigs;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.google.protobuf.InvalidProtocolBufferException;

public class DeviceState {

    public boolean deviceUserConfigurationsChanged;
    public DeviceUserConfigurationsProto deviceUserConfigurations;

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

    /** A user of this device. */
    public record LocalUser(UserId id, PrivKey key, DeviceUserConfigurationProto config) {
    }

    /**
     * Derived from {@link #deviceUserConfigurations}, as this takes some time.
     * {@code null} if not known yet.
     */
    private List<LocalUser> localUsers;

    /** Passed to the folders. */
    final FolderUsers folderUsers = new FolderUsers() {
        @Override
        public PrivKey userKey(UserId user) {
            return DeviceState.this.userKey(user);
        }

        @Override
        public Set<UserId> localUsers(FullGuid folderId) {
            return DeviceState.this.localUsers().stream().map(LocalUser::id)
                    .filter(user -> syncUnits.get(UserSyncUnit.syncUnitId(user)) instanceof UserSyncUnit unit
                            && unit.folders.get(folderId) != null)
                    .collect(Collectors.toSet());
        }

        @Override
        public Set<UserId> invitingMembers(FullGuid folderId) {
            return localUsers(folderId).stream()
                    .map(user -> (UserSyncUnit) syncUnits.get(UserSyncUnit.syncUnitId(user)))
                    .flatMap(unit -> unit.folders.get(folderId).members().stream()).collect(Collectors.toSet());
        }
    };

    public RootRefHandle<?> deviceUserConfigurationsRef;
    public RootRefHandle<NodeBlock> syncUnitMapRef;
    public RootRefHandle<?> deviceConfigurationRef;
    private DataStorage storage;

    public DeviceState(DataStorage storage) {
        this.storage = storage;
        syncUnitTree = new BTree<>(storage, syncUnitTreeConfig, 0);
        deviceUserConfigurationsRef = storage.getRootRefHandle(1, BlockChain.TYPE);
        syncUnitMapRef = storage.getRootRefHandle(2, DeviceState.syncUnitTreeConfig.blockType);
        deviceConfigurationRef = storage.getRootRefHandle(3, BlockChain.TYPE);
    }

    /**
     * Writes the initial content of a newly created device database. Called by
     * {@link DataStorage#newFileInitialized} while the storage formats a new file,
     * before {@link #load()}; the storage commits the result. Must not commit.
     *
     * <p>
     * A new device starts without users (the application asks to create or import
     * one) and without sync units, both represented by root offsets of 0. The device
     * key pair is generated here and never changes afterwards.
     */
    void initializeNewStorage() {
        deviceUserConfigurationsRef.blockOffset = 0;
        syncUnitMapRef.blockOffset = 0;
        var config = DeviceConfigurationProto.newBuilder()
                .setKeyPair(DeviceUserConfigs.toProto(PrivKey.generate(KeyType.ED25519)))
                .build();
        deviceConfigurationRef.blockOffset = BlockChain.write(storage, config.toByteArray());
    }

    void load() {
        // Offset 0 stands for an empty configuration list, which serializes to no
        // bytes. A fresh device has no users: the application asks to create a new
        // user or to import one.
        if (deviceUserConfigurationsRef.blockOffset == 0) {
            deviceUserConfigurations = DeviceUserConfigurationsProto.getDefaultInstance();
        } else {
            try {
                deviceUserConfigurations = DeviceUserConfigurationsProto.parseFrom(
                        BlockChain.read(storage, deviceUserConfigurationsRef.blockOffset));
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
        devicePrivateKey = DeviceUserConfigs.privateKey(deviceConfiguration.getKeyPair());
        deviceId = DeviceId.fromPublicKey(devicePrivateKey.publicKey());

        syncUnitTree.rootOffset = syncUnitMapRef.blockOffset;
        syncUnits.clear();
        removedSyncUnits.clear();
        localUsersChanged();
        for (var entry : syncUnitTree) {
            switch (entry.value.type()) {
                case USER -> {
                    var owner = UserSyncUnit.owner(entry.key);
                    var userKey = userKey(owner);
                    if (userKey == null)
                        throw new IllegalStateException("The device database contains the USER sync unit of user "
                                + owner + ", which is not a user of this device");
                    syncUnits.put(entry.key,
                            UserSyncUnit.load(storage, owner, userKey, entry.value.rootBlockOffset()));
                }
                case SHARED_FOLDER -> syncUnits.put(entry.key,
                        SharedFolderSyncUnit.load(storage, entry.key, folderUsers, entry.value.rootBlockOffset()));
            }
        }
    }

    /**
     * The private key of the given user, or {@code null} if this device has no such
     * user.
     */
    public PrivKey userKey(UserId userId) {
        return localUsers().stream().filter(user -> user.id.equals(userId)).map(LocalUser::key).findFirst()
                .orElse(null);
    }

    /** Has to be called when {@link #deviceUserConfigurations} changed. */
    void localUsersChanged() {
        localUsers = null;
    }

    List<LocalUser> localUsers() {
        if (localUsers == null)
            localUsers = deviceUserConfigurations.getConfigsList().stream()
                    .map(config -> new LocalUser(DeviceUserConfigs.userId(config),
                            DeviceUserConfigs.privateKey(config.getKeyPair()), config))
                    .toList();
        return localUsers;
    }

    /**
     * Whether there are changes which have not been passed to the storage yet by
     * {@link #save}.
     */
    boolean hasUnsavedChanges() {
        return deviceUserConfigurationsChanged || !removedSyncUnits.isEmpty()
                || syncUnits.values().stream().anyMatch(SyncUnit::hasUnsavedChanges);
    }

    public void save(SaveArgs args) {
        // update user configs
        if (deviceUserConfigurationsChanged) {
            byte[] data = deviceUserConfigurations.toByteArray();
            deviceUserConfigurationsRef.blockOffset = data.length == 0 ? 0 : BlockChain.write(storage, data);
            deviceUserConfigurationsChanged = false;
        }

        // save sync units
        for (var id : removedSyncUnits)
            syncUnitTree.remove(id);
        removedSyncUnits.clear();
        for (var entry : syncUnits.entrySet()) {
            entry.getValue().save(args).ifPresent(
                    offset -> syncUnitTree.put(entry.getKey(), new SyncUnitEntry(entry.getValue().type, offset)));
        }
        syncUnitMapRef.blockOffset = syncUnitTree.rootOffset;
    }

    public static record SyncUnitEntry(SyncUnitType type, Long rootBlockOffset) {
    }

    public static BTreeConfig<FullGuid, SyncUnitEntry> syncUnitTreeConfig = BTreeConfig.create(
            Area.META,
            FullGuid.KEY_TYPE,
            new ValueType<Object, SyncUnitEntry>() {

                @Override
                public ByteBuffer serialize(Object key, SyncUnitEntry value) {
                    ByteBuffer buffer = ByteBuffer.allocate(Long.BYTES + Integer.BYTES);
                    buffer.putInt(value.type.id);
                    buffer.putLong(value.rootBlockOffset);
                    buffer.flip();
                    return buffer;
                }

                @Override
                public SyncUnitEntry deserialize(Object key, ByteBuffer buffer) {
                    int typeId = buffer.getInt();
                    long rootBlockOffset = buffer.getLong();
                    return new SyncUnitEntry(SyncUnitType.fromId(typeId), rootBlockOffset);
                }

                @Override
                public List<BlockRef> getReferencedBlocks(Object key, SyncUnitEntry value, DataStorage storage) {
                    switch (value.type) {
                        case USER:
                            return List.of(new BlockRef(value.rootBlockOffset, UserSyncUnit.rootBlockType()));
                        case SHARED_FOLDER:
                            return List.of(
                                    new BlockRef(value.rootBlockOffset, SharedFolderSyncUnit.rootBlockType()));
                        default:
                            throw new IllegalStateException("Unsupported sync unit type " + value.type);
                    }
                }

            });
}
