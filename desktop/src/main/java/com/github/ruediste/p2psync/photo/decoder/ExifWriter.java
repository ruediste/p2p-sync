package com.github.ruediste.p2psync.photo.decoder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Copies the metadata of a TIFF file, on which many RAW formats are based, to a JPEG file.
 * Only what is useful for photos is copied, and nothing describing the original image.
 */
final class ExifWriter {
    private static final int EXIF_DIRECTORY = 0x8769;
    private static final int GPS_DIRECTORY = 0x8825;
    /** Description, camera, time, artist, copyright. */
    private static final Set<Integer> IMAGE_TAGS = Set.of(0x010E, 0x010F, 0x0110, 0x0132, 0x013B, 0x8298);
    /** Exposure, aperture, sensitivity, times with their zones, flash, focal length, lens. */
    private static final Set<Integer> EXIF_TAGS = Set.of(0x829A, 0x829D, 0x8822, 0x8827, 0x9003, 0x9004, 0x9010, 0x9011,
            0x9012, 0x9204, 0x9207, 0x9209, 0x920A, 0x9290, 0x9291, 0xA405, 0xA433, 0xA434);
    private static final int[] TYPE_BYTES = { 0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8 };
    private static final int MAX_ENTRY_BYTES = 2000;
    private static final int LONG_TYPE = 4;

    private ExifWriter() {
    }

    /** The values are in big endian order. */
    private record Entry(int type, int count, byte[] value) {
    }

    /** Writes a JPEG file, inserting the metadata of the TIFF file. Damaged metadata is ignored. */
    static void insert(byte[] jpeg, ByteBuffer tiff, OutputStream target) throws IOException {
        byte[] exif = null;
        try {
            exif = copy(tiff);
        } catch (IndexOutOfBoundsException | BufferUnderflowException | IllegalArgumentException e) {
            // damaged, or another format
        }
        target.write(jpeg, 0, 2);
        if (exif != null) {
            byte[] header = "Exif\0\0".getBytes(StandardCharsets.US_ASCII);
            target.write(ByteBuffer.allocate(4 + header.length).putShort((short) 0xFFE1)
                    .putShort((short) (2 + header.length + exif.length)).put(header).array());
            target.write(exif);
        }
        target.write(jpeg, 2, jpeg.length - 2);
    }

    private static byte[] copy(ByteBuffer tiff) {
        tiff.order(tiff.get(0) == 'I' ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        int main = tiff.getInt(4);
        var image = read(tiff, main, IMAGE_TAGS);
        var exif = read(tiff, main, Set.of(EXIF_DIRECTORY)).get(EXIF_DIRECTORY);
        var exifEntries = exif == null ? new TreeMap<Integer, Entry>()
                : read(tiff, ByteBuffer.wrap(exif.value).getInt(), EXIF_TAGS);
        var gps = read(tiff, main, Set.of(GPS_DIRECTORY)).get(GPS_DIRECTORY);
        var gpsEntries = gps == null ? new TreeMap<Integer, Entry>()
                : read(tiff, ByteBuffer.wrap(gps.value).getInt(), null);

        // placeholders, so the size does not change
        if (!exifEntries.isEmpty())
            image.put(EXIF_DIRECTORY, new Entry(LONG_TYPE, 1, new byte[4]));
        if (!gpsEntries.isEmpty())
            image.put(GPS_DIRECTORY, new Entry(LONG_TYPE, 1, new byte[4]));
        int exifStart = 8 + size(image);
        int gpsStart = exifStart + (exifEntries.isEmpty() ? 0 : size(exifEntries));
        image.computeIfPresent(EXIF_DIRECTORY, (tag, entry) -> new Entry(LONG_TYPE, 1, ByteBuffer.allocate(4).putInt(
                exifStart).array()));
        image.computeIfPresent(GPS_DIRECTORY, (tag, entry) -> new Entry(LONG_TYPE, 1, ByteBuffer.allocate(4).putInt(
                gpsStart).array()));
        var out = new ByteArrayOutputStream();
        out.writeBytes(ByteBuffer.allocate(8).put((byte) 'M').put((byte) 'M').putShort((short) 42).putInt(8).array());
        write(image, 8, out);
        if (!exifEntries.isEmpty())
            write(exifEntries, exifStart, out);
        if (!gpsEntries.isEmpty())
            write(gpsEntries, gpsStart, out);
        // the limit of a segment
        return out.size() > 60_000 ? null : out.toByteArray();
    }

    /** @param tags {@code null} for all */
    private static TreeMap<Integer, Entry> read(ByteBuffer tiff, int directory, Set<Integer> tags) {
        var result = new TreeMap<Integer, Entry>();
        int count = Short.toUnsignedInt(tiff.getShort(directory));
        for (int i = 0; i < count; i++) {
            int position = directory + 2 + 12 * i;
            int tag = Short.toUnsignedInt(tiff.getShort(position));
            int type = Short.toUnsignedInt(tiff.getShort(position + 2));
            long values = Integer.toUnsignedLong(tiff.getInt(position + 4));
            if (tags != null && !tags.contains(tag) || type == 0 || type >= TYPE_BYTES.length
                    || values * TYPE_BYTES[type] > MAX_ENTRY_BYTES)
                continue;
            int length = (int) values * TYPE_BYTES[type];
            int start = length <= 4 ? position + 8 : tiff.getInt(position + 8);
            var value = ByteBuffer.allocate(length);
            // rational numbers consist of two integers
            int unit = type == 5 || type == 10 ? 4 : TYPE_BYTES[type];
            for (int offset = 0; offset < length; offset += unit) {
                switch (unit) {
                    case 2 -> value.putShort(tiff.getShort(start + offset));
                    case 4 -> value.putInt(tiff.getInt(start + offset));
                    case 8 -> value.putLong(tiff.getLong(start + offset));
                    default -> value.put(tiff.get(start + offset));
                }
            }
            result.put(tag, new Entry(type, (int) values, value.array()));
        }
        return result;
    }

    private static int padded(int length) {
        return length + (length & 1);
    }

    private static int size(Map<Integer, Entry> entries) {
        return 2 + 12 * entries.size() + 4 + entries.values().stream().mapToInt(entry -> entry.value.length <= 4 ? 0
                : padded(entry.value.length)).sum();
    }

    private static void write(TreeMap<Integer, Entry> entries, int start, ByteArrayOutputStream target) {
        var result = ByteBuffer.allocate(size(entries));
        int values = 2 + 12 * entries.size() + 4;
        result.putShort((short) entries.size());
        for (var item : entries.entrySet()) {
            var entry = item.getValue();
            result.putShort(item.getKey().shortValue()).putShort((short) entry.type).putInt(entry.count);
            if (entry.value.length <= 4)
                result.put(java.util.Arrays.copyOf(entry.value, 4));
            else {
                result.putInt(start + values);
                result.put(values, entry.value);
                values += padded(entry.value.length);
            }
        }
        target.writeBytes(result.array());
    }
}
