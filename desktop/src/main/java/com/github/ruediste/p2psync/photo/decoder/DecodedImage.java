package com.github.ruediste.p2psync.photo.decoder;

import java.awt.color.ColorSpace;
import java.awt.color.ICC_ColorSpace;
import java.awt.color.ICC_Profile;
import java.awt.image.BufferedImage;
import java.awt.image.ColorConvertOp;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * An image decoded by a library.
 *
 * @param orientation which still has to be applied, 1 to 8 as defined by Exif
 */
record DecodedImage(BufferedImage image, int orientation) {
    /**
     * Copies pixels with 8 bits per channel in the order red, green, blue.
     *
     * @param channels 3, or 4 with an alpha channel. Transparent parts become white, unless
     *                 {@code keepAlpha}
     * @param stride   the bytes per row
     * @param step     see {@link com.github.ruediste.p2psync.photo.Images#step}
     */
    static BufferedImage copy(MemorySegment pixels, int width, int height, int channels, long stride, int step,
            boolean keepAlpha) {
        int targetWidth = Math.max(1, width / step);
        int targetHeight = Math.max(1, height / step);
        var result = new BufferedImage(targetWidth, targetHeight, keepAlpha ? BufferedImage.TYPE_INT_ARGB
                : BufferedImage.TYPE_INT_RGB);
        int[] row = new int[targetWidth];
        byte[] source = new byte[width * channels];
        int[] sums = new int[targetWidth * 4];
        for (int y = 0; y < targetHeight; y++) {
            java.util.Arrays.fill(sums, 0);
            int rows = Math.min(step, height);
            int columns = Math.min(step, width);
            for (int k = 0; k < rows; k++) {
                MemorySegment.copy(pixels, ValueLayout.JAVA_BYTE, (y * (long) step + k) * stride, source, 0,
                        source.length);
                for (int x = 0; x < targetWidth; x++) {
                    int position = x * step * channels;
                    for (int j = 0; j < columns; j++, position += channels) {
                        int alpha = channels == 4 ? source[position + 3] & 0xFF : 255;
                        for (int channel = 0; channel < 3; channel++) {
                            int value = source[position + channel] & 0xFF;
                            sums[x * 4 + channel] += keepAlpha ? value : (value * alpha + 255 * (255 - alpha)) / 255;
                        }
                        sums[x * 4 + 3] += alpha;
                    }
                }
            }
            int count = rows * columns;
            for (int x = 0; x < targetWidth; x++)
                row[x] = sums[x * 4 + 3] / count << 24 | sums[x * 4] / count << 16 | sums[x * 4 + 1] / count << 8
                        | sums[x * 4 + 2] / count;
            result.setRGB(0, y, targetWidth, 1, row, 0, targetWidth);
        }
        return result;
    }

    /** @param iccProfile the colors of the image, {@code null} for sRGB */
    static BufferedImage toSrgb(BufferedImage image, byte[] iccProfile) {
        if (iccProfile == null || image.getType() != BufferedImage.TYPE_INT_RGB)
            return image;
        try {
            var profile = ICC_Profile.getInstance(iccProfile);
            if (profile.getColorSpaceType() != ColorSpace.TYPE_RGB)
                return image;
            var operation = new ColorConvertOp(new ICC_ColorSpace(profile), ColorSpace.getInstance(ColorSpace.CS_sRGB),
                    null);
            operation.filter(image.getRaster(), image.getRaster());
            return image;
        } catch (RuntimeException e) {
            return image; // the profile is damaged
        }
    }
}
