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
public final class JpegReduction {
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

    private JpegReduction() {
    }

    /** @return the reduced file, {@code null} if the photo has to remain as it is */
    public static byte[] reduce(PhotoData data, PhotoQuality quality, Platform platform) {
        if (!quality.isReduced() || data.size() > MAX_BYTES)
            return null;
        try {
            byte[] file = readAll(data);
            var metadata = JpegMetadata.read(file).orElse(null);
            if (metadata == null || !isReducible(metadata, file.length, platform.maxPixels()))
                return null;
            try (var photo = platform.decode(file)) {
                var defaults = Parameters.DEFAULT;
                var result = new PhotoReducer(new Parameters(quality.targetScore(), defaults.searchedTiles(),
                        defaults.minimalSaving(), defaults.threads()))
                        .reduce(photo, metadata.markReduced(quality), file.length, platform.codec());
                LOG.debug("Reducing a photo of {} bytes: {}, {} bytes, quality {}, {} ms", file.length, result.outcome(),
                        result.size(), result.quality(), result.searchMillis() + result.verifyMillis());
                return result.data();
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            // the photo is added nevertheless
            LOG.info("A photo could not be reduced: {}", e.toString());
            return null;
        }
    }

    private static boolean isReducible(JpegMetadata metadata, long size, long maxPixels) {
        long pixels = (long) metadata.width() * metadata.height();
        return !metadata.isReduced()
                // the color profile of gray and CMYK photos does not match the encoded pixels
                && metadata.hasThreeColors()
                && !metadata.hasAdditionalContent()
                && pixels <= maxPixels
                // compressed so much already that reducing it never saved enough
                && size * 8 >= pixels;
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
