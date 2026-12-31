package com.github.ruediste.p2psync.photo;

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
     * @param maxPixels the longer side
     * @throws UnreadablePhotoException if the file is damaged or not supported
     */
    byte[] createPreview(PhotoFormat format, PhotoData data, int maxPixels) throws UnreadablePhotoException;

    /** A file is damaged, or its format is not supported by the platform. */
    class UnreadablePhotoException extends Exception {
        private static final long serialVersionUID = 1L;

        public UnreadablePhotoException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
