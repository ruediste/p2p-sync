package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;

/** Tests reading photos and creating previews on the computer. */
class ImageIoPhotoSourceTest {
    private final ImageIoPhotoSource source = new ImageIoPhotoSource();

    private BufferedImage preview(PhotoFormat format, byte[] data, int maxPixels) throws Exception {
        byte[] preview = source.createPreview(format, PhotoData.of(data), maxPixels);
        assertTrue(PhotoFormats.isJpegWithin(preview, maxPixels));
        return ImageIO.read(new ByteArrayInputStream(preview));
    }

    private static boolean isRed(BufferedImage image, double x, double y) {
        var color = new Color(image.getRGB((int) (x * image.getWidth()), (int) (y * image.getHeight())));
        return color.getRed() > 150 && color.getBlue() < 100;
    }

    /**
     * Creates previews of an image with a red stripe on the left side, for all orientations.
     * Verifies that the stripe is on the side defined by Exif, and the size.
     */
    @Test
    void orientationIsApplied() throws Exception {
        byte[] jpeg = TestImages.encode(TestImages.image(1200, 600, Color.RED, Color.BLUE), "jpeg");
        // where the left side of the stored image is shown
        String[] sides = { "left", "right", "right", "left", "top", "top", "bottom", "bottom" };
        for (int orientation = 1; orientation <= 8; orientation++) {
            byte[] file = TestImages.withExif(jpeg, orientation, "2026:05:01 12:00:00", "+02:00");
            assertEquals(PhotoFormat.JPEG, PhotoFormats.detect(PhotoData.of(file)));
            var preview = preview(PhotoFormat.JPEG, file, 320);
            boolean transposed = orientation >= 5;
            assertEquals(transposed ? 160 : 320, preview.getWidth());
            assertEquals(transposed ? 320 : 160, preview.getHeight());
            String side = sides[orientation - 1];
            assertEquals(side.equals("left"), isRed(preview, 0.1, 0.5), "" + orientation);
            assertEquals(side.equals("right"), isRed(preview, 0.9, 0.5), "" + orientation);
            assertEquals(side.equals("top"), isRed(preview, 0.5, 0.1), "" + orientation);
            assertEquals(side.equals("bottom"), isRed(preview, 0.5, 0.9), "" + orientation);
            var metadata = source.readMetadata(PhotoFormat.JPEG, PhotoData.of(file));
            assertEquals(new PhotoSource.Metadata(transposed ? 600 : 1200, transposed ? 1200 : 600,
                    Instant.parse("2026-05-01T10:00:00Z").toEpochMilli(), 120, 0), metadata);
        }
    }

    /** Verifies that small images are not enlarged, and transparent parts are white. */
    @Test
    void transparentPng() throws Exception {
        byte[] png = TestImages.encode(new BufferedImage(100, 50, BufferedImage.TYPE_INT_ARGB), "png");
        var preview = preview(PhotoFormat.PNG, png, 320);
        assertEquals(100, preview.getWidth());
        assertEquals(Color.WHITE.getRGB(), preview.getRGB(50, 25));
    }

    /**
     * Damages a file at various places. Verifies that nothing but the expected exception is
     * thrown.
     */
    @Test
    void damagedFiles() throws IOException {
        byte[] jpeg = TestImages.withExif(
                TestImages.encode(TestImages.image(400, 300, Color.RED, Color.BLUE), "jpeg"), 6,
                "2026:05:01 12:00:00", "+02:00");
        assertThrows(UnreadablePhotoException.class,
                () -> source.createPreview(PhotoFormat.JPEG, PhotoData.of(Arrays.copyOf(jpeg, 220)), 320));
        for (int i = 2; i < 500; i++) {
            byte[] damaged = jpeg.clone();
            damaged[i] ^= (byte) 0xFF;
            try {
                source.readMetadata(PhotoFormat.JPEG, PhotoData.of(damaged));
                source.createPreview(PhotoFormat.JPEG, PhotoData.of(damaged), 320);
            } catch (UnreadablePhotoException e) {
                // expected
            }
        }
    }
}
