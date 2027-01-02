package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.photo.PhotoReducer.Observer;
import com.github.ruediste.p2psync.photo.PhotoReducer.Parameters;
import com.github.ruediste.p2psync.util.LoggedError;

/**
 * Decides which JPEG files can be reduced without losing anything but a hardly visible
 * part of the quality, and reduces them using {@link PhotoReducer}. See
 * {@code doc/photos.md}.
 */
public final class JpegReduction implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(JpegReduction.class);
    private static final int READ_BYTES = 1024 * 1024;
    private static final long MAX_BYTES = 200_000_000;
    /**
     * Only one photo is reduced at a time, as each one needs several hundred megabytes. For example, the backup can run
     * while comparing photos.
     */
    private static final Semaphore RUNNING = new Semaphore(1);
    private static final long WAIT_MILLIS = 200;

    /** What is different on the phone and on the computer. */
    public interface Platform {
        /**
         * Larger photos need too much memory.
         *
         * @param isDecoded whether the photo itself is already in the memory
         */
        long maxPixels(boolean isDecoded);

        /** Does not apply the orientation. */
        PhotoImage decode(byte[] jpeg) throws IOException;

        PhotoCodec codec();
    }

    /** Why a photo was reduced or remains as it is. */
    public enum Outcome {
        REDUCED,
        /** It is compressed well already. */
        NOT_ENOUGH_SAVED,
        /** Reducing it again would lose more quality. */
        ALREADY_REDUCED,
        /** Something would be lost, such as the video of a motion photo, or the information for HDR displays. */
        NEVER_REDUCED,
        /** The end of the file is missing. */
        INCOMPLETE, TOO_SMALL,
        /** For the memory of this device. */
        TOO_LARGE,
        /** Not even with the highest quality. */
        TARGET_NOT_REACHED,
        /** Such as not enough memory. */
        FAILED
    }

    /**
     * @param data  the reduced file, {@code null} if the photo has to remain as it is
     * @param worst the part with the lowest score, without applying the orientation.
     *              {@code null} if the photo is not reduced
     */
    public record Result(Outcome outcome, byte[] data, PhotoTile worst) {
        private static Result unchanged(Outcome outcome) {
            return new Result(outcome, null, null);
        }
    }

    private final PhotoData data;
    private final Platform platform;
    /** The following are {@code null} until needed. */
    private byte[] file;
    private JpegMetadata metadata;
    private PhotoImage photo;

    /**
     * For reducing the same photo several times, which is only decoded once. Not thread
     * safe.
     */
    public JpegReduction(PhotoData data, Platform platform) {
        this.data = data;
        this.platform = platform;
    }

    /**
     * @return the reduced file, {@code null} if the photo has to remain as it is
     * @throws CancellationException see {@link #reduce(PhotoQuality, Observer)}
     */
    public static byte[] reduce(PhotoData data, PhotoQuality quality, Platform platform, Observer observer) {
        if (!quality.isReduced())
            return null;
        try (var reduction = new JpegReduction(data, platform)) {
            return reduction.reduce(quality, observer).data();
        }
    }

    /**
     * Any other error is part of the result, as the photo is added nevertheless.
     *
     * @param quality a reduced one
     * @throws CancellationException if the observer has cancelled it, or the thread is interrupted
     */
    public Result reduce(PhotoQuality quality, Observer observer) {
        awaitOthers(observer);
        try {
            if (data.size() > MAX_BYTES)
                return Result.unchanged(Outcome.TOO_LARGE);
            if (file == null) {
                file = readAll(data);
                metadata = JpegMetadata.read(file).orElse(null);
            }
            if (metadata == null)
                return Result.unchanged(Outcome.FAILED);
            var obstacle = obstacle();
            if (obstacle != null)
                return Result.unchanged(obstacle);
            if (photo == null)
                photo = platform.decode(file);
            var defaults = Parameters.DEFAULT;
            var result = new PhotoReducer(new Parameters(quality.targetScore(), defaults.searchedTiles(),
                    defaults.minimalSaving(), defaults.threads()), observer)
                    .reduce(photo, metadata.markReduced(quality), file.length, platform.codec());
            LOG.debug("Reducing a photo of {} bytes: {}, {} bytes, quality {}, {} ms", file.length, result.outcome(),
                    result.size(), result.quality(), result.searchMillis() + result.verifyMillis());
            return switch (result.outcome()) {
                case REDUCED -> new Result(Outcome.REDUCED, result.data(), result.worst());
                case HDR -> Result.unchanged(Outcome.NEVER_REDUCED);
                case INCOMPLETE -> Result.unchanged(Outcome.INCOMPLETE);
                case TOO_SMALL -> Result.unchanged(Outcome.TOO_SMALL);
                case NOT_SUPPORTED -> Result.unchanged(Outcome.TOO_LARGE);
                case TARGET_NOT_REACHED -> Result.unchanged(Outcome.TARGET_NOT_REACHED);
                case NOT_WORTH_IT -> Result.unchanged(Outcome.NOT_ENOUGH_SAVED);
            };
        } catch (CancellationException e) {
            throw e;
        } catch (IOException | RuntimeException | Error e) {
            // mostly not enough memory
            LOG.info("A photo could not be reduced: {}", new LoggedError(e));
            return Result.unchanged(Outcome.FAILED);
        } finally {
            RUNNING.release();
        }
    }

    private static void awaitOthers(Observer observer) {
        try {
            while (!RUNNING.tryAcquire(WAIT_MILLIS, TimeUnit.MILLISECONDS))
                if (observer.isCancelled())
                    throw new CancellationException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        }
    }

    /** What is known without decoding the photo. {@code null} if it can be reduced. */
    private Outcome obstacle() {
        long pixels = (long) metadata.width() * metadata.height();
        if (metadata.isReduced())
            return Outcome.ALREADY_REDUCED;
        // the color profile of gray and CMYK photos does not match the encoded pixels
        if (!metadata.hasThreeColors() || metadata.hasAdditionalContent())
            return Outcome.NEVER_REDUCED;
        // compressed so much already that reducing it never saved enough
        if (file.length * 8L < pixels)
            return Outcome.NOT_ENOUGH_SAVED;
        // again for each quality, as the memory can also be used by others
        if (pixels > platform.maxPixels(photo != null))
            return Outcome.TOO_LARGE;
        return null;
    }

    @Override
    public void close() {
        if (photo != null)
            photo.close();
        photo = null;
    }

    private static byte[] readAll(PhotoData data) throws IOException {
        var result = new byte[(int) data.size()];
        for (int offset = 0; offset < result.length;) {
            byte[] part = data.read(offset, READ_BYTES);
            if (part.length == 0)
                throw new IOException("The content is not complete");
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }
}
