package com.github.ruediste.p2psync.message;

import java.util.ArrayList;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.proto.Message.PartialMessageStateProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.storage.TypedBlobPartMap;
import com.google.protobuf.ByteString;

/**
 * The partial messages of a {@link ProfileSyncUnit}, see {@code doc/messages.md}:
 * data which is kept here until it is complete and an operation takes it over.
 * This is the text or a file the owner is adding to a draft, the text of a
 * draft being sent, or a message being received. Large data is written chunk by
 * chunk. Local to the device, not part of the replicated state.
 */
public final class PartialMessageStore {
    static final BlobPartMap.Config<MessageKey> MESSAGES_CONFIG = new BlobPartMap.Config<>(Area.META,
            MessageKey.KEY_TYPE);

    static final BTreeConfig<MessageKey, PartialMessageStateProto> STATES_CONFIG = BTreeConfig.create(
            Area.META,
            MessageKey.KEY_TYPE,
            PartialMessageStateProto.parser());

    /** The slots of a block referencing the partial messages. */
    public static final class Slots {
        private final RefSlot messages;
        private final RefSlot states;

        public Slots(SlotBlock<?> block) {
            messages = block.refSlot(MESSAGES_CONFIG);
            states = block.refSlot(STATES_CONFIG);
        }
    }

    private final ProfileSyncUnit unit;
    final TypedBlobPartMap<MessageKey, MessageProto> messages;
    /** The progress of the messages being received from other devices. */
    private final BTree<MessageKey, PartialMessageStateProto> states;
    /** Ensures that each message is only received by one thread at a time. */
    final MessageReceptions receptions = new MessageReceptions();

    PartialMessageStore(DataStorage storage, ProfileSyncUnit unit) {
        this.unit = unit;
        messages = new TypedBlobPartMap<>(storage, MESSAGES_CONFIG, MessageProto.parser());
        states = new BTree<>(storage, STATES_CONFIG, 0);
    }

    public void load(Slots slots) {
        messages.setRootOffset(slots.messages.blockOffset);
        states.rootOffset = slots.states.blockOffset;
    }

    public void save(Slots slots) {
        slots.messages.blockOffset = messages.rootOffset();
        slots.states.blockOffset = states.rootOffset;
    }

    /**
     * Allocates the key of a new partial message for a draft the owner is changing
     * or sending.
     */
    MessageKey nextKey() {
        return new MessageKey(unit.owner, unit.nextGuid());
    }

    /**
     * Writes a chunk of a partial message.
     *
     * @param expectedLength the expected length of the part, 0 if unknown
     */
    void write(MessageKey key, int part, long offset, byte[] data, long expectedLength) {
        messages.write(key, part, offset, data, expectedLength);
        unit.markChanged();
    }

    /** Uses all parts of another message. The content is shared, not copied. */
    <K> void copyFrom(BlobPartMap<K> source, K sourceKey, MessageKey key) {
        messages.copyFrom(source, sourceKey, key);
        unit.markChanged();
    }

    /** Uses a part stored elsewhere. The content is shared, not copied. */
    <K> void copyFrom(BlobPartMap<K> source, K sourceKey, int sourcePart, MessageKey key, int part) {
        messages.copyFrom(source, sourceKey, sourcePart, key, part);
        unit.markChanged();
    }

    byte[] read(MessageKey key, int part, long offset, int length) {
        return messages.read(key, part, offset, length);
    }

    long length(MessageKey key, int part) {
        return messages.length(key, part);
    }

    /** The message object of a partial message, which has to be complete. */
    MessageProto object(MessageKey key) {
        return messages.readObject(key);
    }

    /**
     * The progress of a message being received, {@code null} if nothing has been
     * received.
     */
    PartialMessageStateProto state(MessageKey key) {
        return states.get(key);
    }

    void setState(MessageKey key, int part, long offset, long nowMillis) {
        states.put(key, PartialMessageStateProto.newBuilder().setPart(part).setOffset(offset)
                .setLastReceivedMillis(nowMillis).build());
        unit.markChanged();
    }

    /**
     * Records an operation, using the data parts of a partial message.
     *
     * @param key {@code null} if there are no data parts
     */
    void record(ByteString operation, MessageKey key) {
        unit.recordWithParts(operation, messages, key);
    }

    void remove(MessageKey key) {
        if (messages.remove(key) | states.remove(key))
            unit.markChanged();
    }

    /**
     * Removes what has been received from a person. Messages being received at the moment
     * are discarded once they are complete.
     */
    public void removeFrom(ProfileId sender) {
        var received = new ArrayList<MessageKey>();
        for (MessageKey key : messages) {
            if (key.sender().equals(sender) && !receptions.isActive(key))
                received.add(key);
        }
        received.forEach(this::remove);
    }

    /**
     * Removes the partial messages for which nothing was received since the given
     * time.
     *
     * @param includeLocal whether to also remove the messages being created on this
     *                     device, which have no saved progress. Only to be used when
     *                     the device starts: nothing is going to complete them
     *                     anymore.
     */
    void removeAbandoned(long lastReceivedBefore, boolean includeLocal) {
        var abandoned = new ArrayList<MessageKey>();
        for (MessageKey key : messages) {
            var state = states.get(key);
            if (state == null ? includeLocal : state.getLastReceivedMillis() < lastReceivedBefore)
                abandoned.add(key);
        }
        abandoned.forEach(this::remove);
    }
}
