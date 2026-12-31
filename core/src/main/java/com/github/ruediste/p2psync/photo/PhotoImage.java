package com.github.ruediste.p2psync.photo;

/**
 * A decoded photo. The platform keeps it in its own format, on Android outside
 * of the memory of the virtual machine. Only tiles of it are converted to a
 * {@link PixelImage}.
 */
public interface PhotoImage extends AutoCloseable {
    int width();

    int height();

    /**
     * Reads a part of the photo, converted to sRGB. Can be called by multiple
     * threads.
     */
    PixelImage read(PhotoTile tile);

    @Override
    void close();
}
