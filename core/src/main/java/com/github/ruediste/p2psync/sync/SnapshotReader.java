package com.github.ruediste.p2psync.sync;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.github.ruediste.p2psync.device.PartTransferHelper;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.proto.Join.SnapshotChunkProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotIdProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotPositionProto;
import com.github.ruediste.p2psync.storage.SerializedTree;
import com.google.protobuf.ByteString;

/**
 * Splits the base snapshot of a sync unit into the chunks sent to a joining
 * device, see {@link OperationBasedSyncUnit#openBaseSnapshot()}. The snapshot is
 * kept until the reader is closed.
 */
final class SnapshotReader implements AutoCloseable {
    final SnapshotIdProto id;
    /** The unit version contained in the state, 0 before the first operation. */
    final int unitVersion;
    /**
     * For each author, up to where its operations are contained in the snapshot.
     */
    final Map<ParticipantId, Long> clocks;
    private final ShortParticipantIdMap shortParticipantIds;
    /** Later ones are not used by the snapshot. */
    private final int lastShortParticipantId;
    private final List<SerializedTree> stateTrees;
    private final Runnable onClose;

    SnapshotReader(SnapshotIdProto id, int unitVersion, Map<ParticipantId, Long> clocks,
            ShortParticipantIdMap shortParticipantIds, List<SerializedTree> stateTrees, Runnable onClose) {
        this.id = id;
        this.unitVersion = unitVersion;
        this.clocks = clocks;
        this.shortParticipantIds = shortParticipantIds;
        lastShortParticipantId = shortParticipantIds.lastShortParticipantId;
        this.stateTrees = stateTrees;
        this.onClose = onClose;
    }

    /** Thread safe, the device lock is not required. Must only be called once. */
    @Override
    public void close() {
        onClose.run();
    }

    private List<SerializedTree> trees() {
        var result = new ArrayList<SerializedTree>();
        // is modified while the snapshot is being read
        result.add(shortParticipantIds.serializedTree());
        result.addAll(stateTrees);
        return result;
    }

    /** Whether a position received from another device exists in this snapshot. */
    boolean contains(SnapshotPositionProto position) {
        var trees = trees();
        if (position.getTree() < 0 || position.getTree() >= trees.size())
            return false;
        var tree = trees.get(position.getTree());
        byte[] key = position.getKey().toByteArray();
        return tree.isValidKey(key) && tree.parts(key).contains(position.getPart())
                && (position.getPartComplete() || position.getOffset() >= 0
                        && position.getOffset() < tree.length(key, position.getPart()));
    }

    static SnapshotPositionProto positionAfter(SnapshotChunkProto chunk) {
        return SnapshotPositionProto.newBuilder().setTree(chunk.getTree()).setKey(chunk.getKey())
                .setPart(chunk.getPart()).setOffset(chunk.getOffset() + chunk.getData().size())
                .setPartComplete(chunk.getLastOfPart()).build();
    }

    /**
     * The chunk following a position, {@code null} at the end of the snapshot. The
     * caller holds the device lock.
     *
     * @param position {@code null} for the first chunk
     */
    SnapshotChunkProto next(SnapshotPositionProto position) {
        var trees = trees();
        int index = 0;
        byte[] key = null;
        if (position != null) {
            index = position.getTree();
            var tree = trees.get(index);
            key = position.getKey().toByteArray();
            if (!position.getPartComplete())
                return chunk(tree, index, key, position.getPart(), position.getOffset());
            for (int part : tree.parts(key)) {
                if (part > position.getPart())
                    return chunk(tree, index, key, part, 0);
            }
        }
        for (; index < trees.size(); index++) {
            var tree = trees.get(index);
            key = tree.higherKey(key);
            if (key != null && (index > 0 || ByteBuffer.wrap(key).getLong() <= lastShortParticipantId))
                return chunk(tree, index, key, tree.parts(key).get(0), 0);
            key = null;
        }
        return null;
    }

    private static SnapshotChunkProto chunk(SerializedTree tree, int index, byte[] key, int part, long offset) {
        byte[] data = tree.read(key, part, offset, PartTransferHelper.MAX_CHUNK_BYTES);
        return SnapshotChunkProto.newBuilder().setTree(index).setKey(ByteString.copyFrom(key)).setPart(part)
                .setOffset(offset).setData(ByteString.copyFrom(data))
                .setLastOfPart(offset + data.length == tree.length(key, part)).build();
    }
}
