package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntToDoubleFunction;

import com.github.ruediste.p2psync.photo.PhotoTiles.RankedTile;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * Makes photos smaller without a visible loss: searches the lowest quality for
 * which every part of the photo reaches a score of {@link Ssimulacra2}. The
 * values are explained in <code>spikes/photo-reduction/report.md</code>.
 *
 * <p>
 * Prototype, not used by the application yet.
 */
public final class PhotoReducer {
    /**
     * @param target        the score each tile has to reach
     * @param searchedTiles the number of tiles used for the search. The result is
     *                      verified with all of them
     * @param minimalSaving the part of the size of the original which has to be saved
     * @param threads       how many tiles are compared at the same time
     */
    public record Parameters(double target, int searchedTiles, double minimalSaving, int threads) {
        public static final Parameters DEFAULT = new Parameters(90, 16, 0.2, defaultThreads());

        /** One per core, but uses at most half of the memory for the metric. The heap of an app on Android is small. */
        public static int defaultThreads() {
            var runtime = Runtime.getRuntime();
            return (int) Math.max(1, Math.min(runtime.availableProcessors(), runtime.maxMemory() / 2 / METRIC_MEMORY));
        }
    }

    public enum Outcome {
        REDUCED,
        /** The information for HDR displays would be lost. */
        HDR,
        /** The end of the file is missing. */
        INCOMPLETE,
        /** The photo is too small for the metric. */
        TOO_SMALL,
        /** The format does not allow an image of this size. */
        NOT_SUPPORTED,
        /** The target is not reached with the highest quality. */
        TARGET_NOT_REACHED,
        /** The original is kept, as not enough space would be saved. */
        NOT_WORTH_IT
    }

    /**
     * @param data          the reduced photo including the metadata. Null if the original
     *                      has to be kept
     * @param quality       the last quality tried, 0 if none
     * @param size          the size for this quality in bytes, also if it is not used
     * @param score         the score of the worst tile for this quality
     * @param searchSteps   the number of qualities tried with some tiles
     * @param verifySteps   the number of qualities tried with the whole photo
     */
    public record Result(Outcome outcome, byte[] data, int quality, long size, double score, int searchSteps, int verifySteps,
            long searchMillis, long verifyMillis) {
        private static Result none(Outcome outcome) {
            return new Result(outcome, null, 0, 0, Double.NaN, 0, 0, 0, 0);
        }
    }

    /** The memory used by {@link Ssimulacra2} to compare a tile, per thread. */
    private static final long METRIC_MEMORY = 40 << 20;
    private static final int MIN_SIZE = 256;
    /** How much the score typically changes for one step of the quality. */
    private static final double SCORE_PER_QUALITY = 1.2;

    private final Parameters parameters;

    public PhotoReducer(Parameters parameters) {
        this.parameters = parameters;
    }

    /**
     * @param metadata     copied to the result. Null if there is none
     * @param originalSize the size of the original file in bytes
     */
    public Result reduce(PhotoImage photo, JpegMetadata metadata, long originalSize, PhotoCodec codec) throws IOException {
        if (metadata != null && metadata.hasGainMap())
            return Result.none(Outcome.HDR);
        if (metadata != null && !metadata.isComplete())
            return Result.none(Outcome.INCOMPLETE);
        if (photo.width() < MIN_SIZE || photo.height() < MIN_SIZE)
            return Result.none(Outcome.TOO_SMALL);
        if (!codec.supports(photo.width(), photo.height()))
            return Result.none(Outcome.NOT_SUPPORTED);
        long start = System.nanoTime();
        var tiles = PhotoTiles.all(photo.width(), photo.height());
        var steps = new int[1];
        int quality = searchQuality(photo, tiles, codec, steps);
        long searched = System.nanoTime();

        int verifySteps = 0;
        long largestSize = (long) (originalSize * (1 - parameters.minimalSaving));
        while (true) {
            verifySteps++;
            byte[] data = codec.encode(photo, quality, metadata);
            double score = Double.NaN;
            Outcome outcome;
            // a higher quality would be even larger
            if (data.length > largestSize)
                outcome = Outcome.NOT_WORTH_IT;
            else {
                try (var candidate = codec.decode(data, photo)) {
                    score = worstScore(photo, tiles, candidate, tiles);
                }
                outcome = score >= parameters.target ? Outcome.REDUCED : Outcome.TARGET_NOT_REACHED;
            }
            if (outcome != Outcome.TARGET_NOT_REACHED || quality == codec.highestQuality())
                return new Result(outcome, outcome == Outcome.REDUCED ? data : null, quality, data.length, score, steps[0],
                        verifySteps, (searched - start) / 1_000_000, (System.nanoTime() - searched) / 1_000_000);
            int increase = Math.max(1, (int) ((parameters.target - score) / SCORE_PER_QUALITY));
            quality = Math.min(codec.highestQuality(), quality + increase);
        }
    }

    /**
     * Uses some tiles only, put together to one image. So the time does not depend
     * on the size of the photo.
     */
    private int searchQuality(PhotoImage photo, List<PhotoTile> tiles, PhotoCodec codec, int[] steps) throws IOException {
        var ranked = parallel(tiles.size(), () -> i -> new RankedTile(tiles.get(i), PhotoTiles.detail(photo.read(tiles.get(i)))));
        var selected = PhotoTiles.select(ranked, parameters.searchedTiles);
        int tileWidth = selected.get(0).width(), tileHeight = selected.get(0).height();
        var places = PhotoTiles.montage(selected.size(), tileWidth, tileHeight);
        var montage = new PixelImage(places.stream().mapToInt(place -> place.x() + tileWidth).max().getAsInt(),
                places.get(places.size() - 1).y() + tileHeight);
        for (int i = 0; i < places.size(); i++)
            montage.put(photo.read(selected.get(i)), places.get(i).x(), places.get(i).y());
        try (var image = codec.create(montage)) {
            return lowestQuality(codec.lowestQuality(), codec.highestQuality(), codec.typicalQuality(), parameters.target,
                    quality -> {
                        steps[0]++;
                        try (var candidate = codec.decode(codec.encode(image, quality, null), image)) {
                            return worstScore(photo, selected, candidate, places);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /**
     * Finds the lowest quality reaching the target, or the highest one if none does.
     * As the score is almost linear, interpolating requires about half of the steps
     * of a binary search.
     */
    static int lowestQuality(int lowest, int highest, int first, double target, IntToDoubleFunction scoreOf) {
        // "low" misses the target and "high" reaches it. Outside of the range until known
        int low = lowest - 1, high = highest + 1;
        double lowScore = Double.NaN, highScore = Double.NaN;
        int quality = first;
        while (true) {
            double score = scoreOf.applyAsDouble(quality);
            if (score >= target) {
                high = quality;
                highScore = score;
            } else {
                low = quality;
                lowScore = score;
            }
            if (high - low <= 1)
                return Math.min(high, highest);
            double estimate;
            if (low < lowest)
                estimate = high - (highScore - target) / SCORE_PER_QUALITY;
            else if (high > highest)
                estimate = low + (target - lowScore) / SCORE_PER_QUALITY;
            else
                estimate = low + (target - lowScore) / (highScore - lowScore) * (high - low);
            quality = (int) Math.max(low + 1, Math.min(high - 1, Math.round(estimate)));
        }
    }

    /** Compares the tiles of the original with those of the candidate at the same index. */
    private double worstScore(PhotoImage original, List<PhotoTile> tiles, PhotoImage candidate, List<PhotoTile> places)
            throws IOException {
        return parallel(tiles.size(), () -> {
            var metric = new Ssimulacra2(tiles.get(0).width(), tiles.get(0).height());
            return i -> metric.score(original.read(tiles.get(i)), candidate.read(places.get(i)));
        }).stream().mapToDouble(score -> score).min().getAsDouble();
    }

    private interface Task<T> {
        T run(int index);
    }

    private interface TaskFactory<T> {
        Task<T> create();
    }

    /**
     * Runs a task for each index. The factory is invoked once per thread, so the
     * buffers of the metric can be reused.
     */
    private <T> List<T> parallel(int count, TaskFactory<T> factory) throws IOException {
        var next = new AtomicInteger();
        var results = new AtomicReferenceArray<T>(count);
        var executor = AppThreads.newExecutor();
        try {
            var futures = new ArrayList<Future<?>>();
            for (int thread = 0; thread < Math.min(parameters.threads, count); thread++)
                futures.add(executor.submit(() -> {
                    var task = factory.create();
                    for (int i = next.getAndIncrement(); i < count; i = next.getAndIncrement())
                        results.set(i, task.run(i));
                }));
            for (var future : futures)
                future.get();
        } catch (ExecutionException e) {
            // for example not enough memory
            if (e.getCause() instanceof Error error)
                throw error;
            if (e.getCause() instanceof RuntimeException exception)
                throw exception;
            throw new IOException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        } finally {
            executor.shutdownNow();
        }
        var list = new ArrayList<T>(count);
        for (int i = 0; i < count; i++)
            list.add(results.get(i));
        return list;
    }
}
