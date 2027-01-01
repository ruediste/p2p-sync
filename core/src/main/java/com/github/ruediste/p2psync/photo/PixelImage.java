package com.github.ruediste.p2psync.photo;

/**
 * An image in memory, as sRGB with 8 bits per color.
 *
 * @param pixels alpha, red, green and blue, 8 bits each, row by row. This is the
 *               format of both <code>Bitmap.getPixels</code> and
 *               <code>BufferedImage.getRGB</code>. The metric ignores alpha.
 */
public record PixelImage(int width, int height, int[] pixels) {
    public PixelImage {
        if (width < 1 || height < 1 || pixels.length != (long) width * height)
            throw new IllegalArgumentException("The number of pixels does not match the size " + width + " x " + height);
    }

    public PixelImage(int width, int height) {
        this(width, height, new int[Math.multiplyExact(width, height)]);
    }

    public PixelImage cut(PhotoTile tile) {
        var result = new PixelImage(tile.width(), tile.height());
        for (int y = 0; y < tile.height(); y++)
            System.arraycopy(pixels, (tile.y() + y) * width + tile.x(), result.pixels, y * tile.width(), tile.width());
        return result;
    }

    /** Copies another image into this one. */
    public void put(PixelImage image, int x, int y) {
        for (int row = 0; row < image.height; row++)
            System.arraycopy(image.pixels, row * image.width, pixels, (y + row) * width + x, image.width);
    }
}
