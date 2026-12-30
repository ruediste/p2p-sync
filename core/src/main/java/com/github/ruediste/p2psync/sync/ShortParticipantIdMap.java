package com.github.ruediste.p2psync.sync;

import java.nio.ByteBuffer;
import java.util.List;

import com.github.ruediste.p2psync.identity.ParticipantId;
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
 * The device-local mapping between {@link ParticipantId}s and short participant ids of one
 * sync unit, used to convert between {@link FullGuid} and {@link ShortGuid}.
 * Short participant ids are allocated on demand, starting at 1, and are never
 * removed. See {@code doc/core-concepts.md}.
 */
public class ShortParticipantIdMap {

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

    private static final BinarySerializer<ParticipantId> PARTICIPANT_ID_SERIALIZER = new BinarySerializer<>() {
        @Override
        public ByteBuffer serialize(ParticipantId value) {
            return ParticipantId.KEY_TYPE.serialize(value);
        }

        @Override
        public ParticipantId deserialize(ByteBuffer buffer) {
            return ParticipantId.KEY_TYPE.deserialize(buffer);
        }
    };

    public static final BTreeConfig<ParticipantId, Integer> forwardConfig = BTreeConfig.create(Area.META,
            ParticipantId.KEY_TYPE, BTreeConfig.valueType(INT_SERIALIZER));

    public static final BTreeConfig<Long, ParticipantId> reverseConfig = BTreeConfig.create(Area.META,
            KeyType.longs(), BTreeConfig.valueType(PARTICIPANT_ID_SERIALIZER));

    public final BTree<ParticipantId, Integer> forward;
    public final BTree<Long, ParticipantId> reverse;

    /** The last allocated short participant id; 0 if none was allocated yet. */
    public int lastShortParticipantId;

    /** Set whenever an id is allocated. Reset by the owner after saving. */
    public boolean changed;

    private final DataStorage storage;

    public ShortParticipantIdMap(DataStorage storage) {
        this.storage = storage;
        forward = new BTree<>(storage, forwardConfig, 0);
        reverse = new BTree<>(storage, reverseConfig, 0);
    }

    /** The short guid of the given guid, allocating a short participant id if needed. */
    public ShortGuid toShort(FullGuid guid) {
        Integer shortParticipantId = forward.get(guid.participantId());
        if (shortParticipantId == null) {
            shortParticipantId = ++lastShortParticipantId;
            forward.put(guid.participantId(), shortParticipantId);
            reverse.put((long) shortParticipantId, guid.participantId());
            changed = true;
        }
        return new ShortGuid(shortParticipantId, guid.counter());
    }

    /**
     * The short guid of the given guid, or {@code null} if no short participant id has
     * been allocated for its device (in which case no entity with this guid can be
     * stored).
     */
    public ShortGuid findShort(FullGuid guid) {
        Integer shortParticipantId = forward.get(guid.participantId());
        return shortParticipantId == null ? null : new ShortGuid(shortParticipantId, guid.counter());
    }

    /**
     * The full guid of the given short guid.
     *
     * @throws IllegalStateException if the short participant id is unknown
     */
    public FullGuid toFull(ShortGuid guid) {
        ParticipantId participantId = reverse.get((long) guid.shortParticipantId());
        if (participantId == null)
            throw new IllegalStateException("Unknown short participant id " + guid.shortParticipantId());
        return new FullGuid(participantId, guid.counter());
    }

    // ------------------------------------------------------------------
    // Snapshot transfer
    // ------------------------------------------------------------------

    /**
     * The short participant ids to be sent to a joining device, for reading only. Has to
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
        return id >= 1 && id <= Integer.MAX_VALUE && data.length == ParticipantId.LENGTH;
    }

    /** Adds an entry accepted by {@link #canAdd}. */
    void add(byte[] key, byte[] data) {
        long id = ByteBuffer.wrap(key).getLong();
        ParticipantId author = ParticipantId.fromBytes(data);
        forward.put(author, (int) id);
        reverse.put(id, author);
        lastShortParticipantId = (int) id;
        changed = true;
    }

    void clear() {
        forward.rootOffset = 0;
        reverse.rootOffset = 0;
        lastShortParticipantId = 0;
        changed = true;
    }

    /** Checks that the entries added are consecutive and unique. */
    void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(reverse, id -> (id == 1 || reverse.contains(id - 1))
                && forward.get(reverse.get(id)) == id.intValue()));
    }
}
