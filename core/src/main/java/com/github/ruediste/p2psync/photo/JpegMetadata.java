package com.github.ruediste.p2psync.photo;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The metadata of a JPEG file: EXIF including the time, the location and the
 * orientation, XMP, and the color profile. It is copied without interpreting it.
 */
public final class JpegMetadata {
    private static final int START_OF_IMAGE = 0xd8;
    private static final int START_OF_SCAN = 0xda;
    private static final int END_OF_IMAGE = 0xd9;
    private static final int APP0 = 0xe0;
    private static final int APP1 = 0xe1;
    private static final int APP2 = 0xe2;
    private static final int APP13 = 0xed;
    private static final int COMMENT = 0xfe;

    private static final byte[] EXIF = "Exif\0\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] XMP = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] COLOR_PROFILE = "ICC_PROFILE\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MULTI_PICTURE = "MPF\0".getBytes(StandardCharsets.US_ASCII);
    /** The gain maps of Android and ISO 21496-1, and the one of Apple. */
    private static final List<byte[]> GAIN_MAPS = List.of("http://ns.adobe.com/hdr-gain-map/".getBytes(StandardCharsets.US_ASCII),
            "urn:iso:std:iso:ts:21496".getBytes(StandardCharsets.US_ASCII),
            "HDRGainMap".getBytes(StandardCharsets.US_ASCII));

    private record Segment(int marker, byte[] data) {
        boolean isColorProfile() {
            return marker == APP2 && startsWith(data, COLOR_PROFILE);
        }

        boolean isMetadata() {
            // the index of the other pictures in the file would be wrong afterwards
            return marker == APP1 || marker == APP13 || marker == COMMENT || isColorProfile();
        }
    }

    private final List<Segment> segments;
    private final boolean gainMap;
    private final boolean complete;

    private JpegMetadata(List<Segment> segments, boolean gainMap, boolean complete) {
        this.segments = segments;
        this.gainMap = gainMap;
        this.complete = complete;
    }

    /** @return empty if this is not a valid JPEG file */
    public static Optional<JpegMetadata> read(byte[] file) {
        var segments = new ArrayList<Segment>();
        int end = readSegments(file, segments);
        if (end < 0)
            return Optional.empty();
        boolean multiPicture = segments.stream().anyMatch(s -> s.marker == APP2 && startsWith(s.data, MULTI_PICTURE));
        // Samsung and Google declare the gain map in the main picture, Apple only in the one of the gain map
        boolean gainMap = segments.stream().anyMatch(s -> GAIN_MAPS.stream().anyMatch(name -> indexOf(s.data, name, 0) >= 0))
                || multiPicture && GAIN_MAPS.stream().anyMatch(name -> indexOf(file, name, end) >= 0);
        return Optional.of(new JpegMetadata(segments.stream().filter(Segment::isMetadata).toList(), gainMap,
                indexOf(file, new byte[] { (byte) 0xff, (byte) END_OF_IMAGE }, end) >= 0));
    }

    /**
     * Whether the end of the photo is present. Android decodes a truncated file without an error, and fills the
     * missing part with gray.
     */
    public boolean isComplete() {
        return complete;
    }

    /**
     * Whether the photo contains information for HDR displays, which is lost when it
     * is encoded again.
     */
    public boolean hasGainMap() {
        return gainMap;
    }

    /** The EXIF data without the header used in JPEG files, for other formats. Null if there is none. */
    public byte[] exif() {
        return content(APP1, EXIF, 0);
    }

    /** The XMP data for other formats. Null if there is none. */
    public byte[] xmp() {
        return content(APP1, XMP, 0);
    }

    /** The color profile for other formats. Null if there is none. */
    public byte[] colorProfile() {
        // the header is followed by the index of the segment and the number of them
        return content(APP2, COLOR_PROFILE, 2);
    }

    /** Joins the segments with this header, without the header. */
    private byte[] content(int marker, byte[] header, int skipped) {
        var out = new ByteArrayOutputStream();
        for (var segment : segments)
            if (segment.marker == marker && startsWith(segment.data, header) && segment.data.length > header.length + skipped)
                out.write(segment.data, header.length + skipped, segment.data.length - header.length - skipped);
        return out.size() == 0 ? null : out.toByteArray();
    }

    /**
     * Adds the metadata to a photo without any. If it already contains a color
     * profile, that one is used, as it was created by the encoder and describes the
     * pixels.
     *
     * @throws IllegalArgumentException if this is not a valid JPEG file
     */
    public byte[] addTo(byte[] reduced) {
        var existing = new ArrayList<Segment>();
        int end = readSegments(reduced, existing);
        if (end < 0)
            throw new IllegalArgumentException("Not a JPEG file");
        boolean hasProfile = existing.stream().anyMatch(Segment::isColorProfile);
        var out = new ByteArrayOutputStream(reduced.length + 65536);
        out.write(0xff);
        out.write(START_OF_IMAGE);
        // EXIF should be the first segment, and JFIF is not necessary
        for (var segment : segments)
            if (!(hasProfile && segment.isColorProfile()))
                write(out, segment);
        for (var segment : existing)
            if (segment.marker != APP0 && segment.marker != APP1)
                write(out, segment);
        out.write(reduced, end, reduced.length - end);
        return out.toByteArray();
    }

    private static void write(ByteArrayOutputStream out, Segment segment) {
        out.write(0xff);
        out.write(segment.marker);
        out.write(segment.data.length + 2 >> 8);
        out.write(segment.data.length + 2);
        out.write(segment.data, 0, segment.data.length);
    }

    /**
     * Reads all segments before the compressed data.
     *
     * @return the position of the first segment of the compressed data, or -1 if the
     *         file is not valid
     */
    private static int readSegments(byte[] file, List<Segment> result) {
        if (file.length < 4 || (file[0] & 0xff) != 0xff || (file[1] & 0xff) != START_OF_IMAGE)
            return -1;
        int position = 2;
        while (position + 4 <= file.length) {
            if ((file[position] & 0xff) != 0xff)
                return -1;
            int marker = file[position + 1] & 0xff;
            if (marker == 0xff) {
                // additional fill byte
                position++;
                continue;
            }
            if (marker == START_OF_SCAN)
                return position;
            if (marker == END_OF_IMAGE)
                return -1;
            int length = (file[position + 2] & 0xff) << 8 | file[position + 3] & 0xff;
            if (length < 2 || position + 2 + length > file.length)
                return -1;
            var data = new byte[length - 2];
            System.arraycopy(file, position + 4, data, 0, data.length);
            result.add(new Segment(marker, data));
            position += 2 + length;
        }
        return -1;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        return data.length >= prefix.length && indexOf(data, prefix, 0, 1) == 0;
    }

    private static int indexOf(byte[] data, byte[] search, int from) {
        return indexOf(data, search, from, data.length);
    }

    private static int indexOf(byte[] data, byte[] search, int from, int to) {
        for (int i = from; i < to && i + search.length <= data.length; i++) {
            int matching = 0;
            while (matching < search.length && data[i + matching] == search[matching])
                matching++;
            if (matching == search.length)
                return i;
        }
        return -1;
    }
}
