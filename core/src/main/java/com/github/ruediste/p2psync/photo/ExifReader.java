package com.github.ruediste.p2psync.photo;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Reads what is needed from the Exif metadata of a file, for platforms without a function
 * for this.
 */
public final class ExifReader {
    private static final int ORIENTATION = 0x0112;
    private static final int EXIF_DIRECTORY = 0x8769;
    private static final int DATE_TIME_ORIGINAL = 0x9003;
    private static final int OFFSET_TIME_ORIGINAL = 0x9011;
    private static final byte[] EXIF_HEADER = "Exif\0\0".getBytes(StandardCharsets.US_ASCII);
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy:MM:dd HH:mm:ss");

    private ExifReader() {
    }

    /**
     * @param orientation how the image has to be rotated and mirrored, 1 to 8 as defined by
     *                    Exif. 1 if nothing has to be done
     * @param takenAt     in the time zone of the place, {@code null} if not known
     * @param offset      of this time zone, {@code null} if not known
     */
    public record Exif(int orientation, LocalDateTime takenAt, ZoneOffset offset) {
        public static final Exif NONE = new Exif(1, null, null);

        /** Whether the width and height are exchanged. */
        public boolean isTransposed() {
            return orientation >= 5;
        }
    }

    /** Damaged metadata is ignored. */
    public static Exif readJpeg(PhotoData data) {
        try {
            for (long offset = 2; offset + 4 <= data.size();) {
                var segment = ByteBuffer.wrap(data.read(offset, 4));
                int marker = Short.toUnsignedInt(segment.getShort());
                int length = Short.toUnsignedInt(segment.getShort());
                // the metadata is located before the image
                if (marker < 0xFFC0 || marker == 0xFFDA || length < 2)
                    break;
                if (marker == 0xFFE1) {
                    byte[] content = data.read(offset + 4, length - 2);
                    if (content.length > EXIF_HEADER.length && ByteBuffer.wrap(content, 0, EXIF_HEADER.length)
                            .equals(ByteBuffer.wrap(EXIF_HEADER)))
                        return readTiff(ByteBuffer.wrap(content, EXIF_HEADER.length,
                                content.length - EXIF_HEADER.length).slice());
                }
                offset += 2 + length;
            }
        } catch (IndexOutOfBoundsException | BufferUnderflowException | IllegalArgumentException e) {
            // damaged
        }
        return Exif.NONE;
    }

    /**
     * Reads metadata outside of a JPEG file. Damaged metadata is ignored.
     *
     * @param tiff starts with the TIFF header
     */
    public static Exif read(ByteBuffer tiff) {
        try {
            return readTiff(tiff.slice());
        } catch (IndexOutOfBoundsException | BufferUnderflowException | IllegalArgumentException e) {
            return Exif.NONE;
        }
    }

    private static Exif readTiff(ByteBuffer tiff) {
        tiff.order(tiff.get(0) == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        int directory = tiff.getInt(4);
        int entry = find(tiff, directory, ORIENTATION);
        int orientation = entry < 0 ? 1 : tiff.getShort(entry + 8);
        if (orientation < 1 || orientation > 8)
            orientation = 1;
        LocalDateTime takenAt = null;
        ZoneOffset offset = null;
        int exif = find(tiff, directory, EXIF_DIRECTORY);
        if (exif >= 0) {
            int exifDirectory = tiff.getInt(exif + 8);
            try {
                String time = text(tiff, find(tiff, exifDirectory, DATE_TIME_ORIGINAL));
                takenAt = time == null ? null : LocalDateTime.parse(time, DATE_TIME);
                String zone = text(tiff, find(tiff, exifDirectory, OFFSET_TIME_ORIGINAL));
                offset = zone == null ? null : ZoneOffset.of(zone);
            } catch (DateTimeException e) {
                // cameras without a set clock write spaces or zeros
            }
        }
        return new Exif(orientation, takenAt, offset);
    }

    /** The position of an entry of a directory, -1 if missing. */
    private static int find(ByteBuffer tiff, int directory, int tag) {
        int count = Short.toUnsignedInt(tiff.getShort(directory));
        for (int i = 0; i < count; i++) {
            int entry = directory + 2 + 12 * i;
            if (Short.toUnsignedInt(tiff.getShort(entry)) == tag)
                return entry;
        }
        return -1;
    }

    private static String text(ByteBuffer tiff, int entry) {
        if (entry < 0)
            return null;
        int length = tiff.getInt(entry + 4);
        if (length < 0 || length > 100)
            return null;
        byte[] data = new byte[length];
        // short values are stored in the entry itself
        tiff.get(length <= 4 ? entry + 8 : tiff.getInt(entry + 8), data);
        return new String(data, StandardCharsets.US_ASCII).replace("\0", "").strip();
    }
}
