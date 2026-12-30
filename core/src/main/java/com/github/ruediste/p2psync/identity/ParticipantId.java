package com.github.ruediste.p2psync.identity;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;

/**
 * Identifies a participant: a device taking part in a sync unit, from creating or
 * joining it until leaving or being removed. The participant which has created
 * an operation is its author. The id is part of the {@link TimestampP2P}s and
 * {@link FullGuid}s.
 *
 * <p>
 * In contrast to the {@link DeviceId}, it is random and generated each time a
 * device creates or joins a sync unit. The counters of the unit are lost when it
 * is removed from a device. With the same id, the device would use the same
 * timestamps and guids again after joining again.
 */
public final class ParticipantId implements Comparable<ParticipantId> {
    public static final int LENGTH = 32;
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final KeyType<ParticipantId> KEY_TYPE = new KeyType<>() {

        @Override
        public ByteBuffer serialize(ParticipantId value) {
            return ByteBuffer.wrap(value.bytes());
        }

        @Override
        public ParticipantId deserialize(ByteBuffer buffer) {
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

    private ParticipantId(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length != LENGTH)
            throw new IllegalArgumentException("ParticipantId must contain " + LENGTH + " bytes");
        this.bytes = bytes.clone();
        hashCode = Arrays.hashCode(this.bytes);
    }

    public static ParticipantId generate() {
        byte[] bytes = new byte[LENGTH];
        RANDOM.nextBytes(bytes);
        return new ParticipantId(bytes);
    }

    public static ParticipantId fromBytes(byte[] bytes) {
        return new ParticipantId(bytes);
    }

    public byte[] bytes() {
        return bytes.clone();
    }

    public String hex() {
        return HexFormat.of().formatHex(bytes);
    }

    @Override
    public int compareTo(ParticipantId other) {
        return Arrays.compareUnsigned(bytes, other.bytes);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ParticipantId id && Arrays.equals(bytes, id.bytes);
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
