package com.github.ruediste.p2psync.node;

import java.nio.ByteBuffer;
import java.util.List;

import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.proto.Sync.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig.ValueType;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.BlockType.BlockRef;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/*
 * Represents a synchronization unit for a user. Contains
 * <ul>
 * <li>list of sync units the user participates in</li>
 * <li>contact list</li>
 * </ul>
 */
public class UserSyncUnit extends OperationBasedSyncUnit {
    BTree<TimestampP2P, UserSyncUnitOperationProto> operationTree;
    BTree<ShortGuid, ContactProto> currentStateTree;

    protected UserSyncUnit(DataStorage storage) {
        operationTree = new BTree<>(storage.new BTreeStorage(), Area.DATA, TimestampP2P.KEY_TYPE,
                valueType(UserSyncUnitOperationProto.parser()));
        currentStateTree = new BTree<>(storage.new BTreeStorage(), Area.DATA, ShortGuid.KEY_TYPE,
                valueType(ContactProto.parser()));
    }

    static class RootBlock extends SlotBlock<RootBlock> {

        RefSlot contacts = refSlot();

        @Override
        public BlockType<RootBlock> getBlockType() {
            return new SlotBlockType<>(RootBlock::new);
        }
    }

    public static <T extends MessageLite> ValueType<Object, T> valueType(Parser<T> parser) {
        return new ValueType<Object, T>() {

            @Override
            public ByteBuffer serialize(Object key, T value) {
                return ByteBuffer.wrap(value.toByteArray());
            }

            @Override
            public T deserialize(Object key, ByteBuffer buffer) {
                try {
                    return parser.parseFrom(buffer);
                } catch (InvalidProtocolBufferException e) {
                    throw new RuntimeException(e);
                }
            }

            @Override
            public List<BlockRef> getReferencedBlocks(Object key, T value, DataStorage storage) {
                return List.of();
            }

        };
    }
}
