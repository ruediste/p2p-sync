package com.github.ruediste.p2psync.node;

import java.nio.ByteBuffer;
import java.util.Optional;

import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.proto.Sync.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.ValueType;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;

/*
 * Represents a synchronization unit for a user. Contains
 * <ul>
 * <li>list of sync units the user participates in</li>
 * <li>contact list</li>
 * </ul>
 */
public class UserSyncUnit extends OperationBasedSyncUnit {

    public static BTreeConfig<TimestampP2P, UserSyncUnitOperationProto> operationTreeConfig = BTreeConfig.create(
            Area.META,
            TimestampP2P.KEY_TYPE,
            UserSyncUnitOperationProto.parser());

    public static BTreeConfig<ShortGuid, ContactProto> contactSnapshotTreeConfig = BTreeConfig.create(
            Area.META,
            ShortGuid.KEY_TYPE,
            ContactProto.parser());

    public static BTreeConfig<TimestampP2P, Long> snapshotTreeConfig = BTreeConfig.create(
            Area.META,
            TimestampP2P.KEY_TYPE,
            ValueType.blockRef(contactSnapshotTreeConfig));

    BTree<TimestampP2P, UserSyncUnitOperationProto> operationTree;
    BTree<TimestampP2P, Long> snapshotTree;
    BTree<TimestampP2P, UserSyncUnitOperationProto> stagingTree;
    SnapshotRootBlock currentState;

    private DataStorage storage;

    protected UserSyncUnit(DataStorage storage) {
        super(SyncUnitType.USER);
        this.storage = storage;
        operationTree = new BTree<>(storage, operationTreeConfig, 0);
        snapshotTree = new BTree<>(storage, snapshotTreeConfig, 0);
        stagingTree = new BTree<>(storage, operationTreeConfig, 0);
        currentState = new SnapshotRootBlock();
    }

    public void loadFrom(long rootBlockOffset) {
        UserSyncUnitRootBlock rootBlock = new UserSyncUnitRootBlock().getBlockType()
                .deserialize(ByteBuffer.wrap(storage.readBlock(rootBlockOffset, Area.DATA)));
        operationTree.rootOffset = rootBlock.operationTree.blockOffset;
        snapshotTree.rootOffset = rootBlock.snapshotTree.blockOffset;
        stagingTree.rootOffset = rootBlock.stagingTree.blockOffset;
        currentState = new SnapshotRootBlock().getBlockType()
                .deserialize(ByteBuffer.wrap(storage.readBlock(rootBlock.currentState.blockOffset, Area.DATA)));
    }

    @Override
    public Optional<Long> save(SaveArgs args) {
        UserSyncUnitRootBlock rootBlock = new UserSyncUnitRootBlock();
        rootBlock.operationTree.blockOffset = operationTree.rootOffset;
        rootBlock.snapshotTree.blockOffset = snapshotTree.rootOffset;
        rootBlock.stagingTree.blockOffset = stagingTree.rootOffset;
        rootBlock.currentState.blockOffset = storage.writeNewBlock(Area.DATA, currentState);
        return Optional.of(storage.writeNewBlock(Area.DATA, rootBlock));
    }

    static class UserSyncUnitRootBlock extends SlotBlock<UserSyncUnitRootBlock> {

        // - operationTree
        RefSlot operationTree = refSlot(operationTreeConfig);
        // - snapshotTree
        RefSlot snapshotTree = refSlot(snapshotTreeConfig);

        // - stagingTree
        RefSlot stagingTree = refSlot(operationTreeConfig);

        // - currentState
        RefSlot currentState = refSlot(Area.DATA, new SnapshotRootBlock().getBlockType());

        @Override
        public BlockType<UserSyncUnitRootBlock> getBlockType() {
            return new SlotBlockType<>(UserSyncUnitRootBlock::new);
        }
    }

    static class SnapshotRootBlock extends SlotBlock<SnapshotRootBlock> {

        RefSlot contacts = refSlot(contactSnapshotTreeConfig);

        @Override
        public BlockType<SnapshotRootBlock> getBlockType() {
            return new SlotBlockType<>(SnapshotRootBlock::new);
        }
    }
}
