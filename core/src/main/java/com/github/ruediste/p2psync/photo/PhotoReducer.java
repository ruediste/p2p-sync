package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntToDoubleFunction;
import java.util.stream.IntStream;

import com.github.ruediste.p2psync.photo.PhotoTiles.RankedTile;
import com.github.ruediste.p2psync.util.AppThreads;

/**
 * Makes photos smaller without a visible loss: searches the lowest quality for
 * which every part of the photo reaches a score of {@link Ssimulacra2}. The
 * values are explained in <code>spikes/photo-reduction/report.md</code>.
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
        public static final Parameters DEFAULT = new Parameters(85, 16, 0.2, defaultThreads());

        /**
         * One per core, but uses at most half of the memory for the metric. The heap of an app on Android is small, and
         * if it is full, any other thread of the app can fail as well.
         */
        public static int defaultThreads() {
            var runtime = Runtime.getRuntime();
            return threads(runtime.availableProcessors(), runtime.maxMemory());
        }

        static int threads(int processors, long memory) {
            return (int) Math.max(1, Math.min(processors, (memory / 2 - WORST_TILES * PREPARED_MEMORY) / METRIC_MEMORY));
        }
    }

    /** Follows the reduction of a photo. The methods are called on any thread, but not for long. */
    public interface Observer {
        Observer NONE = new Observer() {
        };

        /** @param part from 0 to 1, never decreases. The number of steps is not known in advance, so it is an estimate */
        default void progress(double part) {
        }

        /** Checked several times per second, except while the whole photo is encoded. */
        default boolean isCancelled() {
            return false;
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
     * @param worst         this tile. Null if the photo was not compared
     * @param searchSteps   the number of qualities tried with some tiles
     * @param verifySteps   the number of qualities tried with the whole photo
     */
    public record Result(Outcome outcome, byte[] data, int quality, long size, double score, PhotoTile worst, int searchSteps, int verifySteps,
            long searchMillis, long verifyMillis) {
        private static Result none(Outcome outcome) {
            return new Result(outcome, null, 0, 0, Double.NaN, null, 0, 0, 0, 0);
        }
    }

    /** The memory used by {@link Ssimulacra2} to compare a tile, per thread. Includes the pixels of the tile. */
    private static final long METRIC_MEMORY = 22 << 20;
    /** The memory for each original which is prepared for the search. */
    private static final long PREPARED_MEMORY = 6 << 20;
    /** The parts of the progress after selecting the tiles, and after the search. */
    private static final double SELECTED = 0.05, SEARCHED = 0.5;
    private static final int MIN_SIZE = 256;
    /** How much the score typically changes for one step of the quality. */
    private static final double SCORE_PER_QUALITY = 1.2;
    /** The target for which {@link PhotoCodec#typicalQuality()} is stated. */
    private static final double TYPICAL_TARGET = 85;
    /** The number of tiles compared after the first step of the search. */
    private static final int WORST_TILES = 8;
    /**
     * As long as the quality changes less than this, the tiles with the lowest
     * scores mostly remain the same.
     */
    private static final int SIMILAR_QUALITY = 8;

    private final Parameters parameters;
    private final Observer observer;
    private double progress;

    public PhotoReducer(Parameters parameters) {
        this(parameters, Observer.NONE);
    }

    /** An instance with an observer is only used for a single photo. */
    public PhotoReducer(Parameters parameters, Observer observer) {
        this.parameters = parameters;
        this.observer = observer;
    }

    private synchronized void progress(double part) {
        if (part > progress) {
            progress = part;
            observer.progress(part);
        }
    }

    private void checkCancelled() {
        if (Thread.currentThread().isInterrupted() || observer.isCancelled())
            throw new CancellationException();
    }

    /**
     * @param metadata     copied to the result. Null if there is none
     * @param originalSize the size of the original file in bytes
     * @throws CancellationException if the observer has cancelled it, or the thread is interrupted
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
        var whole = new WholePhoto(photo, metadata, codec, (long) (originalSize * (1 - parameters.minimalSaving)));
        var search = new Search(whole);
        int quality = search.run();
        long searched = System.nanoTime();

        // start with the tiles likely to be the worst, to notice early if the target is missed
        var tiles = new ArrayList<>(search.tiles);
        int verifySteps = 0;
        while (true) {
            checkCancelled();
            byte[] data = whole.encode(quality);
            checkCancelled();
            double score = Double.NaN;
            PhotoTile worst = null;
            Outcome outcome;
            // a higher quality would be even larger
            if (data.length > whole.largestSize)
                outcome = Outcome.NOT_WORTH_IT;
            else {
                verifySteps++;
                try (var candidate = codec.decode(data, photo)) {
                    var verified = verify(photo, candidate, tiles);
                    score = verified.score;
                    worst = verified.tile;
                }
                outcome = score >= parameters.target ? Outcome.REDUCED : Outcome.TARGET_NOT_REACHED;
            }
            if (outcome != Outcome.TARGET_NOT_REACHED || quality == codec.highestQuality())
                return new Result(outcome, outcome == Outcome.REDUCED ? data : null, quality, data.length, score, worst, search.steps,
                        verifySteps, (searched - start) / 1_000_000, (System.nanoTime() - searched) / 1_000_000);
            int increase = Math.max(1, (int) ((parameters.target - score) / SCORE_PER_QUALITY));
            quality = Math.min(codec.highestQuality(), quality + increase);
        }
    }

    private record TileScore(PhotoTile tile, double score) {
    }

    /**
     * Compares the first tiles, and the others only if those reach the target. If the
     * target is missed, the worst tiles are moved to the front.
     *
     * @return the worst tile compared
     */
    private TileScore verify(PhotoImage photo, PhotoImage candidate, List<PhotoTile> tiles) throws IOException {
        var worst = new TileScore(null, Double.POSITIVE_INFINITY);
        for (int from = 0, to; from < tiles.size() && worst.score >= parameters.target; from = to) {
            to = from == 0 ? Math.min(parameters.searchedTiles, tiles.size()) : tiles.size();
            var part = tiles.subList(from, to);
            var compared = new AtomicInteger(from);
            double[] scores = scores(part, (metric, i) -> {
                double score = metric.score(photo.read(part.get(i)), candidate.read(part.get(i)));
                progress(SEARCHED + (1 - SEARCHED) * compared.incrementAndGet() / tiles.size());
                return score;
            });
            var order = worstFirst(scores);
            int lowest = order.get(0);
            if (scores[lowest] < worst.score)
                worst = new TileScore(part.get(lowest), scores[lowest]);
            if (worst.score < parameters.target) {
                var ordered = order.stream().map(part::get).toList();
                tiles.removeAll(ordered);
                tiles.addAll(0, ordered);
            }
        }
        return worst;
    }

    /** Encodes the whole photo. Keeps the last result, as it is often needed again. */
    private static class WholePhoto {
        final PhotoImage photo;
        final JpegMetadata metadata;
        final PhotoCodec codec;
        final long largestSize;
        int quality = -1;
        byte[] data;

        WholePhoto(PhotoImage photo, JpegMetadata metadata, PhotoCodec codec, long largestSize) {
            this.photo = photo;
            this.metadata = metadata;
            this.codec = codec;
            this.largestSize = largestSize;
        }

        byte[] encode(int quality) throws IOException {
            if (quality != this.quality) {
                data = null; // can be large
                data = codec.encode(photo, quality, metadata);
                this.quality = quality;
            }
            return data;
        }
    }

    /**
     * Searches the quality using some of the tiles. After the first step, only those
     * with the lowest scores are compared.
     */
    private class Search {
        private final WholePhoto whole;
        private final PhotoCodec codec;
        /** All tiles of the photo. Those likely to have a low score are the first ones. */
        List<PhotoTile> tiles;
        int steps;
        /** The quality for which the worst tiles were chosen. */
        private int comparedQuality;
        /** The size of the whole photo per byte of the montage, estimated until it was encoded. */
        private double sizeFactor;

        Search(WholePhoto whole) {
            this.whole = whole;
            codec = whole.codec;
        }

        int run() throws IOException {
            var photo = whole.photo;
            var all = PhotoTiles.all(photo.width(), photo.height());
            var ranked = parallel(all.size(), () -> i -> new RankedTile(all.get(i), PhotoTiles.detail(photo.read(all.get(i)))));
            var selected = PhotoTiles.select(ranked, parameters.searchedTiles);
            progress(SELECTED);
            tiles = new ArrayList<>(selected);
            all.stream().filter(tile -> !selected.contains(tile)).forEach(tiles::add);
            sizeFactor = (double) photo.width() * photo.height() / selected.size() / selected.get(0).width() / selected.get(0).height();
            int first = (int) Math.round(codec.typicalQuality() + (parameters.target - TYPICAL_TARGET) / SCORE_PER_QUALITY);
            first = Math.max(codec.lowestQuality(), Math.min(codec.highestQuality(), first));

            var places = PhotoTiles.montage(selected.size(), selected.get(0).width(), selected.get(0).height());
            try (var montage = montage(photo, selected, places)) {
                // the places of the worst tiles, and the originals prepared for the metric. Empty in the first step
                var worst = new ArrayList<PhotoTile>();
                var prepared = new AtomicReferenceArray<Ssimulacra2.Prepared>(WORST_TILES);
                return lowestQuality(codec.lowestQuality(), codec.highestQuality(), first, parameters.target, quality -> {
                    steps++;
                    checkCancelled();
                    try {
                        // always the same image, as AVIF distributes the quality depending on the other tiles
                        byte[] data = codec.encode(montage, quality, null);
                        boolean useWorst = !worst.isEmpty() && Math.abs(quality - comparedQuality) < SIMILAR_QUALITY;
                        double[] scores;
                        try (var candidate = codec.decode(data, montage)) {
                            scores = useWorst ? scores(worst, (metric, i) -> {
                                if (prepared.get(i) == null)
                                    prepared.set(i, metric.prepare(montage.read(worst.get(i))));
                                return metric.score(prepared.get(i), candidate.read(worst.get(i)));
                            }) : scores(places, (metric, i) -> metric.score(montage.read(places.get(i)), candidate.read(places.get(i))));
                        }
                        if (!useWorst) {
                            var order = worstFirst(scores);
                            worst.clear();
                            for (int i = 0; i < order.size(); i++) {
                                tiles.set(i, selected.get(order.get(i)));
                                if (i < WORST_TILES) {
                                    worst.add(places.get(order.get(i)));
                                    prepared.set(i, null);
                                }
                            }
                            comparedQuality = quality;
                        }
                        double score = Arrays.stream(scores).min().getAsDouble();
                        // usually about four steps
                        progress(SEARCHED - (SEARCHED - SELECTED) * Math.pow(0.6, steps));
                        return score < parameters.target && isTooLarge(quality, data.length) ? Double.NaN : score;
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
        }

        /** The tiles put together to one image, so the time does not depend on the size of the photo. */
        private PhotoImage montage(PhotoImage photo, List<PhotoTile> selected, List<PhotoTile> places) {
            var last = places.get(places.size() - 1);
            var pixels = new PixelImage(places.stream().mapToInt(place -> place.x() + place.width()).max().getAsInt(), last.y() + last.height());
            for (int i = 0; i < places.size(); i++)
                pixels.put(photo.read(selected.get(i)), places.get(i).x(), places.get(i).y());
            return codec.create(pixels);
        }

        /**
         * Whether the photo does not get small enough with this quality. The whole photo
         * is only encoded if this is likely.
         */
        private boolean isTooLarge(int quality, long montageSize) throws IOException {
            if (montageSize * sizeFactor <= whole.largestSize)
                return false;
            long size = whole.encode(quality).length;
            sizeFactor = (double) size / montageSize;
            return size > whole.largestSize;
        }
    }

    private static List<Integer> worstFirst(double[] scores) {
        return IntStream.range(0, scores.length).boxed().sorted(Comparator.comparingDouble(i -> scores[i])).toList();
    }

    /**
     * Finds the lowest quality reaching the target, or the highest one if none does.
     * As the score is almost linear, interpolating requires about half of the steps
     * of a binary search.
     *
     * @param scoreOf returns NaN to stop with this quality
     */
    static int lowestQuality(int lowest, int highest, int first, double target, IntToDoubleFunction scoreOf) {
        // "low" misses the target and "high" reaches it. Outside of the range until known
        int low = lowest - 1, high = highest + 1;
        double lowScore = Double.NaN, highScore = Double.NaN;
        int quality = first;
        while (true) {
            double score = scoreOf.applyAsDouble(quality);
            if (Double.isNaN(score))
                return quality;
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

    private interface Comparison {
        double score(Ssimulacra2 metric, int index);
    }

    /** Compares all tiles, using one metric per thread. */
    private double[] scores(List<PhotoTile> tiles, Comparison comparison) throws IOException {
        return parallel(tiles.size(), () -> {
            var metric = new Ssimulacra2(tiles.get(0).width(), tiles.get(0).height());
            return i -> comparison.score(metric, i);
        }).stream().mapToDouble(score -> score).toArray();
    }

    private interface Task<T> {
        T run(int index);
    }

    private interface TaskFactory<T> {
        Task<T> create();
    }

    /**
     * Runs a task for each index. The factory is invoked once per thread, so the
     * buffers of the metric can be reused. No thread is running anymore afterwards, also if it
     * fails, as the images are closed then.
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
                    for (int i = next.getAndIncrement(); i < count; i = next.getAndIncrement()) {
                        checkCancelled();
                        results.set(i, task.run(i));
                    }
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
            throw new CancellationException();
        } finally {
            executor.shutdownNow();
            awaitTermination(executor);
        }
        var list = new ArrayList<T>(count);
        for (int i = 0; i < count; i++)
            list.add(results.get(i));
        return list;
    }

    /** Takes no longer than comparing a tile. */
    private static void awaitTermination(ExecutorService executor) {
        boolean interrupted = false;
        while (true) {
            try {
                if (executor.awaitTermination(1, TimeUnit.MINUTES))
                    break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted)
            Thread.currentThread().interrupt();
    }
}
