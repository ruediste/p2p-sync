package com.github.ruediste.p2psync.node;

import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.node.UserSyncUnit.UserSyncUnitRootBlock;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationsProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTree.NodeBlock;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.ValueType;
import com.github.ruediste.p2psync.storage.BlockChain;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage.RootRefHandle;
import com.google.protobuf.InvalidProtocolBufferException;

public class NodeState {

    public boolean nodeUserConfigurationsChanged;
    public NodeUserConfigurationsProto nodeUserConfigurations;

    public Map<FullGuid, SyncUnit> syncUnits = new HashMap<>();
    public BTree<FullGuid, SyncUnitEntry> syncUnitTree;

    public RootRefHandle<?> nodeUserConfigurationsRef;
    public RootRefHandle<NodeBlock> syncUnitMapRef;
    private DataStorage storage;

    public NodeState(DataStorage storage) {
        this.storage = storage;
        syncUnitTree = new BTree<>(storage, syncUnitTreeConfig, 0);
        nodeUserConfigurationsRef = storage.getRootRefHandle(1, BlockChain.TYPE);
        syncUnitMapRef = storage.getRootRefHandle(2, NodeState.syncUnitTreeConfig.blockType);
    }

    /**
     * Writes the initial content of a newly created node database. Called by
     * {@link DataStorage#newFileInitialized} while the storage formats a new file,
     * before {@link #load()}; the storage commits the result. Must not commit.
     *
     * <p>
     * A new node starts without users (the application asks to create or import
     * one) and without sync units, both represented by root offsets of 0, so
     * nothing needs to be written yet. Add initial content, such as the node key
     * pair, here.
     */
    void initializeNewStorage() {
        nodeUserConfigurationsRef.blockOffset = 0;
        syncUnitMapRef.blockOffset = 0;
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
        syncUnitTree.rootOffset = syncUnitMapRef.blockOffset;
    }

    public void save(SaveArgs args) {
        // update user configs
        if (nodeUserConfigurationsChanged) {
            byte[] data = nodeUserConfigurations.toByteArray();
            nodeUserConfigurationsRef.blockOffset = data.length == 0 ? 0 : BlockChain.write(storage, data);
            nodeUserConfigurationsChanged = false;
        }

        // save sync units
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
                            return List.of(new BlockRef(value.rootBlockOffset,
                                    new UserSyncUnitRootBlock().getBlockType()));
                        default:
                            return List.of();
                    }
                }

            });
}
