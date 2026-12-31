package com.github.ruediste.p2psync.photo;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;

/** Changes and encodes decoded images. */
public final class Images {
    private static final float PREVIEW_QUALITY = 0.8f;
    /** For viewing the full file. */
    private static final float FULL_QUALITY = 0.95f;

    private Images() {
    }

    /** More pixels are not needed on a screen. */
    private static final long MAX_VIEWED_PIXELS = 50_000_000;

    /**
     * How many pixels are combined horizontally and vertically, so the result has at least
     * twice the requested size.
     */
    public static int step(int width, int height, int maxPixels) {
        int step = Math.max(1, (int) (Math.max(width, height) / (2L * maxPixels)));
        while ((long) (width / step) * (height / step) > MAX_VIEWED_PIXELS)
            step++;
        return step;
    }

    /**
     * A JPEG file with a smaller image, see {@link PhotoSource#createPreview}.
     *
     * @param orientation 1 to 8, as defined by Exif
     */
    public static byte[] preview(BufferedImage image, int orientation, int maxPixels) throws IOException {
        var out = new ByteArrayOutputStream();
        writeJpeg(transform(image, orientation, maxPixels), maxPixels == PhotoSource.ALL_PIXELS ? FULL_QUALITY
                : PREVIEW_QUALITY, out);
        return out.toByteArray();
    }

    /** Converts to sRGB, applies the orientation and reduces the size. */
    public static BufferedImage transform(BufferedImage image, int orientation, int maxPixels) {
        int width = image.getWidth();
        int height = image.getHeight();
        double scale = Math.min(1, (double) maxPixels / Math.max(width, height));
        int targetWidth = Math.max(1, (int) Math.round(width * scale));
        int targetHeight = Math.max(1, (int) Math.round(height * scale));
        var result = orientation >= 5 ? new BufferedImage(targetHeight, targetWidth, BufferedImage.TYPE_INT_RGB)
                : new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
        var graphics = result.createGraphics();
        // for images with transparent parts
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, result.getWidth(), result.getHeight());
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        graphics.transform(orientation(orientation, targetWidth, targetHeight));
        graphics.drawImage(image, 0, 0, targetWidth, targetHeight, null);
        graphics.dispose();
        return result;
    }

    /** @param width of the stored image, as {@code height} */
    private static AffineTransform orientation(int orientation, int width, int height) {
        return switch (orientation) {
            case 2 -> new AffineTransform(-1, 0, 0, 1, width, 0);
            case 3 -> new AffineTransform(-1, 0, 0, -1, width, height);
            case 4 -> new AffineTransform(1, 0, 0, -1, 0, height);
            case 5 -> new AffineTransform(0, 1, 1, 0, 0, 0);
            case 6 -> new AffineTransform(0, 1, -1, 0, height, 0);
            case 7 -> new AffineTransform(0, -1, -1, 0, height, width);
            case 8 -> new AffineTransform(0, -1, 1, 0, 0, width);
            default -> new AffineTransform();
        };
    }

    /** @param image without transparency */
    public static void writeJpeg(BufferedImage image, float quality, OutputStream target) throws IOException {
        var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try {
            var parameters = writer.getDefaultWriteParam();
            parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            parameters.setCompressionQuality(quality);
            try (var output = ImageIO.createImageOutputStream(target)) {
                writer.setOutput(output);
                writer.write(null, new IIOImage(image, null, null), parameters);
            }
        } finally {
            writer.dispose();
        }
    }
}
