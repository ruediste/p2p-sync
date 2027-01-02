package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.photo.PhotoReducer.Outcome;
import com.github.ruediste.p2psync.photo.PhotoReducer.Parameters;

class PhotoCodecTest {
    private static final Path LIBRARY = Path.of("../spikes/photo-reduction/work/lib/libphotoencoders.so");
    @TempDir
    Path directory;

    private static final byte[] EXIF = "Exif\0\0II*\0\10\0\0\0\0\0time and location".getBytes(StandardCharsets.US_ASCII);

    /** A gradient with some noise, similar to a sky, as a JPEG file of high quality with EXIF data. */
    private static byte[] photo() throws Exception {
        var random = new Random(1);
        var image = new PixelImage(700, 520);
        for (int i = 0; i < image.pixels().length; i++) {
            int x = i % 700, y = i / 700, noise = random.nextInt(5);
            image.pixels()[i] = 0xff000000 | (60 + x / 10 + noise) << 16 | (90 + y / 8 + noise) << 8 | 180 + noise;
        }
        byte[] jpeg = new ImageIoJpegCodec().encode(DesktopPhoto.of(image), 100, null);
        var out = new ByteArrayOutputStream();
        out.write(jpeg, 0, 2);
        out.writeBytes(new byte[] { (byte) 0xff, (byte) 0xe1, 0, (byte) (EXIF.length + 2) });
        out.writeBytes(EXIF);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    /**
     * Reduces a photo and reads the resulting file again: it has to be smaller, contain
     * the EXIF data of the original, and reach the target when compared with it.
     */
    private static byte[] checkReduce(PhotoCodec codec) throws Exception {
        byte[] file = photo();
        var original = DesktopPhoto.read(file);
        var result = new PhotoReducer(new Parameters(85, 4, 0.2, 2)).reduce(original, JpegMetadata.read(file).orElseThrow(),
                file.length, codec);
        assertEquals(Outcome.REDUCED, result.outcome());
        assertTrue(result.data().length <= file.length * 0.8);
        var reduced = codec.decode(result.data(), original);
        var tile = new PhotoTile(100, 5, 512, 512);
        assertTrue(new Ssimulacra2(512, 512).score(original.read(tile), reduced.read(tile)) > 84);
        return result.data();
    }

    /** Uses the encoder of the JDK. */
    @Test
    void reduceWithImageIo() throws Exception {
        assertArrayEquals("II*\0\10\0\0\0\0\0time and location".getBytes(StandardCharsets.US_ASCII),
                JpegMetadata.read(checkReduce(new ImageIoJpegCodec())).orElseThrow().exif());
    }

    /** Verifies that the library which is part of the application can be loaded, and reaches the target. */
    @Test
    void reduceWithLibraryOfTheApplication() throws Exception {
        assumeTrue(MozJpegCodec.instance().isPresent(), "there is no library for this computer");
        assertArrayEquals("II*\0\10\0\0\0\0\0time and location".getBytes(StandardCharsets.US_ASCII),
                JpegMetadata.read(checkReduce(MozJpegCodec.instance().orElseThrow())).orElseThrow().exif());
    }

    /**
     * Reduces a photo as when adding it to a library. Verifies that the result is smaller and
     * can be read, that it is not reduced once more, and that the quality is respected.
     */
    @Test
    void sourceReducesOnlyOnce() throws Exception {
        assumeTrue(MozJpegCodec.instance().isPresent(), "there is no library for this computer");
        byte[] file = photo();
        try (var source = new DesktopPhotoSource(directory)) {
            byte[] reduced = source.reduce(PhotoData.of(file), PhotoQuality.NO_VISIBLE_DIFFERENCE, PhotoReducer.Observer.NONE);
            assertTrue(reduced.length <= file.length * 0.8);
            assertNull(source.reduce(PhotoData.of(reduced), PhotoQuality.NO_VISIBLE_DIFFERENCE, PhotoReducer.Observer.NONE));
            assertNull(source.reduce(PhotoData.of(file), PhotoQuality.BEST, PhotoReducer.Observer.NONE));
            assertEquals(700, source.readMetadata(PhotoFormat.JPEG, PhotoData.of(reduced)).width());
            // a lower target gives smaller files
            assertTrue(source.reduce(PhotoData.of(file), new PhotoQuality(75), PhotoReducer.Observer.NONE).length < reduced.length);
        }
    }

    /** Uses jpegli, mozjpeg and libaom. Skipped if the library was not built. */
    @Test
    void reduceWithNativeEncoders() throws Exception {
        assumeTrue(Files.exists(LIBRARY), "the native encoders are not built");
        for (var format : NativePhotoCodec.Format.values())
            for (boolean fullColor : new boolean[] { false, true }) {
                var result = checkReduce(new NativePhotoCodec(LIBRARY, format, fullColor, 1));
                if (format == NativePhotoCodec.Format.AVIF)
                    assertTrue(new String(result, StandardCharsets.ISO_8859_1).contains("time and location"));
                else
                    assertArrayEquals("II*\0\10\0\0\0\0\0time and location".getBytes(StandardCharsets.US_ASCII),
                            JpegMetadata.read(result).orElseThrow().exif());
            }
    }
}
