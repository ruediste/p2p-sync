package com.github.ruediste.p2psync.identity;

import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.Objects;

import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;

public class ShortGuid {
    public static final int LENGTH = Integer.BYTES + Long.BYTES;

    public static KeyType<ShortGuid> KEY_TYPE = new KeyType<ShortGuid>() {

        @Override
        public ByteBuffer serialize(ShortGuid value) {
            return ByteBuffer.wrap(value.bytes());
        }

        @Override
        public ShortGuid deserialize(ByteBuffer buffer) {
            var bytes = new byte[LENGTH];
            buffer.get(bytes);
            return fromBytes(bytes);
        }

        @Override
        public int keySize() {
            return LENGTH;
        }

    };

    private final int shortAuthorId;
    private final long counter;

    public ShortGuid(int shortAuthorId, long counter) {
        this.shortAuthorId = shortAuthorId;
        this.counter = counter;
    }

    public static ShortGuid fromBytes(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length != LENGTH)
            throw new IllegalArgumentException("ShortGuid must contain " + LENGTH + " bytes");
        var bb = ByteBuffer.wrap(bytes);
        return from(bb);
    }

    public static ShortGuid from(ByteBuffer bb) {
        return new ShortGuid(bb.getInt(), bb.getLong());
    }

    public static ShortGuid fromHex(String hex) {
        Objects.requireNonNull(hex, "hex");
        return fromBytes(HexFormat.of().parseHex(hex));
    }

    public int shortAuthorId() {
        return shortAuthorId;
    }

    public long counter() {
        return counter;
    }

    public byte[] bytes() {
        var bb = ByteBuffer.allocate(LENGTH);
        writeTo(bb);
        return bb.array();
    }

    public void writeTo(ByteBuffer buffer) {
        buffer.putInt(shortAuthorId).putLong(counter);
    }

    public String hex() {
        return HexFormat.of().formatHex(bytes());
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof ShortGuid other && counter == other.counter && shortAuthorId == other.shortAuthorId;
    }

    @Override
    public int hashCode() {
        return 31 * Long.hashCode(counter) + Integer.hashCode(shortAuthorId);
    }

    @Override
    public String toString() {
        return hex();
    }
}
