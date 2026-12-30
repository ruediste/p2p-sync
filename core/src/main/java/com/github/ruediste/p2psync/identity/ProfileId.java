package com.github.ruediste.p2psync.identity;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.libp2p.security.CryptoUtils;
import com.github.ruediste.p2psync.proto.Common.ProfileIdProto;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.google.protobuf.ByteString;

public final class ProfileId implements Comparable<ProfileId> {
    public static final int LENGTH = 32;
    private static final byte[] DOMAIN = "p2p-sync:profile-id:v1:".getBytes(StandardCharsets.US_ASCII);

    public static final KeyType<ProfileId> KEY_TYPE = new KeyType<>() {
        @Override
        public ByteBuffer serialize(ProfileId value) {
            return ByteBuffer.wrap(value.bytes());
        }

        @Override
        public ProfileId deserialize(ByteBuffer buffer) {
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

    private ProfileId(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length != LENGTH)
            throw new IllegalArgumentException("ProfileId must contain 32 bytes");
        this.bytes = bytes.clone();
        hashCode = Arrays.hashCode(this.bytes);
    }

    public static ProfileId fromBytes(byte[] bytes) {
        return new ProfileId(bytes);
    }

    public static ProfileId fromPublicKey(PubKey publicKey) {
        Objects.requireNonNull(publicKey, "publicKey");
        byte[] key = publicKey.bytes();
        return new ProfileId(CryptoUtils.sha256(ByteBuffer.allocate(DOMAIN.length + key.length)
                .put(DOMAIN).put(key).array()));
    }

    /**
     * @throws IllegalArgumentException if the id is missing or has the wrong length
     */
    public static ProfileId fromProto(ProfileIdProto proto) {
        return fromBytes(proto.getData().toByteArray());
    }

    public ProfileIdProto toProto() {
        return ProfileIdProto.newBuilder().setData(ByteString.copyFrom(bytes())).build();
    }

    public byte[] bytes() {
        return bytes.clone();
    }

    public String hex() {
        return HexFormat.of().formatHex(bytes);
    }

    @Override
    public int compareTo(ProfileId other) {
        return Arrays.compareUnsigned(bytes, other.bytes);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ProfileId id && Arrays.equals(bytes, id.bytes);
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