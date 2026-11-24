package com.github.ruediste.p2psync.node;

import java.util.Optional;

import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BlobTree;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.google.protobuf.GeneratedMessage;

/**
 * Caller-identified blob storage with a root handle of its own, used for the
 * node state. The blobs live in a {@link BlobTree}; using a B-tree (rather
 * than a bare root handle) keeps the block ownership bookkeeping of
 * {@link DataStorage} intact when a blob is replaced or removed.
 */
public class BlobStorage {
    public static final byte[] NODE_STATE_ID = new byte[32];

    private final DataStorage dataStorage;
    private final DataStorage.RootRefHandle<BTree.NodeBlock> indexRoot;
    private BlobTree blobs;

    public BlobStorage(DataStorage dataStorage, int rootHandleId) {
        this.dataStorage = dataStorage;
        indexRoot = dataStorage.getRootRefHandle(rootHandleId, Area.META, BlobTree.BLOCK_TYPE);
        blobs = new BlobTree(dataStorage);
    }

    public void restoreRoot() {
        blobs = new BlobTree(dataStorage, indexRoot.blockOffset);
    }

    public void commit() {
        indexRoot.blockOffset = blobs.rootOffset();
        dataStorage.commit();
    }

    public Optional<byte[]> get(byte[] id) {
        return blobs.get(id);
    }

    public void put(byte[] id, byte[] data) {
        blobs.put(id, data);
    }

    public void put(byte[] id, GeneratedMessage message) {
        put(id, message.toByteArray());
    }

    public void remove(byte[] id) {
        blobs.remove(id);
    }
}
