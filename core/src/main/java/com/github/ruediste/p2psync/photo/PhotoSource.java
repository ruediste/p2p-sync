package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Optional;

/**
 * The functions for photos provided by the platform. The methods are called without
 * holding the device lock, and can take long.
 */
public interface PhotoSource {
    /** The longer side of a thumbnail in pixels. */
    int THUMBNAIL_PIXELS = 320;
    /** The longer side of a display preview in pixels. */
    int DISPLAY_PIXELS = 2048;

    /**
     * What is known about a file.
     *
     * @param width            in pixels, with the orientation applied
     * @param takenAt          in milliseconds since 1970-01-01, {@code null} if not known
     * @param utcOffsetMinutes of the place where it was taken, {@code null} if not known
     * @param duration         of a video in milliseconds, 0 for photos
     */
    record Metadata(int width, int height, Long takenAt, Integer utcOffsetMinutes, long duration) {
    }

    int ALL_PIXELS = Integer.MAX_VALUE;

    /**
     * Whether this platform can decode the format.
     */
    boolean canDecode(PhotoFormat format);

    /** @throws UnreadablePhotoException if the file is damaged or not supported */
    Metadata readMetadata(PhotoFormat format, PhotoData data) throws UnreadablePhotoException;

    /**
     * Creates a JPEG file with a smaller image, or a still image of a video. The
     * orientation is applied, and it does not contain any metadata. Smaller images are not
     * enlarged.
     *
     * @param maxPixels the longer side, {@link #ALL_PIXELS} for the size of the full file. It
     *                  is only reduced if it is too large for the memory
     * @throws UnreadablePhotoException if the file is damaged or not supported
     */
    byte[] createPreview(PhotoFormat format, PhotoData data, int maxPixels) throws UnreadablePhotoException;

    /**
     * Converts a file whose format is not supported as full file, see
     * {@code doc/photos.md}. The metadata are preserved, in particular the orientation,
     * the time and the location.
     *
     * @param mayCompress whether videos can be compressed, which takes long
     * @param target      receives the converted file. Nothing is written if the result is
     *                    not {@link Conversion#DONE}
     * @throws UnreadablePhotoException if the file is damaged
     * @throws IOException              if writing failed
     */
    default Conversion convert(PhotoData data, String name, boolean mayCompress, OutputStream target)
            throws UnreadablePhotoException, IOException {
        return Conversion.UNSUPPORTED;
    }

    /** Needed to reduce photos. Empty if this platform cannot do it. */
    default Optional<JpegReduction.Platform> reduction() {
        return Optional.empty();
    }

    /**
     * Makes a JPEG file smaller. The metadata are preserved.
     *
     * @return the new file, {@code null} if the photo has to remain as it is, for example
     *         because this platform cannot do it, or not enough space would be saved
     * @throws java.util.concurrent.CancellationException if the observer has cancelled it
     */
    default byte[] reduce(PhotoData jpeg, PhotoQuality quality, PhotoReducer.Observer observer) {
        return reduction().map(platform -> JpegReduction.reduce(jpeg, quality, platform, observer)).orElse(null);
    }

    enum Conversion {
        DONE, UNSUPPORTED,
        /** Possible, but only if {@code mayCompress} is set. */
        POSTPONED
    }

    /** A file is damaged, or its format is not supported by the platform. */
    class UnreadablePhotoException extends Exception {
        private static final long serialVersionUID = 1L;

        public UnreadablePhotoException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** A library which can be installed on this device is needed for this file. */
    class MissingLibraryException extends UnreadablePhotoException {
        private static final long serialVersionUID = 1L;
        /** What the user has to install. */
        public final String library;

        public MissingLibraryException(String library) {
            super("Missing library: " + library, null);
            this.library = library;
        }
    }
}
