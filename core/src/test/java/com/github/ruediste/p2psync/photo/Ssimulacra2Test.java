package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class Ssimulacra2Test {
    private static final int WIDTH = 256;
    private static final int HEIGHT = 192;

    interface Pixel {
        int color(int x, int y);
    }

    static PixelImage image(int width, int height, Pixel pixel) {
        var image = new PixelImage(width, height);
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++)
                image.pixels()[y * width + x] = 0xff000000 | pixel.color(x, y);
        return image;
    }

    /** Smooth gradients in red and green, and a pattern of squares in blue. */
    static PixelImage original(int width, int height) {
        return image(width, height,
                (x, y) -> x * 255 / width << 16 | y * 255 / height << 8 | ((x / 8 + y / 8) % 2 == 0 ? 40 : 200));
    }

    private static int limit(int value) {
        return Math.max(0, Math.min(255, value));
    }

    /**
     * Compares the scores with those of the formula calculated with double precision,
     * by exact.py in spikes/photo-reduction, for noise, steps instead of gradients,
     * and a lower resolution. The images are created the same way there.
     */
    @Test
    void scoresAreThoseOfTheReference() {
        var original = original(WIDTH, HEIGHT);
        var noise = image(WIDTH, HEIGHT, (x, y) -> {
            int pixel = original.pixels()[y * WIDTH + x], change = (x * 7 + y * 13) % 5 - 2;
            return limit((pixel >> 16 & 0xff) + change) << 16 | limit((pixel >> 8 & 0xff) + change) << 8
                    | limit((pixel & 0xff) + change);
        });
        var steps = image(WIDTH, HEIGHT, (x, y) -> (original.pixels()[y * WIDTH + x] & 0xf0f0f0) + 0x080808);
        var lowResolution = image(WIDTH, HEIGHT, (x, y) -> original.pixels()[y / 2 * 2 * WIDTH + x / 2 * 2]);

        var metric = new Ssimulacra2(WIDTH, HEIGHT);
        assertEquals(94.110, metric.score(original, noise), 0.1);
        assertEquals(51.674, metric.score(original, steps), 0.1);
        assertEquals(95.945, metric.score(original, lowResolution), 0.1);
    }

    /** An image has the best possible score when compared with itself, also when the buffers are used again. */
    @Test
    void identicalImagesHaveScore100() {
        var original = original(WIDTH, HEIGHT);
        var metric = new Ssimulacra2(WIDTH, HEIGHT);
        metric.score(original, image(WIDTH, HEIGHT, (x, y) -> 0));
        assertEquals(100, metric.score(original, original), 0.001);
    }

    /** More noise results in a lower score: compares three amounts of noise. */
    @Test
    void scoreDecreasesWithTheDifference() {
        var original = original(WIDTH, HEIGHT);
        var metric = new Ssimulacra2(WIDTH, HEIGHT);
        double previous = 100;
        for (int amount : new int[] { 2, 8, 32 }) {
            double score = metric.score(original,
                    image(WIDTH, HEIGHT, (x, y) -> original.pixels()[y * WIDTH + x] & 0xffff00
                            | limit((original.pixels()[y * WIDTH + x] & 0xff) + ((x * 31 + y * 17) % 3 - 1) * amount)));
            assertTrue(score < previous, score + " is not less than " + previous);
            previous = score;
        }
    }

    /** Images of another size than expected are rejected, instead of comparing a part of them. */
    @Test
    void otherSizeIsRejected() {
        var metric = new Ssimulacra2(WIDTH, HEIGHT);
        assertThrows(IllegalArgumentException.class, () -> metric.score(original(WIDTH, HEIGHT), original(HEIGHT, WIDTH)));
    }

    /** The approximation of the cube root is as exact as a float in the range used: compares it with Math.cbrt. */
    @Test
    void cubeRootIsExact() {
        for (double value = 0.0037; value < 1.01; value *= 1.01)
            assertEquals(1, Ssimulacra2.cubeRoot((float) value) / Math.cbrt((float) value), 3e-7);
    }
}
