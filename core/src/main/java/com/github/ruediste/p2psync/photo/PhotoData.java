package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/** Access to the content of a photo file, which can be too large for the memory. */
public interface PhotoData {
    /** In bytes. */
    long size();

    /** Returns less data if the end is reached, and at most 1 MiB. */
    byte[] read(long offset, int length);

    static PhotoData of(byte[] data) {
        return new PhotoData() {
            @Override
            public long size() {
                return data.length;
            }

            @Override
            public byte[] read(long offset, int length) {
                int start = (int) Math.min(offset, data.length);
                return java.util.Arrays.copyOfRange(data, start, (int) Math.min(data.length, start + (long) length));
            }
        };
    }

    /** A stream of the entire content. */
    default InputStream open() {
        return new InputStream() {
            private static final int BUFFER_BYTES = 256 * 1024;
            private byte[] buffer = new byte[0];
            private int position;
            private long offset;

            private boolean fill() {
                if (position == buffer.length) {
                    buffer = PhotoData.this.read(offset, BUFFER_BYTES);
                    offset += buffer.length;
                    position = 0;
                }
                return position < buffer.length;
            }

            @Override
            public int read() {
                return fill() ? buffer[position++] & 0xFF : -1;
            }

            @Override
            public int read(byte[] target, int start, int length) throws IOException {
                Objects.checkFromIndexSize(start, length, target.length);
                if (length == 0)
                    return 0;
                if (!fill())
                    return -1;
                int count = Math.min(length, buffer.length - position);
                System.arraycopy(buffer, position, target, start, count);
                position += count;
                return count;
            }
        };
    }
}
