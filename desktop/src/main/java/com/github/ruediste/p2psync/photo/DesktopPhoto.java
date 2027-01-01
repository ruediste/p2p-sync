package com.github.ruediste.p2psync.photo;

import java.awt.color.ColorSpace;
import java.awt.color.ICC_ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ColorConvertOp;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.DataBufferByte;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.io.ByteArrayInputStream;
import java.io.IOException;

import javax.imageio.ImageIO;

/** A photo in the memory of the desktop application, in its original color space. */
final class DesktopPhoto implements PhotoImage {
    private final int width;
    private final int height;
    /** Red, green and blue for each pixel. */
    private final byte[] rgb;
    private final ColorSpace colorSpace;

    DesktopPhoto(int width, int height, byte[] rgb, ColorSpace colorSpace) {
        if (rgb.length != 3L * width * height)
            throw new IllegalArgumentException("The number of pixels does not match the size");
        this.width = width;
        this.height = height;
        this.rgb = rgb;
        this.colorSpace = colorSpace;
    }

    /**
     * Reads a photo of a format supported by ImageIO. The orientation is ignored.
     *
     * @throws IOException if it cannot be read or not be preserved: transparency, or
     *                     more than 8 bits per color
     */
    static DesktopPhoto read(byte[] file) throws IOException {
        var image = ImageIO.read(new ByteArrayInputStream(file));
        if (image == null)
            throw new IOException("Unknown format");
        var raster = image.getRaster();
        if (image.getColorModel().hasAlpha())
            throw new IOException("The image can be transparent");
        if (image.getSampleModel().getSampleSize(0) > 8 && raster.getNumBands() > 1)
            throw new IOException("More than 8 bits per color");
        int width = image.getWidth(), height = image.getHeight();
        var rgb = new byte[Math.multiplyExact(3, Math.multiplyExact(width, height))];
        var colorSpace = image.getColorModel().getColorSpace();
        boolean separate = image.getColorModel() instanceof ComponentColorModel && colorSpace.getType() == ColorSpace.TYPE_RGB
                && raster.getNumBands() == 3;
        if (separate) {
            var row = new int[3 * width];
            for (int y = 0, i = 0; y < height; y++) {
                raster.getPixels(0, y, width, 1, row);
                for (int value : row)
                    rgb[i++] = (byte) value;
            }
        } else {
            // gray, or a palette
            colorSpace = ColorSpace.getInstance(ColorSpace.CS_sRGB);
            var row = new int[width];
            for (int y = 0, i = 0; y < height; y++) {
                image.getRGB(0, y, width, 1, row, 0, width);
                for (int pixel : row) {
                    rgb[i++] = (byte) (pixel >> 16);
                    rgb[i++] = (byte) (pixel >> 8);
                    rgb[i++] = (byte) pixel;
                }
            }
        }
        return new DesktopPhoto(width, height, rgb, colorSpace);
    }

    /** The results do not contain a color profile while searching the quality, so it has to be specified. */
    static DesktopPhoto read(byte[] file, ColorSpace colorSpace) throws IOException {
        var image = read(file);
        return new DesktopPhoto(image.width, image.height, image.rgb, colorSpace);
    }

    static DesktopPhoto of(PixelImage image) {
        var rgb = new byte[3 * image.pixels().length];
        int i = 0;
        for (int pixel : image.pixels()) {
            rgb[i++] = (byte) (pixel >> 16);
            rgb[i++] = (byte) (pixel >> 8);
            rgb[i++] = (byte) pixel;
        }
        return new DesktopPhoto(image.width(), image.height(), rgb, ColorSpace.getInstance(ColorSpace.CS_sRGB));
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    byte[] rgb() {
        return rgb;
    }

    ColorSpace colorSpace() {
        return colorSpace;
    }

    @Override
    public PixelImage read(PhotoTile tile) {
        var part = new byte[3 * tile.width() * tile.height()];
        for (int y = 0; y < tile.height(); y++)
            System.arraycopy(rgb, 3 * ((tile.y() + y) * width + tile.x()), part, 3 * y * tile.width(), 3 * tile.width());
        if (colorSpace instanceof ICC_ColorSpace && !colorSpace.isCS_sRGB())
            part = toSrgb(part, tile.width(), tile.height());
        var result = new PixelImage(tile.width(), tile.height());
        for (int i = 0; i < result.pixels().length; i++)
            result.pixels()[i] = 0xff000000 | (part[3 * i] & 0xff) << 16 | (part[3 * i + 1] & 0xff) << 8 | part[3 * i + 2] & 0xff;
        return result;
    }

    private byte[] toSrgb(byte[] pixels, int tileWidth, int tileHeight) {
        var out = Raster.createInterleavedRaster(DataBuffer.TYPE_BYTE, tileWidth, tileHeight, 3, null);
        new ColorConvertOp(colorSpace, ColorSpace.getInstance(ColorSpace.CS_sRGB), null)
                .filter(raster(pixels, tileWidth, tileHeight), out);
        return ((DataBufferByte) out.getDataBuffer()).getData();
    }

    private static WritableRaster raster(byte[] rgb, int width, int height) {
        return Raster.createInterleavedRaster(new DataBufferByte(rgb, rgb.length), width, height, 3 * width, 3,
                new int[] { 0, 1, 2 }, null);
    }

    /** The unchanged values, declared as sRGB. The color profile of the original is added to the file later. */
    BufferedImage toBufferedImage() {
        var model = new ComponentColorModel(ColorSpace.getInstance(ColorSpace.CS_sRGB), false, false,
                BufferedImage.OPAQUE, DataBuffer.TYPE_BYTE);
        return new BufferedImage(model, raster(rgb, width, height), false, null);
    }

    @Override
    public void close() {
        // released by the garbage collector
    }
}
