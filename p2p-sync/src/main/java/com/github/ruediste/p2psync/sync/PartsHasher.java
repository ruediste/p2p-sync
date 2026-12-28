package com.github.ruediste.p2psync.sync;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.LongFunction;

import com.github.ruediste.p2psync.storage.BlobPartMap;

/**
 * Calculates the hash which is signed in place of content consisting of several
 * parts. Each part is preceded by its length, so moving data from one part to
 * the next one changes the hash. The parts can be added in chunks, such that
 * large ones do not have to fit into memory. See {@code doc/core-concepts.md}.
 */
public final class PartsHasher {
    public static final int CHUNK_SIZE = 1024 * 1024;

    private final MessageDigest digest;
    /** The number of bytes missing from the current part. */
    private long remaining;

    public PartsHasher() {
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** Starts the next part. Its data is added by {@link #update(byte[])}. */
    public PartsHasher startPart(long length) {
        checkPartComplete();
        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(length).flip());
        remaining = length;
        return this;
    }

    /** Adds the next chunk of the current part. */
    public PartsHasher update(byte[] data) {
        if (data.length > remaining)
            throw new IllegalStateException("The part is longer than announced");
        digest.update(data);
        remaining -= data.length;
        return this;
    }

    /** Adds a whole part. */
    public PartsHasher addPart(byte[] data) {
        return startPart(data.length).update(data);
    }

    /**
     * Adds a whole part, reading it in chunks.
     *
     * @param reader returns the data at the given offset: {@link #CHUNK_SIZE} bytes,
     *               or less at the end of the part
     */
    public PartsHasher addPart(long length, LongFunction<byte[]> reader) {
        startPart(length);
        for (long offset = 0; offset < length; offset += CHUNK_SIZE)
            update(reader.apply(offset));
        return this;
    }

    /**
     * Adds the data parts of a key, which are all but part 0.
     *
     * @throws IllegalArgumentException if a part is missing
     */
    public <K> PartsHasher addDataParts(BlobPartMap<K> map, K key) {
        int expected = 1;
        for (int part : map.parts(key)) {
            if (part == 0)
                continue;
            if (part != expected++)
                throw new IllegalArgumentException("Part " + (expected - 1) + " is missing");
            long length = map.length(key, part);
            startPart(length);
            for (long offset = 0; offset < length; offset += CHUNK_SIZE)
                update(map.read(key, part, offset, CHUNK_SIZE));
        }
        return this;
    }

    public byte[] finish() {
        checkPartComplete();
        return digest.digest();
    }

    private void checkPartComplete() {
        if (remaining != 0)
            throw new IllegalStateException(remaining + " bytes of the part are missing");
    }
}
