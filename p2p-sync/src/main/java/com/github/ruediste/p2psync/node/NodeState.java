package com.github.ruediste.p2psync.node;

import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Sync.NodeConfigurationProto;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationProto;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationsProto;
import com.github.ruediste.p2psync.storage.BTree.NodeBlock;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig.ValueType;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BlockChain;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage.RootRefHandle;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.sync.SaveArgs;
import com.github.ruediste.p2psync.sync.SyncUnit;
import com.github.ruediste.p2psync.sync.SyncUnitType;
import com.github.ruediste.p2psync.user.NodeUserConfigs;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.google.protobuf.InvalidProtocolBufferException;

public class NodeState {

    public boolean nodeUserConfigurationsChanged;
    public NodeUserConfigurationsProto nodeUserConfigurations;

    /** The node configuration. Never changes after the node database was created. */
    public NodeConfigurationProto nodeConfiguration;
    /** The private key of the node key pair, derived from {@link #nodeConfiguration}. */
    public PrivKey nodePrivateKey;
    /** The id of this node, derived from {@link #nodeConfiguration}. */
    public NodeId nodeId;

    public Map<FullGuid, SyncUnit> syncUnits = new HashMap<>();
    /** Sync units removed from {@link #syncUnits}, to be removed from storage on the next save. */
    public Set<FullGuid> removedSyncUnits = new HashSet<>();
    public BTree<FullGuid, SyncUnitEntry> syncUnitTree;

    public RootRefHandle<?> nodeUserConfigurationsRef;
    public RootRefHandle<NodeBlock> syncUnitMapRef;
    public RootRefHandle<?> nodeConfigurationRef;
    private DataStorage storage;

    public NodeState(DataStorage storage) {
        this.storage = storage;
        syncUnitTree = new BTree<>(storage, syncUnitTreeConfig, 0);
        nodeUserConfigurationsRef = storage.getRootRefHandle(1, BlockChain.TYPE);
        syncUnitMapRef = storage.getRootRefHandle(2, NodeState.syncUnitTreeConfig.blockType);
        nodeConfigurationRef = storage.getRootRefHandle(3, BlockChain.TYPE);
    }

    /**
     * Writes the initial content of a newly created node database. Called by
     * {@link DataStorage#newFileInitialized} while the storage formats a new file,
     * before {@link #load()}; the storage commits the result. Must not commit.
     *
     * <p>
     * A new node starts without users (the application asks to create or import
     * one) and without sync units, both represented by root offsets of 0. The node
     * key pair is generated here and never changes afterwards.
     */
    void initializeNewStorage() {
        nodeUserConfigurationsRef.blockOffset = 0;
        syncUnitMapRef.blockOffset = 0;
        var config = NodeConfigurationProto.newBuilder()
                .setKeyPair(NodeUserConfigs.toProto(PrivKey.generate(KeyType.ED25519)))
                .build();
        nodeConfigurationRef.blockOffset = BlockChain.write(storage, config.toByteArray());
    }

    void load() {
        // Offset 0 stands for an empty configuration list, which serializes to no
        // bytes. A fresh node has no users: the application asks to create a new
        // user or to import one.
        if (nodeUserConfigurationsRef.blockOffset == 0) {
            nodeUserConfigurations = NodeUserConfigurationsProto.getDefaultInstance();
        } else {
            try {
                nodeUserConfigurations = NodeUserConfigurationsProto.parseFrom(
                        BlockChain.read(storage, nodeUserConfigurationsRef.blockOffset));
            } catch (InvalidProtocolBufferException e) {
                throw new UncheckedIOException(e);
            }
        }
        if (nodeConfigurationRef.blockOffset == 0)
            throw new IllegalStateException("The node database does not contain a node key pair");
        try {
            nodeConfiguration = NodeConfigurationProto.parseFrom(
                    BlockChain.read(storage, nodeConfigurationRef.blockOffset));
        } catch (InvalidProtocolBufferException e) {
            throw new UncheckedIOException(e);
        }
        nodePrivateKey = NodeUserConfigs.privateKey(nodeConfiguration.getKeyPair());
        nodeId = NodeId.fromPublicKey(nodePrivateKey.publicKey());

        syncUnitTree.rootOffset = syncUnitMapRef.blockOffset;
        syncUnits.clear();
        removedSyncUnits.clear();
        for (var entry : syncUnitTree) {
            switch (entry.value.type()) {
                case USER -> {
                    var owner = UserSyncUnit.owner(entry.key);
                    var author = author(owner);
                    if (author == null)
                        throw new IllegalStateException("The node database contains the USER sync unit of user "
                                + owner + ", which is not a user of this node");
                    syncUnits.put(entry.key,
                            UserSyncUnit.load(storage, owner, author, entry.value.rootBlockOffset()));
                }
                default -> throw new IllegalStateException("Unsupported sync unit type " + entry.value.type());
            }
        }
    }

    /**
     * The author of operations of the given user on this node, or {@code null} if
     * this node has no such user.
     */
    public UserSyncUnit.Author author(UserId userId) {
        for (var config : nodeUserConfigurations.getConfigsList()) {
            if (NodeUserConfigs.userId(config).equals(userId))
                return author(config);
        }
        return null;
    }

    /** The author of operations of the user with the given configuration on this node. */
    public UserSyncUnit.Author author(NodeUserConfigurationProto config) {
        return new UserSyncUnit.Author(nodeId, NodeUserConfigs.privateKey(config.getKeyPair()));
    }

    /** Whether there are changes which have not been passed to the storage yet by {@link #save}. */
    boolean hasUnsavedChanges() {
        return nodeUserConfigurationsChanged || !removedSyncUnits.isEmpty()
                || syncUnits.values().stream().anyMatch(SyncUnit::hasUnsavedChanges);
    }

    public void save(SaveArgs args) {
        // update user configs
        if (nodeUserConfigurationsChanged) {
            byte[] data = nodeUserConfigurations.toByteArray();
            nodeUserConfigurationsRef.blockOffset = data.length == 0 ? 0 : BlockChain.write(storage, data);
            nodeUserConfigurationsChanged = false;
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
                        default:
                            return List.of();
                    }
                }

            });
}
