package com.github.ruediste.p2psync.photo;

import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BlockType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.google.protobuf.Empty;

/**
 * Which photos were imported on this device, by the hash of the original. Not
 * replicated. See {@code doc/photos.md}.
 */
public final class PhotoSourceStore {
    private static final BTreeConfig<PhotoHash, Empty> CONFIG = BTreeConfig.create(Area.META, PhotoHash.KEY_TYPE,
            Empty.parser());

    private final BTree<PhotoHash, Empty> imported;

    public PhotoSourceStore(DataStorage storage) {
        imported = new BTree<>(storage, CONFIG, 0);
    }

    /** The type of the block returned by {@link #save}. */
    public static BlockType<BTree.NodeBlock> treeType() {
        return CONFIG.blockType;
    }

    public void load(long offset) {
        imported.rootOffset = offset;
    }

    public long save() {
        return imported.rootOffset;
    }

    void addImported(PhotoHash original) {
        if (!imported.contains(original))
            imported.put(original, Empty.getDefaultInstance());
    }

    public boolean isImported(PhotoHash original) {
        return imported.contains(original);
    }
}
