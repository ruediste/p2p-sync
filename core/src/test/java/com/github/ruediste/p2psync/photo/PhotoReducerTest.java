package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.github.ruediste.p2psync.photo.PhotoReducer.Outcome;
import com.github.ruediste.p2psync.photo.PhotoReducer.Parameters;
import com.github.ruediste.p2psync.photo.PhotoTiles.RankedTile;

class PhotoReducerTest {
    private static final Parameters PARAMETERS = new Parameters(85, 4, 0.2, 2);

    record MemoryImage(PixelImage image) implements PhotoImage {
        @Override
        public int width() {
            return image.width();
        }

        @Override
        public int height() {
            return image.height();
        }

        @Override
        public PixelImage read(PhotoTile tile) {
            return image.cut(tile);
        }

        @Override
        public void close() {
        }
    }

    /**
     * Rounds the colors, with smaller steps for a higher quality. The size of the
     * result is proportional to the quality.
     */
    static class RoundingCodec implements PhotoCodec {
        final int highest;

        RoundingCodec(int highest) {
            this.highest = highest;
        }

        private static final int BYTES_PER_QUALITY = 100;
        private final ArrayList<PixelImage> encoded = new ArrayList<>();

        @Override
        public String name() {
            return "rounding";
        }

        @Override
        public int lowestQuality() {
            return 1;
        }

        @Override
        public int highestQuality() {
            return highest;
        }

        @Override
        public int typicalQuality() {
            return 20;
        }

        @Override
        public byte[] encode(PhotoImage image, int quality, JpegMetadata metadata) {
            int step = 41 - quality;
            var pixels = ((MemoryImage) image).image;
            encoded.add(Ssimulacra2Test.image(pixels.width(), pixels.height(), (x, y) -> {
                int pixel = pixels.pixels()[y * pixels.width() + x];
                return (pixel >> 16 & 0xff) / step * step << 16 | (pixel >> 8 & 0xff) / step * step << 8 | (pixel & 0xff) / step * step;
            }));
            return ByteBuffer.allocate(quality * BYTES_PER_QUALITY).putInt(encoded.size() - 1).array();
        }

        @Override
        public PhotoImage decode(byte[] data, PhotoImage source) {
            return new MemoryImage(encoded.get(ByteBuffer.wrap(data).getInt()));
        }

        @Override
        public PhotoImage create(PixelImage image) {
            return new MemoryImage(image);
        }
    }

    private static final PhotoImage PHOTO = new MemoryImage(Ssimulacra2Test.original(1100, 700));

    /**
     * A phone with a heap of 256 MB needs a large part of it for other things, so fewer threads are used. The memory of
     * a computer suffices for all processors, and there is always one.
     */
    @Test
    void threadsDependOnTheMemory() {
        assertEquals(3, Parameters.threads(8, 256L << 20));
        assertEquals(8, Parameters.threads(8, 512L << 20));
        assertEquals(1, Parameters.threads(8, 64L << 20));
    }

    /** The progress never decreases, and is complete at the end. The steps are small enough to see that it continues. */
    @Test
    void progressIsReported() throws Exception {
        var progress = new ArrayList<Double>();
        new PhotoReducer(PARAMETERS, new PhotoReducer.Observer() {
            @Override
            public void progress(double part) {
                progress.add(part);
            }
        }).reduce(PHOTO, null, 1_000_000, new RoundingCodec(40));
        for (int i = 1; i < progress.size(); i++)
            assertTrue(progress.get(i - 1) < progress.get(i));
        assertEquals(1, progress.get(progress.size() - 1));
        assertTrue(progress.size() >= 5);
    }

    /**
     * Comparing a tile fails while another thread still reads from the image. Verifies that it is only closed after
     * that, as the memory of a bitmap of Android is released then.
     */
    @Test
    void imagesAreClosedAfterAllThreadsHaveEnded() {
        var reading = new AtomicInteger();
        var closedTooEarly = new AtomicInteger();
        var codec = new RoundingCodec(40) {
            @Override
            public PhotoImage decode(byte[] data, PhotoImage source) {
                var image = super.decode(data, source);
                var calls = new AtomicInteger();
                return new PhotoImage() {
                    @Override
                    public int width() {
                        return image.width();
                    }

                    @Override
                    public int height() {
                        return image.height();
                    }

                    @Override
                    public PixelImage read(PhotoTile tile) {
                        if (calls.getAndIncrement() == 1)
                            throw new OutOfMemoryError("test");
                        reading.incrementAndGet();
                        try {
                            long end = System.nanoTime() + 100_000_000;
                            while (System.nanoTime() < end)
                                Thread.onSpinWait();
                            return image.read(tile);
                        } finally {
                            reading.decrementAndGet();
                        }
                    }

                    @Override
                    public void close() {
                        closedTooEarly.addAndGet(reading.get());
                    }
                };
            }
        };
        assertThrows(OutOfMemoryError.class,
                () -> new PhotoReducer(new Parameters(85, 4, 0.2, 2)).reduce(PHOTO, null, 1_000_000, codec));
        assertEquals(0, closedTooEarly.get());
    }

    /**
     * The result reaches the target in all tiles, which is checked by calculating the scores again. Also verifies that
     * the tile reported as the worst one has the lowest of these scores.
     */
    @Test
    void resultReachesTheTarget() throws Exception {
        var codec = new RoundingCodec(40);
        var result = new PhotoReducer(PARAMETERS).reduce(PHOTO, null, 1_000_000, codec);
        assertEquals(Outcome.REDUCED, result.outcome());
        assertEquals(result.size(), result.data().length);
        var metric = new Ssimulacra2(512, 512);
        var reduced = codec.decode(result.data(), PHOTO);
        double worst = PhotoTiles.all(1100, 700).stream().mapToDouble(tile -> metric.score(PHOTO.read(tile), reduced.read(tile)))
                .min().getAsDouble();
        assertEquals(worst, result.score(), 1e-9);
        assertEquals(worst, metric.score(PHOTO.read(result.worst()), reduced.read(result.worst())), 1e-9);
        assertTrue(worst >= 85, "score " + worst);
    }

    /** The original is kept if less than 20% would be saved: uses an original which is only 10% larger. */
    @Test
    void originalIsKeptIfNotEnoughIsSaved() throws Exception {
        var reducer = new PhotoReducer(PARAMETERS);
        long size = reducer.reduce(PHOTO, null, 1_000_000, new RoundingCodec(40)).size();
        var result = reducer.reduce(PHOTO, null, size * 11 / 10, new RoundingCodec(40));
        assertEquals(Outcome.NOT_WORTH_IT, result.outcome());
        assertNull(result.data());
        assertNotNull(reducer.reduce(PHOTO, null, size * 13 / 10, new RoundingCodec(40)).data());
    }

    /**
     * A photo which cannot get small enough is noticed after the first quality missing the target: counts the images
     * encoded, one with some of the tiles and one with the whole photo.
     */
    @Test
    void searchStopsIfNotWorthIt() throws Exception {
        var codec = new RoundingCodec(40);
        var result = new PhotoReducer(PARAMETERS).reduce(PHOTO, null, 1000, codec);
        assertEquals(Outcome.NOT_WORTH_IT, result.outcome());
        assertEquals(1, result.searchSteps());
        assertEquals(2, codec.encoded.size());
    }

    /**
     * The search continues with the worst tiles only, and still finds the lowest quality for which all tiles reach the
     * target. This is checked by calculating the scores of the whole photo for the result and the quality below.
     */
    @Test
    void searchWithTheWorstTilesFindsTheLowestQuality() throws Exception {
        PhotoImage photo = new MemoryImage(Ssimulacra2Test.original(2100, 2100));
        var codec = new RoundingCodec(40);
        var result = new PhotoReducer(new Parameters(85, 16, 0.2, 2)).reduce(photo, null, 1_000_000, codec);
        assertEquals(Outcome.REDUCED, result.outcome());
        var metric = new Ssimulacra2(512, 512);
        for (int quality : new int[] { result.quality(), result.quality() - 1 }) {
            var reduced = codec.decode(codec.encode(photo, quality, null), photo);
            double worst = PhotoTiles.all(2100, 2100).stream()
                    .mapToDouble(tile -> metric.score(photo.read(tile), reduced.read(tile))).min().getAsDouble();
            assertEquals(quality == result.quality(), worst >= 85, "score " + worst + " for quality " + quality);
        }
    }

    /** The original is kept if even the highest quality is not good enough. */
    @Test
    void originalIsKeptIfTheTargetIsNotReached() throws Exception {
        var result = new PhotoReducer(PARAMETERS).reduce(PHOTO, null, 1_000_000, new RoundingCodec(20));
        assertEquals(Outcome.TARGET_NOT_REACHED, result.outcome());
        assertNull(result.data());
    }

    /**
     * The search finds the same quality as trying all of them, using fewer steps than
     * a binary search on average. Uses scores with a different slope below and above
     * each possible result, including one which cannot be reached.
     */
    @Test
    void searchFindsTheLowestQuality() {
        int steps = 0;
        for (int expected = 50; expected <= 99; expected++) {
            int threshold = expected;
            var tried = new ArrayList<Integer>();
            int quality = PhotoReducer.lowestQuality(50, 98, 90, 85, q -> {
                assertTrue(q >= 50 && q <= 98 && !tried.contains(q), "quality " + q + " after " + tried);
                tried.add(q);
                return q >= threshold ? 85 + (q - threshold) * 1.1 : 84.9 - (threshold - q) * 0.8;
            });
            assertEquals(Math.min(98, expected), quality);
            steps += tried.size();
        }
        assertTrue(steps / 50.0 < 5, "average number of steps: " + steps / 50.0);
    }

    /** The tiles cover all pixels, also if the size is not a multiple of the tiles. Marks the pixels of each tile. */
    @Test
    void tilesCoverThePhoto() {
        int width = 1100, height = 700;
        var covered = new boolean[width * height];
        for (var tile : PhotoTiles.all(width, height)) {
            assertEquals(512, tile.width());
            assertEquals(512, tile.height());
            for (int y = tile.y(); y < tile.y() + tile.height(); y++)
                for (int x = tile.x(); x < tile.x() + tile.width(); x++)
                    covered[y * width + x] = true;
        }
        assertTrue(IntStream.range(0, covered.length).allMatch(i -> covered[i]));
    }

    /** The smoothest and the most detailed tiles are always used. The x coordinate is the rank of the tile here. */
    @Test
    void selectionContainsTheExtremes() {
        var tiles = IntStream.range(0, 100).mapToObj(i -> new RankedTile(new PhotoTile(i, 0, 512, 512), i)).toList();
        var selected = PhotoTiles.select(tiles, 16).stream().map(PhotoTile::x).toList();
        assertEquals(16, selected.stream().distinct().count());
        assertTrue(selected.containsAll(java.util.List.of(0, 1, 2, 3, 96, 97, 98, 99)), selected.toString());
    }
}
