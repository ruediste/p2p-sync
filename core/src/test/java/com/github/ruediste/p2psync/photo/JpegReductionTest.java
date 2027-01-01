package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.photo.PhotoReducerTest.MemoryImage;
import com.github.ruediste.p2psync.photo.PhotoReducerTest.RoundingCodec;
import com.github.ruediste.p2psync.proto.Photo.PhotoSettingsProto;

/** Uses files with valid headers, whose pixels are supplied by the test. */
class JpegReductionTest {
    private static final int WIDTH = 700;
    private static final int HEIGHT = 520;
    private static final PhotoImage PHOTO = new MemoryImage(Ssimulacra2Test.original(WIDTH, HEIGHT));

    private static final class TestPlatform implements JpegReduction.Platform {
        long maxPixels = Long.MAX_VALUE;
        int decoded;
        JpegMetadata written;

        @Override
        public long maxPixels() {
            return maxPixels;
        }

        @Override
        public PhotoImage decode(byte[] jpeg) throws IOException {
            decoded++;
            return PHOTO;
        }

        @Override
        public PhotoCodec codec() {
            return new RoundingCodec(40) {
                @Override
                public byte[] encode(PhotoImage image, int quality, JpegMetadata metadata) {
                    if (metadata != null)
                        written = metadata;
                    return super.encode(image, quality, metadata);
                }
            };
        }
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] segment(int marker, byte[] data) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] { (byte) 0xff, (byte) marker, (byte) (data.length + 2 >> 8), (byte) (data.length + 2) });
        out.writeBytes(data);
        return out.toByteArray();
    }

    private static byte[] frame(int components) {
        return segment(0xc2, new byte[] { 8, (byte) (HEIGHT >> 8), (byte) HEIGHT, (byte) (WIDTH >> 8), (byte) WIDTH,
                (byte) components });
    }

    private static byte[] file(int size, int components, byte[] metadata, String appended) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] { (byte) 0xff, (byte) 0xd8 });
        out.writeBytes(metadata);
        out.writeBytes(frame(components));
        out.writeBytes(segment(0xda, new byte[6]));
        out.writeBytes(new byte[Math.max(0, size - out.size() - 2)]);
        out.writeBytes(new byte[] { (byte) 0xff, (byte) 0xd9 });
        out.writeBytes(ascii(appended));
        return out.toByteArray();
    }

    private static byte[] reduce(TestPlatform platform, byte[] file) {
        return JpegReduction.reduce(PhotoData.of(file), PhotoQuality.SMALLER, platform);
    }

    /**
     * Reduces a photo and verifies that the result keeps the metadata and is marked, so
     * that it is not reduced again.
     */
    @Test
    void reducedPhotoIsMarked() {
        var platform = new TestPlatform();
        byte[] exif = segment(0xe1, ascii("Exif\0\0time"));
        assertNotNull(reduce(platform, file(1_000_000, 3, exif, "")));
        assertEquals("time", new String(platform.written.exif(), StandardCharsets.US_ASCII));
        assertTrue(platform.written.isReduced());

        platform.decoded = 0;
        byte[] reduced = platform.written.addTo(file(1_000_000, 3, new byte[0], ""));
        assertTrue(JpegMetadata.read(reduced).orElseThrow().isReduced());
        assertNull(reduce(platform, reduced));
        assertEquals(0, platform.decoded);
    }

    /**
     * Photos which would lose something, or which are too large or compressed well
     * already. Verifies that they remain unchanged and are not even decoded.
     */
    @Test
    void othersRemainUnchanged() {
        var platform = new TestPlatform();
        var none = new byte[0];
        for (byte[] file : List.of(file(1_000_000, 1, none, ""), file(1_000_000, 4, none, ""),
                file(1_000_000, 3, segment(0xe1, ascii("http://ns.adobe.com/xap/1.0/\0GCamera:MotionPhoto=\"1\"")), ""),
                file(1_000_000, 3, segment(0xe1, ascii("http://ns.adobe.com/xap/1.0/\0GPano:ProjectionType")), ""),
                file(1_000_000, 3, none, "MotionPhoto_Data"), file(1_000_000, 3, none, "\0\0\0\30ftypisom"),
                file(WIDTH * HEIGHT / 8 - 100, 3, none, ""), ascii("no photo")))
            assertNull(reduce(platform, file));
        platform.maxPixels = WIDTH * HEIGHT - 1;
        assertNull(reduce(platform, file(1_000_000, 3, none, "")));
        assertNull(JpegReduction.reduce(PhotoData.of(file(1_000_000, 3, none, "")), PhotoQuality.BEST, new TestPlatform()));
        assertEquals(0, platform.decoded);
    }

    /** Adding a photo must not fail because it cannot be reduced, for example without enough memory. */
    @Test
    void failuresKeepTheOriginal() {
        assertNull(JpegReduction.reduce(PhotoData.of(file(1_000_000, 3, new byte[0], "")), PhotoQuality.SMALLER,
                new JpegReduction.Platform() {
                    @Override
                    public long maxPixels() {
                        return Long.MAX_VALUE;
                    }

                    @Override
                    public PhotoImage decode(byte[] jpeg) {
                        throw new OutOfMemoryError("test");
                    }

                    @Override
                    public PhotoCodec codec() {
                        return new RoundingCodec(40);
                    }
                }));
    }

    /** Any score in the valid range can be stored, also if it is not offered to the user. */
    @Test
    void qualityIsStoredAsScore() {
        for (var quality : List.of(PhotoQuality.BEST, PhotoQuality.SMALLER, new PhotoQuality(75)))
            assertEquals(quality, PhotoQuality.fromProto(quality.toProto()));
        assertEquals(PhotoQuality.BEST, PhotoQuality.fromProto(null));
        assertFalse(PhotoQuality.BEST.isReduced());
        assertThrows(IllegalArgumentException.class,
                () -> PhotoQuality.fromProto(PhotoSettingsProto.newBuilder().setTargetScore(10).build()));
    }
}
