package com.github.ruediste.p2psync.node;

import java.util.function.LongFunction;

import com.google.protobuf.ByteString;

/**
 * Splits the parts of messages and operations into the chunks sent by the
 * protocols. More data is read at once than sent, as reading requires the node
 * lock.
 */
public final class PartTransferHelper {
    /** Maximum amount of data in a chunk. */
    public static final int MAX_CHUNK_BYTES = 64 * 1024;
    /** The amount of data read at once. */
    public static final int READ_BYTES = 1024 * 1024;

    private PartTransferHelper() {
    }

    public interface ChunkWriter {
        /** @param lastOfPart whether the chunk reaches the end of the part */
        void write(long offset, ByteString data, boolean lastOfPart);
    }

    /**
     * Sends a part, starting at the given offset. At least one chunk is sent, which
     * is
     * empty if the offset is the end of the part.
     *
     * @param reader returns the data at an offset: {@link #READ_BYTES}, or less at
     *               the
     *               end of the part
     */
    public static void send(long offset, long length, LongFunction<byte[]> reader, ChunkWriter writer) {
        if (offset < 0 || offset > length)
            throw new IllegalArgumentException("The offset " + offset + " is not within the part");
        do {
            byte[] data = reader.apply(offset);
            if (data.length == 0 && offset < length)
                throw new IllegalStateException("The part is shorter than expected");
            int pos = 0;
            do {
                int size = Math.min(MAX_CHUNK_BYTES, data.length - pos);
                writer.write(offset, ByteString.copyFrom(data, pos, size), offset + size == length);
                pos += size;
                offset += size;
            } while (pos < data.length);
        } while (offset < length);
    }
}
