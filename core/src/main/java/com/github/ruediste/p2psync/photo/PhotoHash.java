package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.function.BooleanSupplier;

import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.sync.DataPart;
import com.google.protobuf.ByteString;

/**
 * The SHA-256 hash of a photo file. The one of the original identifies the photo,
 * the one of the full file its content.
 */
public final class PhotoHash implements Comparable<PhotoHash> {
    public static final int LENGTH = 32;

    public static final KeyType<PhotoHash> KEY_TYPE = new KeyType<>() {
        @Override
        public ByteBuffer serialize(PhotoHash value) {
            return ByteBuffer.wrap(value.bytes.clone());
        }

        @Override
        public PhotoHash deserialize(ByteBuffer buffer) {
            return from(buffer);
        }

        @Override
        public int keySize() {
            return LENGTH;
        }
    };

    static final PhotoHash LOWEST = new PhotoHash(new byte[LENGTH]);

    private final byte[] bytes;

    private PhotoHash(byte[] bytes) {
        if (bytes.length != LENGTH)
            throw new IllegalArgumentException("A hash must contain " + LENGTH + " bytes");
        this.bytes = bytes;
    }

    /** @throws IllegalArgumentException if the length is wrong */
    public static PhotoHash fromBytes(byte[] bytes) {
        return new PhotoHash(bytes.clone());
    }

    /** The reverse of {@link #toString()}. */
    public static PhotoHash fromHex(String hex) {
        return fromBytes(java.util.HexFormat.of().parseHex(hex));
    }

    public static PhotoHash fromProto(ByteString bytes) {
        return new PhotoHash(bytes.toByteArray());
    }

    static PhotoHash from(ByteBuffer buffer) {
        var bytes = new byte[LENGTH];
        buffer.get(bytes);
        return new PhotoHash(bytes);
    }

    /**
     * The hash of a file.
     *
     * @param cancelled checked regularly
     * @return {@code null} if cancelled
     */
    static PhotoHash of(InputStream in, BooleanSupplier cancelled) throws IOException {
        var digest = DataPart.newDigest();
        byte[] buffer = new byte[256 * 1024];
        for (int length = in.read(buffer); length >= 0; length = in.read(buffer)) {
            digest.update(buffer, 0, length);
            if (cancelled.getAsBoolean())
                return null;
        }
        return fromBytes(digest.digest());
    }

    void writeTo(ByteBuffer buffer) {
        buffer.put(bytes);
    }

    public ByteString toProto() {
        return ByteString.copyFrom(bytes);
    }

    @Override
    public int compareTo(PhotoHash other) {
        return Arrays.compareUnsigned(bytes, other.bytes);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof PhotoHash other && Arrays.equals(bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return ByteBuffer.wrap(bytes).getInt();
    }

    @Override
    public String toString() {
        return HexFormat.of().formatHex(bytes);
    }
}
