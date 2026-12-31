package com.github.ruediste.p2psync.photo;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Recognizes the format of a file by its content, see {@code doc/photos.md}. Neither the
 * name nor the media type are used, as they can be wrong.
 */
public final class PhotoFormats {
    static final int JPEG_HEADER_BYTES = 3;
    private static final byte[] PNG_SIGNATURE = { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' };
    private static final int MAX_BRANDS_BYTES = 1024;
    /** The number of boxes of an MP4 file on each level, to limit the time for damaged files. */
    private static final int MAX_BOXES = 10_000;
    /** The sample entries of the supported video codecs: H.264, H.265, VP9 and AV1. */
    private static final Set<String> VIDEO_CODECS = Set.of("avc1", "avc3", "hvc1", "hev1", "vp09", "av01");
    /** The brands of MP4 files. QuickTime files have the brand "qt  ". */
    private static final Set<String> MP4_BRANDS = Set.of("isom", "iso2", "iso4", "iso5", "iso6", "mp41", "mp42", "avc1",
            "M4V ", "M4VH", "M4VP", "3gp4", "3gp5", "3gp6", "3gp7");

    private PhotoFormats() {
    }

    static boolean isJpeg(byte[] header) {
        return header.length >= JPEG_HEADER_BYTES && header[0] == (byte) 0xFF && header[1] == (byte) 0xD8
                && header[2] == (byte) 0xFF;
    }

    /**
     * Whether a JPEG file is not larger than this, without decoding it.
     *
     * @param maxPixels of the longer side
     */
    static boolean isJpegWithin(byte[] file, int maxPixels) {
        if (!isJpeg(file))
            return false;
        int offset = 2;
        while (offset + 9 <= file.length && file[offset] == (byte) 0xFF) {
            int marker = file[offset + 1] & 0xFF;
            // start of frame, except for the markers with another meaning
            if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                var frame = ByteBuffer.wrap(file, offset + 5, 4);
                int height = Short.toUnsignedInt(frame.getShort());
                int width = Short.toUnsignedInt(frame.getShort());
                return width > 0 && height > 0 && Math.max(width, height) <= maxPixels;
            }
            offset += 2 + Short.toUnsignedInt(ByteBuffer.wrap(file, offset + 2, 2).getShort());
        }
        return false;
    }

    /**
     * The format of a full file, {@code null} if the file cannot be used as such.
     */
    public static PhotoFormat detect(PhotoData data) {
        byte[] header = data.read(0, 32);
        if (isJpeg(header))
            return PhotoFormat.JPEG;
        if (header.length >= PNG_SIGNATURE.length
                && Arrays.equals(header, 0, PNG_SIGNATURE.length, PNG_SIGNATURE, 0, PNG_SIGNATURE.length))
            return isAnimatedPng(data) ? null : PhotoFormat.PNG;
        if (header.length < 16)
            return null;
        if (text(header, 0).equals("RIFF") && text(header, 8).equals("WEBP"))
            return isAnimatedWebp(header) ? null : PhotoFormat.WEBP;
        if (text(header, 4).equals("ftyp"))
            return isoFormat(data);
        return null;
    }

    private static String text(byte[] data, int offset) {
        return new String(data, offset, 4, StandardCharsets.ISO_8859_1);
    }

    private static int unsigned(byte[] data, int offset) {
        return ByteBuffer.wrap(data, offset, 4).getInt();
    }

    /** The chunk controlling the animation is before the first image data. */
    private static boolean isAnimatedPng(PhotoData data) {
        long offset = PNG_SIGNATURE.length;
        for (int i = 0; i < 100; i++) {
            byte[] chunk = data.read(offset, 8);
            if (chunk.length < 8 || text(chunk, 4).equals("IDAT"))
                return false;
            if (text(chunk, 4).equals("acTL"))
                return true;
            offset += 12 + Integer.toUnsignedLong(unsigned(chunk, 0));
        }
        return false;
    }

    private static boolean isAnimatedWebp(byte[] header) {
        return header.length > 20 && text(header, 12).equals("VP8X") && (header[20] & 0x02) != 0;
    }

    private static PhotoFormat isoFormat(PhotoData data) {
        int size = unsigned(data.read(0, 4), 0);
        if (size < 16 || size > MAX_BRANDS_BYTES)
            return null;
        byte[] box = data.read(0, size);
        var brands = new ArrayList<String>();
        brands.add(text(box, 8));
        // after the minor version
        for (int offset = 16; offset + 4 <= box.length; offset += 4)
            brands.add(text(box, offset));
        String major = brands.get(0);
        // image sequences are animations
        if (major.equals("avis") || major.equals("hevc") || major.equals("hevx") || major.equals("msf1"))
            return null;
        if (major.equals("avif") || major.equals("mif1") && brands.contains("avif"))
            return PhotoFormat.AVIF;
        if (List.of("heic", "heix", "heim", "heis").contains(major)
                || major.equals("mif1") && (brands.contains("heic") || brands.contains("heix")))
            return PhotoFormat.HEIC;
        return MP4_BRANDS.contains(major) && hasSupportedVideo(data) ? PhotoFormat.MP4 : null;
    }

    // ------------------------------------------------------------------
    // MP4
    // ------------------------------------------------------------------

    private record Box(String type, long start, long end) {
    }

    /** The boxes within a range of the file. Ends at the first damaged one. */
    private static List<Box> boxes(PhotoData data, long start, long end) {
        var result = new ArrayList<Box>();
        while (start + 8 <= end && result.size() < MAX_BOXES) {
            byte[] header = data.read(start, 16);
            if (header.length < 8)
                break;
            long size = Integer.toUnsignedLong(unsigned(header, 0));
            int headerSize = 8;
            if (size == 1 && header.length == 16) {
                size = ByteBuffer.wrap(header, 8, 8).getLong();
                headerSize = 16;
            } else if (size == 0)
                size = end - start;
            if (size < headerSize || size > end - start)
                break;
            result.add(new Box(text(header, 4), start + headerSize, start + size));
            start += size;
        }
        return result;
    }

    private static List<Box> find(PhotoData data, List<Box> parents, String type) {
        return parents.stream().flatMap(parent -> boxes(data, parent.start, parent.end).stream())
                .filter(box -> box.type.equals(type)).toList();
    }

    private static boolean hasSupportedVideo(PhotoData data) {
        var tracks = find(data, find(data, List.of(new Box("", 0, data.size())), "moov"), "trak");
        boolean found = false;
        for (var track : tracks) {
            var media = find(data, List.of(track), "mdia");
            // version, flags and a reserved value are before the type
            if (find(data, media, "hdlr").stream().noneMatch(box -> textAt(data, box.start + 8).equals("vide")))
                continue;
            var descriptions = find(data, find(data, find(data, media, "minf"), "stbl"), "stsd");
            for (var description : descriptions) {
                // the entries are after the version, the flags and their number
                for (var entry : boxes(data, description.start + 8, description.end)) {
                    if (!VIDEO_CODECS.contains(entry.type))
                        return false;
                    found = true;
                }
            }
        }
        return found;
    }

    private static String textAt(PhotoData data, long offset) {
        byte[] value = data.read(offset, 4);
        return value.length < 4 ? "" : text(value, 0);
    }
}
