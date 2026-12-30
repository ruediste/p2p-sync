package com.github.ruediste.p2psync.identity;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;

/**
 * Identifies a node within a sync unit, as author of operations and creator of
 * objects. It is part of the {@link TimestampP2P}s and {@link FullGuid}s.
 *
 * <p>
 * In contrast to the {@link NodeId}, it is random and generated each time a
 * node creates or joins a sync unit. The counters of the unit are lost when it
 * is removed from a node. With the same id, the node would use the same
 * timestamps and guids again after joining again.
 */
public final class AuthorId implements Comparable<AuthorId> {
    public static final int LENGTH = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final KeyType<AuthorId> KEY_TYPE = new KeyType<>() {

        @Override
        public ByteBuffer serialize(AuthorId value) {
            return ByteBuffer.wrap(value.bytes());
        }

        @Override
        public AuthorId deserialize(ByteBuffer buffer) {
            var bytes = new byte[LENGTH];
            buffer.get(bytes);
            return fromBytes(bytes);
        }

        @Override
        public int keySize() {
            return LENGTH;
        }
    };

    private final byte[] bytes;
    private final int hashCode;

    private AuthorId(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length != LENGTH)
            throw new IllegalArgumentException("AuthorId must contain " + LENGTH + " bytes");
        this.bytes = bytes.clone();
        hashCode = Arrays.hashCode(this.bytes);
    }

    public static AuthorId generate() {
        byte[] bytes = new byte[LENGTH];
        RANDOM.nextBytes(bytes);
        return new AuthorId(bytes);
    }

    public static AuthorId fromBytes(byte[] bytes) {
        return new AuthorId(bytes);
    }

    public byte[] bytes() {
        return bytes.clone();
    }

    public String hex() {
        return HexFormat.of().formatHex(bytes);
    }

    @Override
    public int compareTo(AuthorId other) {
        return Arrays.compareUnsigned(bytes, other.bytes);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof AuthorId id && Arrays.equals(bytes, id.bytes);
    }

    @Override
    public int hashCode() {
        return hashCode;
    }

    @Override
    public String toString() {
        return hex();
    }
}
