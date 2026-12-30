package com.github.ruediste.p2psync.message;

import java.nio.ByteBuffer;
import java.util.Arrays;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.sync.ShortParticipantIdMap;

/**
 * The keys of the trees containing messages: ordered by wall clock time, with
 * the message id to break ties.
 */
final class MessageTimeKeys {
    private MessageTimeKeys() {
    }

    /**
     * Key of the outbox and sent trees.
     */
    record OutgoingKey(long sentAtMillis, ShortGuid messageId) {
        /** @param cursor can be {@code null} */
        static OutgoingKey of(MessageCursor cursor, ShortParticipantIdMap shortParticipantIds) {
            return cursor == null ? null
                    : new OutgoingKey(cursor.timeMillis(), shortParticipantIds.findShort(cursor.key().messageId()));
        }

        static final KeyType<OutgoingKey> KEY_TYPE = new KeyType<>() {
            @Override
            public ByteBuffer serialize(OutgoingKey value) {
                var buffer = ByteBuffer.allocate(keySize());
                putTime(buffer, value.sentAtMillis);
                value.messageId.writeTo(buffer);
                return buffer.flip();
            }

            @Override
            public OutgoingKey deserialize(ByteBuffer buffer) {
                return new OutgoingKey(getTime(buffer), ShortGuid.from(buffer));
            }

            @Override
            public int keySize() {
                return Long.BYTES + ShortGuid.LENGTH;
            }
        };
    }

    /** Key of the inbox tree. */
    record InboxKey(long receivedAtMillis, MessageKey message) {
        static final KeyType<InboxKey> KEY_TYPE = new KeyType<>() {
            @Override
            public ByteBuffer serialize(InboxKey value) {
                var buffer = ByteBuffer.allocate(keySize());
                putTime(buffer, value.receivedAtMillis);
                return buffer.put(MessageKey.KEY_TYPE.serialize(value.message)).flip();
            }

            @Override
            public InboxKey deserialize(ByteBuffer buffer) {
                return new InboxKey(getTime(buffer), MessageKey.KEY_TYPE.deserialize(buffer));
            }

            @Override
            public int keySize() {
                return Long.BYTES + MessageKey.LENGTH;
            }
        };
    }

    /**
     * Key of a message in a conversation.
     *
     * @param person     the other person, or the owner for a message to oneself
     * @param timeMillis the receive time, or the send time if it was sent by the owner
     */
    record ConversationMessageKey(ProfileId person, long timeMillis, boolean outgoing, FullGuid messageId) {
        /** After all messages of a person. */
        static ConversationMessageKey last(ProfileId person) {
            return new ConversationMessageKey(person, Long.MAX_VALUE, true, lastId());
        }

        static final KeyType<ConversationMessageKey> KEY_TYPE = new KeyType<>() {
            @Override
            public ByteBuffer serialize(ConversationMessageKey value) {
                var buffer = ByteBuffer.allocate(keySize()).put(value.person.bytes());
                putTime(buffer, value.timeMillis);
                return buffer.put((byte) (value.outgoing ? 1 : 0)).put(value.messageId.bytes()).flip();
            }

            @Override
            public ConversationMessageKey deserialize(ByteBuffer buffer) {
                ProfileId person = ProfileId.KEY_TYPE.deserialize(buffer);
                long time = getTime(buffer);
                boolean outgoing = buffer.get() != 0;
                return new ConversationMessageKey(person, time, outgoing, getId(buffer));
            }

            @Override
            public int keySize() {
                return ProfileId.LENGTH + Long.BYTES + 1 + FullGuid.LENGTH;
            }
        };
    }

    /** Key of the conversations by the time of the latest message or draft. */
    record ConversationTimeKey(long latestMillis, ProfileId person) {
        static final KeyType<ConversationTimeKey> KEY_TYPE = new KeyType<>() {
            @Override
            public ByteBuffer serialize(ConversationTimeKey value) {
                var buffer = ByteBuffer.allocate(keySize());
                putTime(buffer, value.latestMillis);
                return buffer.put(value.person.bytes()).flip();
            }

            @Override
            public ConversationTimeKey deserialize(ByteBuffer buffer) {
                return new ConversationTimeKey(getTime(buffer), ProfileId.KEY_TYPE.deserialize(buffer));
            }

            @Override
            public int keySize() {
                return Long.BYTES + ProfileId.LENGTH;
            }
        };
    }

    /**
     * Key of the drafts by recipient and the time of the last change. The full id is
     * used, as all devices have to select the same draft if the times are equal.
     */
    record DraftKey(ProfileId recipient, long changedAtMillis, FullGuid id) {
        static final KeyType<DraftKey> KEY_TYPE = new KeyType<>() {
            @Override
            public ByteBuffer serialize(DraftKey value) {
                var buffer = ByteBuffer.allocate(keySize()).put(value.recipient.bytes());
                putTime(buffer, value.changedAtMillis);
                return buffer.put(value.id.bytes()).flip();
            }

            @Override
            public DraftKey deserialize(ByteBuffer buffer) {
                return new DraftKey(ProfileId.KEY_TYPE.deserialize(buffer), getTime(buffer), getId(buffer));
            }

            @Override
            public int keySize() {
                return ProfileId.LENGTH + Long.BYTES + FullGuid.LENGTH;
            }
        };
    }

    /**
     * Keys are compared as unsigned bytes: flipping the sign bit sorts negative
     * times first.
     */
    private static void putTime(ByteBuffer buffer, long millis) {
        buffer.putLong(millis ^ Long.MIN_VALUE);
    }

    private static long getTime(ByteBuffer buffer) {
        return buffer.getLong() ^ Long.MIN_VALUE;
    }

    /** After all other ids. */
    static FullGuid lastId() {
        var id = new byte[FullGuid.LENGTH];
        Arrays.fill(id, (byte) 0xff);
        return FullGuid.fromBytes(id);
    }

    private static FullGuid getId(ByteBuffer buffer) {
        var id = new byte[FullGuid.LENGTH];
        buffer.get(id);
        return FullGuid.fromBytes(id);
    }
}
