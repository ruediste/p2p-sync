package com.github.ruediste.p2psync.message;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;

/**
 * Identifies a message globally. A message id is only unique within the USER
 * sync unit of the sender, so it is combined with the sender.
 */
public record MessageKey(UserId sender, FullGuid messageId) {
    public static final int LENGTH = UserId.LENGTH + FullGuid.LENGTH;

    public static final KeyType<MessageKey> KEY_TYPE = new KeyType<>() {
        @Override
        public ByteBuffer serialize(MessageKey value) {
            return ByteBuffer.allocate(LENGTH).put(value.sender.bytes()).put(value.messageId.bytes()).flip();
        }

        @Override
        public MessageKey deserialize(ByteBuffer buffer) {
            var bytes = new byte[LENGTH];
            buffer.get(bytes);
            return new MessageKey(UserId.fromBytes(Arrays.copyOfRange(bytes, 0, UserId.LENGTH)),
                    FullGuid.fromBytes(Arrays.copyOfRange(bytes, UserId.LENGTH, LENGTH)));
        }

        @Override
        public int keySize() {
            return LENGTH;
        }
    };

    public MessageKey {
        Objects.requireNonNull(sender, "sender");
        Objects.requireNonNull(messageId, "messageId");
    }
}
