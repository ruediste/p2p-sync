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
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.photo.JpegReduction.Outcome;
import com.github.ruediste.p2psync.photo.PhotoReducer.Observer;
import com.github.ruediste.p2psync.photo.PhotoReducerTest.MemoryImage;
import com.github.ruediste.p2psync.photo.PhotoReducerTest.RoundingCodec;
import com.github.ruediste.p2psync.proto.Photo.PhotoSettingsProto;

/** Uses files with valid headers, whose pixels are supplied by the test. */
class JpegReductionTest {
    static final int WIDTH = 700;
    static final int HEIGHT = 520;
    private static final PhotoImage PHOTO = new MemoryImage(Ssimulacra2Test.original(WIDTH, HEIGHT));

    static final class TestPlatform implements JpegReduction.Platform {
        long maxPixels = Long.MAX_VALUE;
        int decoded;
        /** Which photo cannot be decoded, as there is not enough memory. 0 for none. */
        int failing;
        JpegMetadata written;

        @Override
        public long maxPixels(boolean isDecoded) {
            return maxPixels;
        }

        @Override
        public PhotoImage decode(byte[] jpeg) throws IOException {
            decoded++;
            if (decoded == failing)
                throw new OutOfMemoryError("test");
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

    static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    static byte[] segment(int marker, byte[] data) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(new byte[] { (byte) 0xff, (byte) marker, (byte) (data.length + 2 >> 8), (byte) (data.length + 2) });
        out.writeBytes(data);
        return out.toByteArray();
    }

    private static byte[] frame(int components) {
        return segment(0xc2, new byte[] { 8, (byte) (HEIGHT >> 8), (byte) HEIGHT, (byte) (WIDTH >> 8), (byte) WIDTH,
                (byte) components });
    }

    static byte[] file(int size, int components, byte[] metadata, String appended) {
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
        return JpegReduction.reduce(PhotoData.of(file), PhotoQuality.NO_VISIBLE_DIFFERENCE, platform, Observer.NONE);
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
        assertNull(JpegReduction.reduce(PhotoData.of(file(1_000_000, 3, none, "")), PhotoQuality.BEST, new TestPlatform(), Observer.NONE));
        assertEquals(0, platform.decoded);
    }

    /**
     * The reasons shown when comparing photos. Each file has one property which prevents
     * reducing it.
     */
    @Test
    void reasonIsReported() {
        var platform = new TestPlatform();
        var none = new byte[0];
        byte[] marked = JpegMetadata.read(file(1_000_000, 3, none, "")).orElseThrow()
                .markReduced(PhotoQuality.NO_VISIBLE_DIFFERENCE).addTo(file(1_000_000, 3, none, ""));
        assertEquals(Outcome.REDUCED, outcome(platform, file(1_000_000, 3, none, "")));
        assertEquals(Outcome.ALREADY_REDUCED, outcome(platform, marked));
        assertEquals(Outcome.NEVER_REDUCED, outcome(platform, file(1_000_000, 3, none, "MotionPhoto_Data")));
        assertEquals(Outcome.NEVER_REDUCED, outcome(platform, file(1_000_000, 3, segment(0xe1, ascii("HDRGainMap")), "")));
        assertEquals(Outcome.NOT_ENOUGH_SAVED, outcome(platform, file(WIDTH * HEIGHT / 8 - 100, 3, none, "")));
        platform.maxPixels = 1;
        assertEquals(Outcome.TOO_LARGE, outcome(platform, file(1_000_000, 3, none, "")));
    }

    private static Outcome outcome(TestPlatform platform, byte[] file) {
        try (var reduction = new JpegReduction(PhotoData.of(file), platform)) {
            return reduction.reduce(PhotoQuality.NO_VISIBLE_DIFFERENCE, Observer.NONE).outcome();
        }
    }

    /** Reducing a photo with several targets decodes it only once. */
    @Test
    void photoIsDecodedOnce() {
        var platform = new TestPlatform();
        try (var reduction = new JpegReduction(PhotoData.of(file(1_000_000, 3, new byte[0], "")), platform)) {
            var high = reduction.reduce(PhotoQuality.NO_VISIBLE_DIFFERENCE, Observer.NONE);
            var low = reduction.reduce(PhotoQuality.UNLESS_ENLARGED, Observer.NONE);
            assertTrue(low.data().length < high.data().length);
            assertNotNull(low.worst());
        }
        assertEquals(1, platform.decoded);
    }

    /** Only targets in the valid range are accepted from the user, and they are distinguished from the offered ones. */
    @Test
    void ownTarget() {
        assertEquals(new PhotoQuality(80), PhotoQuality.parseTarget(" 80 ").orElseThrow());
        assertEquals(50, PhotoQuality.parseTarget("50").orElseThrow().targetScore());
        assertEquals(95, PhotoQuality.parseTarget("95").orElseThrow().targetScore());
        for (String invalid : List.of("", "0", "49", "96", "80.5", "high"))
            assertTrue(PhotoQuality.parseTarget(invalid).isEmpty(), invalid);
        assertTrue(new PhotoQuality(80).isOwnTarget());
        assertTrue(PhotoQuality.CHOICES.stream().noneMatch(PhotoQuality::isOwnTarget));
    }

    /** Adding a photo must not fail because it cannot be reduced, for example without enough memory. */
    @Test
    void failuresKeepTheOriginal() {
        assertNull(JpegReduction.reduce(PhotoData.of(file(1_000_000, 3, new byte[0], "")), PhotoQuality.NO_VISIBLE_DIFFERENCE,
                new JpegReduction.Platform() {
                    @Override
                    public long maxPixels(boolean isDecoded) {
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
                }, Observer.NONE));
    }

    /**
     * Cancels as soon as the search has started. Verifies that this is reported, instead of a photo which has to
     * remain as it is, and that the photo can be reduced afterwards.
     */
    @Test
    void cancelled() {
        var cancelled = new AtomicBoolean();
        var observer = new Observer() {
            @Override
            public void progress(double part) {
                cancelled.set(true);
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };
        try (var reduction = new JpegReduction(PhotoData.of(file(1_000_000, 3, new byte[0], "")), new TestPlatform())) {
            assertThrows(CancellationException.class, () -> reduction.reduce(PhotoQuality.NO_VISIBLE_DIFFERENCE, observer));
            assertEquals(Outcome.REDUCED, reduction.reduce(PhotoQuality.NO_VISIBLE_DIFFERENCE, Observer.NONE).outcome());
        }
    }

    /**
     * Reduces a photo while another one is being reduced. Verifies that the second one is only decoded after the first
     * one is completed, as both would need too much memory, and that waiting for it can be cancelled.
     */
    @Test
    void onlyOneAtATime() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var thread = new Thread(() -> JpegReduction.reduce(PhotoData.of(file(1_000_000, 3, new byte[0], "")),
                PhotoQuality.NO_VISIBLE_DIFFERENCE, new TestPlatform(), new Observer() {
                    @Override
                    public boolean isCancelled() {
                        started.countDown();
                        try {
                            return release.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            return true;
                        }
                    }
                }));
        thread.start();
        assertTrue(started.await(30, TimeUnit.SECONDS));
        var platform = new TestPlatform();
        assertThrows(CancellationException.class, () -> JpegReduction.reduce(
                PhotoData.of(file(1_000_000, 3, new byte[0], "")), PhotoQuality.NO_VISIBLE_DIFFERENCE, platform, new Observer() {
                    @Override
                    public boolean isCancelled() {
                        return true;
                    }
                }));
        assertEquals(0, platform.decoded);
        release.countDown();
        thread.join(30_000);
        assertNotNull(reduce(platform, file(1_000_000, 3, new byte[0], "")));
    }

    /** Any score in the valid range can be stored, also if it is not offered to the user. */
    @Test
    void qualityIsStoredAsScore() {
        for (var quality : List.of(PhotoQuality.BEST, PhotoQuality.NO_VISIBLE_DIFFERENCE, new PhotoQuality(75)))
            assertEquals(quality, PhotoQuality.fromProto(quality.toProto()));
        assertEquals(PhotoQuality.BEST, PhotoQuality.fromProto(null));
        assertFalse(PhotoQuality.BEST.isReduced());
        assertThrows(IllegalArgumentException.class,
                () -> PhotoQuality.fromProto(PhotoSettingsProto.newBuilder().setTargetScore(10).build()));
    }
}
