package com.github.ruediste.p2psync.identity;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

import com.github.ruediste.p2psync.proto.Common.GuidProto;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.google.protobuf.ByteString;

/**
 * A full entity id consisting of a 32-byte {@link AuthorId} followed by an
 * 8-byte counter. The byte representation is the 40-byte big-endian encoding
 * stored in user operations and file-tree state.
 */
public final class FullGuid {
    public static final int LENGTH = AuthorId.LENGTH + Long.BYTES;

    public static KeyType<FullGuid> KEY_TYPE = new KeyType<FullGuid>() {

        @Override
        public ByteBuffer serialize(FullGuid value) {
            return ByteBuffer.wrap(value.bytes());
        }

        @Override
        public FullGuid deserialize(ByteBuffer buffer) {
            var bytes = new byte[LENGTH];
            buffer.get(bytes);
            return fromBytes(bytes);
        }

        @Override
        public int keySize() {
            return LENGTH;
        }

    };

    private final AuthorId authorId;
    private final long counter;

    public FullGuid(AuthorId authorId, long counter) {
        this.authorId = Objects.requireNonNull(authorId, "authorId");
        this.counter = counter;
    }

    public static FullGuid fromBytes(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length != LENGTH)
            throw new IllegalArgumentException("Full entity id must contain 40 bytes");
        return new FullGuid(AuthorId.fromBytes(Arrays.copyOfRange(bytes, 0, AuthorId.LENGTH)),
                ByteBuffer.wrap(bytes, AuthorId.LENGTH, Long.BYTES).getLong());
    }

    public static FullGuid fromHex(String hex) {
        Objects.requireNonNull(hex, "hex");
        return fromBytes(HexFormat.of().parseHex(hex));
    }

    public AuthorId authorId() {
        return authorId;
    }

    public long counter() {
        return counter;
    }

    /**
     * @throws IllegalArgumentException if the id is missing or has the wrong length
     */
    public static FullGuid fromProto(GuidProto proto) {
        return fromBytes(proto.getData().toByteArray());
    }

    public GuidProto toProto() {
        return GuidProto.newBuilder().setData(ByteString.copyFrom(bytes())).build();
    }

    public byte[] bytes() {
        return ByteBuffer.allocate(LENGTH).put(authorId.bytes()).putLong(counter).array();
    }

    public String hex() {
        return HexFormat.of().formatHex(bytes());
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FullGuid other && counter == other.counter && authorId.equals(other.authorId);
    }

    @Override
    public int hashCode() {
        return 31 * Long.hashCode(counter) + authorId.hashCode();
    }

    @Override
    public String toString() {
        return hex();
    }
}
