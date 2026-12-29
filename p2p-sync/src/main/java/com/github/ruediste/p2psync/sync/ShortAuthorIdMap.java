package com.github.ruediste.p2psync.sync;

import java.nio.ByteBuffer;
import java.util.List;

import com.github.ruediste.p2psync.identity.AuthorId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.BinarySerializer;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SerializedTree;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;

/**
 * The node-local mapping between {@link AuthorId}s and short author ids of one
 * sync unit, used to convert between {@link FullGuid} and {@link ShortGuid}.
 * Short author ids are allocated on demand, starting at 1, and are never
 * removed. See {@code doc/core-concepts.md}.
 */
public class ShortAuthorIdMap {

    private static final BinarySerializer<Integer> INT_SERIALIZER = new BinarySerializer<>() {
        @Override
        public ByteBuffer serialize(Integer value) {
            return ByteBuffer.allocate(Integer.BYTES).putInt(0, value);
        }

        @Override
        public Integer deserialize(ByteBuffer buffer) {
            return buffer.getInt();
        }
    };

    private static final BinarySerializer<AuthorId> AUTHOR_ID_SERIALIZER = new BinarySerializer<>() {
        @Override
        public ByteBuffer serialize(AuthorId value) {
            return AuthorId.KEY_TYPE.serialize(value);
        }

        @Override
        public AuthorId deserialize(ByteBuffer buffer) {
            return AuthorId.KEY_TYPE.deserialize(buffer);
        }
    };

    public static final BTreeConfig<AuthorId, Integer> forwardConfig = BTreeConfig.create(Area.META,
            AuthorId.KEY_TYPE, BTreeConfig.valueType(INT_SERIALIZER));

    public static final BTreeConfig<Long, AuthorId> reverseConfig = BTreeConfig.create(Area.META,
            KeyType.longs(), BTreeConfig.valueType(AUTHOR_ID_SERIALIZER));

    public final BTree<AuthorId, Integer> forward;
    public final BTree<Long, AuthorId> reverse;

    /** The last allocated short author id; 0 if none was allocated yet. */
    public int lastShortAuthorId;

    /** Set whenever an id is allocated. Reset by the owner after saving. */
    public boolean changed;

    private final DataStorage storage;

    public ShortAuthorIdMap(DataStorage storage) {
        this.storage = storage;
        forward = new BTree<>(storage, forwardConfig, 0);
        reverse = new BTree<>(storage, reverseConfig, 0);
    }

    /** The short guid of the given guid, allocating a short author id if needed. */
    public ShortGuid toShort(FullGuid guid) {
        Integer shortAuthorId = forward.get(guid.authorId());
        if (shortAuthorId == null) {
            shortAuthorId = ++lastShortAuthorId;
            forward.put(guid.authorId(), shortAuthorId);
            reverse.put((long) shortAuthorId, guid.authorId());
            changed = true;
        }
        return new ShortGuid(shortAuthorId, guid.counter());
    }

    /**
     * The short guid of the given guid, or {@code null} if no short author id has
     * been allocated for its node (in which case no entity with this guid can be
     * stored).
     */
    public ShortGuid findShort(FullGuid guid) {
        Integer shortAuthorId = forward.get(guid.authorId());
        return shortAuthorId == null ? null : new ShortGuid(shortAuthorId, guid.counter());
    }

    /**
     * The full guid of the given short guid.
     *
     * @throws IllegalStateException if the short author id is unknown
     */
    public FullGuid toFull(ShortGuid guid) {
        AuthorId authorId = reverse.get((long) guid.shortAuthorId());
        if (authorId == null)
            throw new IllegalStateException("Unknown short author id " + guid.shortAuthorId());
        return new FullGuid(authorId, guid.counter());
    }

    // ------------------------------------------------------------------
    // Snapshot transfer
    // ------------------------------------------------------------------

    /**
     * The short author ids to be sent to a joining node, for reading only. Has to
     * be obtained again after modifying this map.
     */
    SerializedTree serializedTree() {
        var slot = new RefSlot();
        slot.blockOffset = reverse.rootOffset;
        return SerializedTree.create(storage, reverseConfig, slot);
    }

    /** Whether a received entry of the {@link #serializedTree()} can be added. */
    static boolean canAdd(byte[] key, byte[] data) {
        long id = ByteBuffer.wrap(key).getLong();
        return id >= 1 && id <= Integer.MAX_VALUE && data.length == AuthorId.LENGTH;
    }

    /** Adds an entry accepted by {@link #canAdd}. */
    void add(byte[] key, byte[] data) {
        long id = ByteBuffer.wrap(key).getLong();
        AuthorId author = AuthorId.fromBytes(data);
        forward.put(author, (int) id);
        reverse.put(id, author);
        lastShortAuthorId = (int) id;
        changed = true;
    }

    void clear() {
        forward.rootOffset = 0;
        reverse.rootOffset = 0;
        lastShortAuthorId = 0;
        changed = true;
    }

    /** Checks that the entries added are consecutive and unique. */
    void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(reverse, id -> (id == 1 || reverse.contains(id - 1))
                && forward.get(reverse.get(id)) == id.intValue()));
    }
}
