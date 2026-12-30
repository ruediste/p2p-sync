package com.github.ruediste.p2psync.message;

import java.nio.ByteBuffer;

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
     * Key of the outbox and sent trees, and of the drafts by the time of the last
     * change.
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
     * Keys are compared as unsigned bytes: flipping the sign bit sorts negative
     * times first.
     */
    private static void putTime(ByteBuffer buffer, long millis) {
        buffer.putLong(millis ^ Long.MIN_VALUE);
    }

    private static long getTime(ByteBuffer buffer) {
        return buffer.getLong() ^ Long.MIN_VALUE;
    }
}
