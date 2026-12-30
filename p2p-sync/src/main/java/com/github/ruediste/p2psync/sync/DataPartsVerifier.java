package com.github.ruediste.p2psync.sync;

import java.security.MessageDigest;
import java.util.List;

import com.google.protobuf.ByteString;

/**
 * Compares data parts with their descriptions while they are being received.
 * The data is hashed as it arrives, so it does not have to be read back. Only
 * after an interruption, the beginning of the current part has to be read once.
 */
public final class DataPartsVerifier {
    private static final int CHUNK_SIZE = 1024 * 1024;

    /** Reads data which was received before an interruption. */
    @FunctionalInterface
    public interface Reader {
        /** @return as many bytes as requested */
        byte[] read(long offset, int length);
    }

    private final List<DataPart> parts;
    /** The number of the current part. Data parts start with 1. */
    private int part;
    private long length;
    /** {@code null} if the current part is complete. */
    private MessageDigest digest;

    /** @param parts from the signed object, whose signature has been verified */
    public DataPartsVerifier(List<DataPart> parts) {
        this.parts = List.copyOf(parts);
    }

    /**
     * Continues after an interruption. The earlier parts have been verified before.
     *
     * @param offset the amount of data of the part which has been received
     * @throws IllegalArgumentException if this data is not valid
     */
    public void resume(int part, long offset, Reader reader) {
        this.part = part - 1;
        digest = null;
        for (long position = 0; position < offset;) {
            byte[] data = reader.read(position, (int) Math.min(CHUNK_SIZE, offset - position));
            if (data.length == 0)
                throw new IllegalArgumentException("The data received before is missing");
            add(part, data);
            position += data.length;
        }
    }

    /**
     * Adds the data following the one received so far, either of the same or of the
     * next part.
     *
     * @throws IllegalArgumentException if the data does not match the description
     */
    public void add(int part, byte[] data) {
        if (part != this.part) {
            if (part != this.part + 1 || digest != null)
                throw new IllegalArgumentException("Data part " + this.part + " is not complete");
            if (part > parts.size())
                throw new IllegalArgumentException("Unexpected data part " + part);
            this.part = part;
            length = 0;
            digest = DataPart.newDigest();
        } else if (digest == null) {
            if (data.length > 0)
                throw new IllegalArgumentException("Data part " + part + " is too long");
            return;
        }
        DataPart expected = parts.get(part - 1);
        length += data.length;
        if (length > expected.length())
            throw new IllegalArgumentException("Data part " + part + " is too long");
        digest.update(data);
        if (length == expected.length()) {
            if (!ByteString.copyFrom(digest.digest()).equals(expected.sha256()))
                throw new IllegalArgumentException("The hash of data part " + part + " does not match");
            digest = null;
        }
    }

    /** Whether all data of the current part has been received and is valid. */
    public boolean isPartComplete() {
        return digest == null;
    }

    /** Whether all parts have been received and are valid. */
    public boolean isComplete() {
        return part == parts.size() && digest == null;
    }
}
