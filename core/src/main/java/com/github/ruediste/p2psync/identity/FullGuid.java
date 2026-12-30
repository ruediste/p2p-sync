package com.github.ruediste.p2psync.identity;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

import com.github.ruediste.p2psync.proto.Common.GuidProto;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.google.protobuf.ByteString;

/**
 * A full entity id consisting of a 32-byte {@link ParticipantId} followed by an
 * 8-byte counter. The byte representation is the 40-byte big-endian encoding
 * stored in profile operations and file-tree state.
 */
public final class FullGuid {
    public static final int LENGTH = ParticipantId.LENGTH + Long.BYTES;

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

    private final ParticipantId participantId;
    private final long counter;

    public FullGuid(ParticipantId participantId, long counter) {
        this.participantId = Objects.requireNonNull(participantId, "participantId");
        this.counter = counter;
    }

    public static FullGuid fromBytes(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length != LENGTH)
            throw new IllegalArgumentException("Full entity id must contain 40 bytes");
        return new FullGuid(ParticipantId.fromBytes(Arrays.copyOfRange(bytes, 0, ParticipantId.LENGTH)),
                ByteBuffer.wrap(bytes, ParticipantId.LENGTH, Long.BYTES).getLong());
    }

    public static FullGuid fromHex(String hex) {
        Objects.requireNonNull(hex, "hex");
        return fromBytes(HexFormat.of().parseHex(hex));
    }

    public ParticipantId participantId() {
        return participantId;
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
        return ByteBuffer.allocate(LENGTH).put(participantId.bytes()).putLong(counter).array();
    }

    public String hex() {
        return HexFormat.of().formatHex(bytes());
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof FullGuid other && counter == other.counter && participantId.equals(other.participantId);
    }

    @Override
    public int hashCode() {
        return 31 * Long.hashCode(counter) + participantId.hashCode();
    }

    @Override
    public String toString() {
        return hex();
    }
}
