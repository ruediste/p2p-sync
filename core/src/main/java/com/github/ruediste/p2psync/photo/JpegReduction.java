package com.github.ruediste.p2psync.photo;

import java.io.IOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.photo.PhotoReducer.Parameters;

/**
 * Decides which JPEG files can be reduced without losing anything but a hardly visible
 * part of the quality, and reduces them using {@link PhotoReducer}. See
 * {@code doc/photos.md}.
 */
public final class JpegReduction implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(JpegReduction.class);
    private static final int READ_BYTES = 1024 * 1024;
    private static final long MAX_BYTES = 200_000_000;

    /** What is different on the phone and on the computer. */
    public interface Platform {
        /** Larger photos need too much memory. */
        long maxPixels();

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

    /** @return the reduced file, {@code null} if the photo has to remain as it is */
    public static byte[] reduce(PhotoData data, PhotoQuality quality, Platform platform) {
        if (!quality.isReduced())
            return null;
        try (var reduction = new JpegReduction(data, platform)) {
            return reduction.reduce(quality).data();
        }
    }

    /** @param quality a reduced one */
    public Result reduce(PhotoQuality quality) {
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
                    defaults.minimalSaving(), defaults.threads()))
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
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // the photo is added nevertheless
            LOG.info("A photo could not be reduced: {}", e.toString());
            return Result.unchanged(Outcome.FAILED);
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
        // the decoded photo is part of the memory which is used already
        if (photo == null && pixels > platform.maxPixels())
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
