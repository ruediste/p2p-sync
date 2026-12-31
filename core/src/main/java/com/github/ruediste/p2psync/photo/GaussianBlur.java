package com.github.ruediste.p2psync.photo;

import java.util.Arrays;

/**
 * Blurs an image with a standard deviation of 1.5 pixels. Pixels outside of the
 * image count as zero.
 *
 * <p>
 * It is the same filter as in libjxl, version 0.11.1 (Copyright (c) the JPEG XL
 * Project Authors, BSD 3-Clause license), with which {@link Ssimulacra2} was
 * tuned. It is based on <i>Charalampidis: Recursive Implementation of the Gaussian
 * Filter Using Truncated Cosine Functions</i>. The numbers in the comments are
 * those of the formulas. libjxl calculates it recursively. The filter is short, so
 * it is applied directly here: otherwise, the rounding errors accumulate and
 * change scores above 80 by up to two points.
 */
final class GaussianBlur {
    private static final double SIGMA = 1.5;
    private static final int RADIUS = (int) Math.round(3.2795 * SIGMA + 0.2546); // (57)
    /** The weights of the pixel itself, and of those at the distance of 1, 2, ... */
    private static final float[] WEIGHTS = new float[RADIUS];
    static {
        double[] omega = new double[3], p = new double[3], r = new double[3], rho = new double[3];
        for (int i = 0; i < 3; i++) {
            omega[i] = (2 * i + 1) * Math.PI / (2.0 * RADIUS); // table I
            int sign = i == 1 ? -1 : 1;
            p[i] = sign / Math.tan(0.5 * omega[i]); // (37)
            r[i] = sign * p[i] * p[i] / Math.sin(omega[i]); // (44)
            rho[i] = Math.exp(-0.5 * SIGMA * SIGMA * omega[i] * omega[i]) / RADIUS; // (50)
        }
        double d13 = p[0] * r[1] - r[0] * p[1]; // (52)
        double zeta15 = (p[1] * r[2] - r[1] * p[2]) / d13;
        double zeta35 = (p[2] * r[0] - r[2] * p[0]) / d13;
        double[][] a = { p, r, { zeta15, zeta35, 1 } }; // (56)
        double[] gamma = { 1, RADIUS * RADIUS - SIGMA * SIGMA, zeta15 * rho[0] + zeta35 * rho[1] + rho[2] }; // (55)
        double determinant = determinant(a);
        for (int i = 0; i < 3; i++) {
            double[][] replaced = { a[0].clone(), a[1].clone(), a[2].clone() };
            for (int row = 0; row < 3; row++)
                replaced[row][i] = gamma[row];
            double beta = determinant(replaced) / determinant; // (53)
            // the sum of the three filters, which are truncated cosine functions
            for (int distance = 0; distance < RADIUS; distance++)
                WEIGHTS[distance] += (float) (beta * Math.cos(omega[i] * distance));
        }
    }

    private static double determinant(double[][] m) {
        return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
                + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
    }

    private final float[] horizontal;
    private final float[] padded;
    private final float[] zero;

    /** Creates the buffers for images up to this size. */
    GaussianBlur(int maxWidth, int maxHeight) {
        horizontal = new float[maxWidth * maxHeight];
        padded = new float[maxWidth + 2 * RADIUS];
        zero = new float[maxWidth];
    }

    void apply(float[] in, float[] out, int width, int height) {
        for (int y = 0; y < height; y++) {
            Arrays.fill(padded, 0);
            System.arraycopy(in, y * width, padded, RADIUS, width);
            start(padded, RADIUS, horizontal, y * width, width, WEIGHTS[0]);
            for (int d = 1; d < RADIUS; d++)
                add(padded, RADIUS - d, padded, RADIUS + d, horizontal, y * width, width, WEIGHTS[d]);
        }
        for (int y = 0; y < height; y++) {
            start(horizontal, y * width, out, y * width, width, WEIGHTS[0]);
            for (int d = 1; d < RADIUS; d++) {
                boolean above = y - d >= 0, below = y + d < height;
                add(above ? horizontal : zero, above ? (y - d) * width : 0, below ? horizontal : zero,
                        below ? (y + d) * width : 0, out, y * width, width, WEIGHTS[d]);
            }
        }
    }

    // Separate methods with simple loops, so the compiler can use vector instructions

    private static void start(float[] in, int offset, float[] out, int outOffset, int width, float weight) {
        for (int x = 0; x < width; x++)
            out[outOffset + x] = weight * in[offset + x];
    }

    private static void add(float[] a, int aOffset, float[] b, int bOffset, float[] out, int outOffset, int width,
            float weight) {
        for (int x = 0; x < width; x++)
            out[outOffset + x] += weight * (a[aOffset + x] + b[bOffset + x]);
    }
}
