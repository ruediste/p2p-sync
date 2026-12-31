package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class JpegMetadataTest {
    private static final String EXIF = segment(0xe1, "Exif\0\0time and location");
    private static final String XMP = segment(0xe1, "http://ns.adobe.com/xap/1.0/\0<x/>");
    private static final String PROFILE = segment(0xe2, "ICC_PROFILE\0\1\1Display P3");
    private static final String JFIF = segment(0xe0, "JFIF\0");
    private static final String TABLES = segment(0xdb, "tables");
    private static final String SCAN = segment(0xda, "scan") + "compressed data\u00ff\u00d9";

    /** Files are strings with one character per byte here. */
    private static String segment(int marker, String data) {
        int length = data.length() + 2;
        return "\u00ff" + (char) marker + (char) (length >> 8) + (char) (length & 0xff) + data;
    }

    private static byte[] file(String... segments) {
        var out = new ByteArrayOutputStream();
        out.writeBytes("\u00ff\u00d8".getBytes(StandardCharsets.ISO_8859_1));
        for (var segment : segments)
            out.writeBytes(segment.getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    private static String text(byte[] file) {
        return new String(file, StandardCharsets.ISO_8859_1);
    }

    /** EXIF, XMP and the color profile are copied unchanged. The index of other pictures is not, as it would be wrong. */
    @Test
    void metadataIsCopied() {
        var original = file(EXIF, XMP, segment(0xe2, "MPF\0index"), PROFILE, TABLES, SCAN);
        var result = JpegMetadata.read(original).orElseThrow().addTo(file(JFIF, TABLES, SCAN));
        assertEquals(text(file(EXIF, XMP, PROFILE, TABLES, SCAN)), text(result));
    }

    /** Other formats store the data without the headers of JPEG. A color profile can be divided into several segments. */
    @Test
    void metadataForOtherFormats() {
        var metadata = JpegMetadata.read(file(EXIF, XMP, segment(0xe2, "ICC_PROFILE\0\1\2Display"),
                segment(0xe2, "ICC_PROFILE\0\2\2 P3"), TABLES, SCAN)).orElseThrow();
        assertEquals("time and location", text(metadata.exif()));
        assertEquals("<x/>", text(metadata.xmp()));
        assertEquals("Display P3", text(metadata.colorProfile()));
        assertNull(JpegMetadata.read(file(TABLES, SCAN)).orElseThrow().exif());
    }

    /** The color profile created by the encoder describes the pixels, so it is used instead of the original one. */
    @Test
    void colorProfileOfTheEncoderIsKept() {
        var profile = segment(0xe2, "ICC_PROFILE\0\1\1sRGB");
        var result = JpegMetadata.read(file(EXIF, PROFILE, TABLES, SCAN)).orElseThrow().addTo(file(profile, TABLES, SCAN));
        assertEquals(text(file(EXIF, profile, TABLES, SCAN)), text(result));
    }

    /** Detects gain maps declared in the photo itself, and those in another picture of the same file. */
    @Test
    void gainMapsAreDetected() {
        assertFalse(JpegMetadata.read(file(EXIF, XMP, SCAN)).orElseThrow().hasGainMap());
        assertTrue(JpegMetadata.read(file(EXIF, segment(0xe1, "xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\""), SCAN))
                .orElseThrow().hasGainMap());
        var picture = text(file(segment(0xe1, "urn:com:apple:photo:2020:aux:HDRGainMap"), SCAN));
        assertTrue(JpegMetadata.read(file(EXIF, segment(0xe2, "MPF\0index"), SCAN, picture)).orElseThrow().hasGainMap());
    }

    /**
     * Detects that the end of a photo is missing, also if it contains a complete preview: the end of the preview, here
     * as part of EXIF, is not taken for the one of the photo.
     */
    @Test
    void truncatedPhotosAreDetected() {
        var exif = segment(0xe1, "Exif\0\0preview\u00ff\u00d9");
        assertTrue(JpegMetadata.read(file(exif, SCAN)).orElseThrow().isComplete());
        assertFalse(JpegMetadata.read(file(exif, SCAN.substring(0, SCAN.length() - 2))).orElseThrow().isComplete());
    }

    /** Other and incomplete files are rejected, instead of losing metadata. */
    @Test
    void invalidFilesAreRejected() {
        assertTrue(JpegMetadata.read("PNG".getBytes(StandardCharsets.US_ASCII)).isEmpty());
        assertTrue(JpegMetadata.read(new byte[0]).isEmpty());
        assertTrue(JpegMetadata.read(file(EXIF.substring(0, 12))).isEmpty());
        var metadata = JpegMetadata.read(file(EXIF, SCAN)).orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> metadata.addTo(new byte[10]));
    }
}
