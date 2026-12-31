package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Tests the metric with calculated images. */
class PhotoSimilarityTest {
    static final int WIDTH = 201, HEIGHT = 150;

    /** A gradient with colored waves which get finer to the right. */
    static int[] image() {
        var result = new int[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++)
            for (int x = 0; x < WIDTH; x++) {
                int r = x + (y * x / 40 % 23), g = 40 + y + (x * x / 60 % 31), b = 200 - y + (x + y) % 9;
                result[y * WIDTH + x] = r << 16 | g << 8 | b;
            }
        return result;
    }

    /** Fewer levels per color, similar to a strong compression. */
    static int[] coarse(int[] pixels, int step) {
        var result = pixels.clone();
        for (int i = 0; i < result.length; i++)
            result[i] = coarse(pixels[i] >> 16, step) << 16 | coarse(pixels[i] >> 8, step) << 8
                    | coarse(pixels[i], step);
        return result;
    }

    private static int coarse(int value, int step) {
        return (value & 0xff) / step * step;
    }

    /**
     * Compares images whose sizes are not divisible by two on all scales. Verifies the scores
     * using those of the original implementation, after replacing its blur by an exact one.
     * Without this, it returns 94.11 and 57.77, because its recursive blur accumulates
     * rounding errors.
     */
    @Test
    void scoresAreThoseOfTheReference() {
        var similarity = new PhotoSimilarity(WIDTH * HEIGHT);
        var original = similarity.prepare(image(), WIDTH, HEIGHT);
        assertEquals(100, similarity.score(original, image()), 1e-6);
        assertEquals(94.3085, similarity.score(original, coarse(image(), 4)), 0.05);
        assertEquals(57.7867, similarity.score(original, coarse(image(), 16)), 0.05);
    }

    /** An image larger than the memory reserved is refused. */
    @Test
    void sizeIsLimited() {
        var similarity = new PhotoSimilarity(100);
        assertThrows(IllegalArgumentException.class, () -> similarity.prepare(new int[110], 11, 10));
    }
}
