package com.github.ruediste.p2psync.photo;

import java.io.IOException;

/**
 * Encodes photos in one format using one encoder. Implemented by the platforms.
 * The number of threads used is up to the implementation.
 */
public interface PhotoCodec {
    /** The format and the encoder, such as "jpegli444". */
    String name();

    /** The range of qualities to search, in the scale of the encoder. */
    int lowestQuality();

    int highestQuality();

    /** The quality to try first: the one which is most often the result. */
    int typicalQuality();

    /** Whether the format allows an image of this size. */
    default boolean supports(int width, int height) {
        return true;
    }

    /**
     * @param metadata added to the result. Null if there is none, or if the result is
     *                 only used to calculate the score
     */
    byte[] encode(PhotoImage image, int quality, JpegMetadata metadata) throws IOException;

    /**
     * @param source the image which was encoded. The result has the same size and color
     *               space
     */
    PhotoImage decode(byte[] data, PhotoImage source) throws IOException;

    /** Converts an image in memory, so it can be encoded. */
    PhotoImage create(PixelImage image);
}
