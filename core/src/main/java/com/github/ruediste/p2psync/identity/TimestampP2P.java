package com.github.ruediste.p2psync.identity;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

import com.github.ruediste.p2psync.proto.Common.P2PTimestampProto;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.google.protobuf.ByteString;

public class TimestampP2P implements Comparable<TimestampP2P> {
    public static final int LENGTH = Long.BYTES + ParticipantId.LENGTH;
    private final long counter;
    private final ParticipantId participantId;

    public TimestampP2P(long counter, ParticipantId participantId) {
        this.participantId = Objects.requireNonNull(participantId, "participantId");
        this.counter = counter;
    }

    public static KeyType<TimestampP2P> KEY_TYPE = new KeyType<TimestampP2P>() {

        @Override
        public ByteBuffer serialize(TimestampP2P value) {
            return ByteBuffer.wrap(value.bytes());
        }

        @Override
        public TimestampP2P deserialize(ByteBuffer buffer) {
            var bytes = new byte[LENGTH];
            buffer.get(bytes);
            return fromBytes(bytes);
        }

        @Override
        public int keySize() {
            return LENGTH;
        }

    };

    public static TimestampP2P fromBytes(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length != LENGTH)
            throw new IllegalArgumentException("Timestamp must contain " + LENGTH + " bytes");
        return new TimestampP2P(
                ByteBuffer.wrap(bytes, 0, Long.BYTES).getLong(),
                ParticipantId.fromBytes(Arrays.copyOfRange(bytes, Long.BYTES, LENGTH)));
    }

    public static TimestampP2P fromHex(String hex) {
        Objects.requireNonNull(hex, "hex");
        return fromBytes(HexFormat.of().parseHex(hex));
    }

    /** @throws IllegalArgumentException if the length is wrong */
    public static TimestampP2P fromProto(P2PTimestampProto proto) {
        return fromBytes(proto.getData().toByteArray());
    }

    public P2PTimestampProto toProto() {
        return P2PTimestampProto.newBuilder().setData(ByteString.copyFrom(bytes())).build();
    }

    public ParticipantId participantId() {
        return participantId;
    }

    public long counter() {
        return counter;
    }

    public byte[] bytes() {
        return ByteBuffer.allocate(LENGTH).putLong(counter).put(participantId.bytes()).array();
    }

    public String hex() {
        return HexFormat.of().formatHex(bytes());
    }

    @Override
    public int compareTo(TimestampP2P other) {
        var result = Long.compare(counter, other.counter);
        if (result != 0)
            return result;
        return participantId.compareTo(other.participantId);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof TimestampP2P other && counter == other.counter
                && participantId.equals(other.participantId);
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
