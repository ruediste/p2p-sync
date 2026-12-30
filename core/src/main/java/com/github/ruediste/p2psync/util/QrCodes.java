package com.github.ruediste.p2psync.util;

import java.util.Map;
import java.util.Optional;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.EncodeHintType;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

/** Creates QR codes, and finds them in images. */
public final class QrCodes {
    /** The empty border around the code required by the standard. */
    private static final int MARGIN = 4;

    private QrCodes() {
    }

    /**
     * Creates a code, including the empty border.
     *
     * @return the modules of the square code by row and column, true if dark
     */
    public static boolean[][] create(String content) {
        BitMatrix matrix;
        try {
            // the size is increased to the smallest possible one
            matrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0,
                    Map.of(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M, EncodeHintType.MARGIN, MARGIN));
        } catch (WriterException e) {
            throw new IllegalStateException("The QR code could not be created", e);
        }
        var result = new boolean[matrix.getHeight()][matrix.getWidth()];
        for (int y = 0; y < result.length; y++) {
            for (int x = 0; x < result[y].length; x++)
                result[y][x] = matrix.get(x, y);
        }
        return result;
    }

    /**
     * Searches a QR code in an image.
     *
     * @param luminance the brightness of the pixels, one byte each
     * @param rowStride the distance between the beginnings of two rows
     * @return the content of the code, empty if there is none
     */
    public static Optional<String> scan(byte[] luminance, int rowStride, int width, int height) {
        var source = new PlanarYUVLuminanceSource(luminance, rowStride, height, 0, 0, width, height, false);
        try {
            return Optional.of(new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source)),
                    Map.of(DecodeHintType.TRY_HARDER, true)).getText());
        } catch (ReaderException e) {
            return Optional.empty();
        }
    }
}
