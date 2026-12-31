package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

/** Tests recognizing the format of files by their content. */
class PhotoFormatsTest {
    private static byte[] concat(byte[]... parts) {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts)
            out.writeBytes(part);
        return out.toByteArray();
    }

    private static byte[] text(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] box(String type, byte[]... content) {
        byte[] data = concat(content);
        return concat(ByteBuffer.allocate(4).putInt(8 + data.length).array(), text(type), data);
    }

    private static byte[] ftyp(String... brands) {
        byte[] others = text(String.join("", Arrays.copyOfRange(brands, 1, brands.length)));
        return box("ftyp", text(brands[0]), new byte[4], others);
    }

    private static byte[] track(String handler, String codec) {
        return box("trak", box("tkhd", new byte[84]), box("mdia", box("hdlr", new byte[8], text(handler), new byte[12]),
                box("minf", box("stbl", box("stsd", new byte[8], box(codec, new byte[70]))))));
    }

    private static byte[] mp4(String brand, byte[]... tracks) {
        return concat(ftyp(brand, "isom"), box("mdat", new byte[1000]), box("moov", box("mvhd", new byte[100]),
                concat(tracks)));
    }

    private static PhotoFormat detect(byte[] data) {
        return PhotoFormats.detect(PhotoData.of(data));
    }

    /**
     * Builds the beginning of a file of each format and verifies that it is recognized,
     * and that animated images and other formats are not.
     */
    @Test
    void images() {
        assertEquals(PhotoFormat.JPEG, detect(TestPhotos.photo(1)));
        byte[] signature = { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' };
        byte[] header = concat(new byte[] { 0, 0, 0, 13 }, text("IHDR"), new byte[17]);
        byte[] image = concat(new byte[] { 0, 0, 0, 5 }, text("IDAT"), new byte[9]);
        assertEquals(PhotoFormat.PNG, detect(concat(signature, header, image)));
        assertNull(detect(concat(signature, header, new byte[] { 0, 0, 0, 8 }, text("acTL"), new byte[12], image)));
        assertEquals(PhotoFormat.WEBP, detect(concat(text("RIFF"), new byte[4], text("WEBPVP8 "), new byte[20])));
        assertNull(detect(concat(text("RIFF"), new byte[4], text("WEBPVP8X"), new byte[4], new byte[] { 0x02 },
                new byte[20])));
        assertEquals(PhotoFormat.HEIC, detect(ftyp("heic", "mif1", "heic")));
        assertEquals(PhotoFormat.HEIC, detect(ftyp("mif1", "mif1", "heic")));
        assertEquals(PhotoFormat.AVIF, detect(ftyp("avif", "mif1", "miaf")));
        assertNull(detect(ftyp("avis", "avif", "mif1")));
        assertNull(detect(text("GIF89a and some more data to be long enough")));
        assertNull(detect(new byte[0]));
    }

    /**
     * Verifies that MP4 files are accepted if the video has a supported codec, regardless
     * of the sound, and that damaged files and those without a video are not.
     */
    @Test
    void videos() {
        for (String codec : new String[] { "avc1", "hvc1", "hev1", "vp09", "av01" })
            assertEquals(PhotoFormat.MP4, detect(mp4("isom", track("soun", "mp4a"), track("vide", codec))), codec);
        assertNull(detect(mp4("isom", track("vide", "mp4v"))));
        assertNull(detect(mp4("qt  ", track("vide", "avc1"))));
        assertNull(detect(mp4("isom", track("soun", "mp4a"))));
        byte[] valid = mp4("isom", track("vide", "avc1"));
        assertNull(detect(Arrays.copyOf(valid, valid.length - 50)));
    }

    /** Verifies the check of a preview received from another device. */
    @Test
    void jpegSize() {
        assertTrue(PhotoFormats.isJpegWithin(TestPhotos.jpeg(2048, 1000, 100, 1), 2048));
        assertFalse(PhotoFormats.isJpegWithin(TestPhotos.jpeg(1000, 2049, 100, 1), 2048));
        assertFalse(PhotoFormats.isJpegWithin(Arrays.copyOf(TestPhotos.photo(1), 8), 5000));
        assertFalse(PhotoFormats.isJpegWithin(new byte[100], 2048));
    }
}
