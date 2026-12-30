package com.github.ruediste.p2psync.sync;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;

import com.github.ruediste.p2psync.proto.Common.DataPartProto;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.google.protobuf.ByteString;

/**
 * Describes a data part of an operation or message, which can be large. The
 * description is contained in the signed object, so the signature covers the
 * data too. The hash is calculated while the data is written or received. See
 * {@code doc/core-concepts.md}.
 *
 * @param sha256 the SHA-256 hash of the data
 */
public record DataPart(long length, ByteString sha256) {
    private static final int HASH_LENGTH = 32;

    public DataPart {
        Objects.requireNonNull(sha256, "sha256");
        if (length < 0)
            throw new IllegalArgumentException("Invalid length " + length);
        if (sha256.size() != HASH_LENGTH)
            throw new IllegalArgumentException("Missing or invalid hash of a data part");
    }

    /** Describes data which is in memory. */
    public static DataPart of(byte[] data) {
        return new DataPart(data.length, sha256(data));
    }

    /** @throws IllegalArgumentException if the length or the hash is invalid */
    public static DataPart fromProto(DataPartProto proto) {
        return new DataPart(proto.getLength(), proto.getSha256());
    }

    public DataPartProto toProto() {
        return DataPartProto.newBuilder().setLength(length).setSha256(sha256).build();
    }

    /** Whether the data parts of a key (all but part 0) have these lengths. */
    public static <K> boolean areStored(List<DataPart> parts, BlobPartMap<K> map, K key) {
        var numbers = map.parts(key).stream().filter(part -> part != 0).toList();
        return numbers.equals(IntStream.rangeClosed(1, parts.size()).boxed().toList())
                && numbers.stream().allMatch(part -> map.length(key, part) == parts.get(part - 1).length);
    }

    public static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static ByteString sha256(byte[] data) {
        return ByteString.copyFrom(newDigest().digest(data));
    }
}
