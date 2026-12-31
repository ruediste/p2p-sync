package com.github.ruediste.p2psync.photo;

import java.util.ArrayList;
import java.util.List;

/**
 * Compares a compressed photo with the original using a metric which imitates human
 * vision. 100 means identical. A port of SSIMULACRA 2.1 of
 * <a href="https://github.com/libjxl/libjxl/blob/v0.11.1/tools/ssimulacra2.cc">libjxl</a>.
 * <p>
 * An instance is meant for tiles of at most the given size. It reuses its memory, and
 * can only be used by one thread at a time.
 *
 * <pre>
 * Copyright (c) the JPEG XL Project Authors. All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * 3. Neither the name of the copyright holder nor the names of its
 *    contributors may be used to endorse or promote products derived from
 *    this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 * </pre>
 */
public final class PhotoSimilarity {
    private static final int SCALES = 6;
    private static final int MIN_SIZE = 8;
    private static final float C2 = 0.0009f;
    private static final float BIAS = 0.0037930732552754493f;
    private static final float BIAS_ROOT = (float) Math.cbrt(BIAS);
    /** The center and one side of the blur (sigma 1.5). */
    private static final float B0 = 0.2646211054881984f, B1 = 0.21292859201042205f, B2 = 0.10933537277746014f,
            B3 = 0.0360111146583642f, B4 = 0.00941436780965351f;
    private static final int RADIUS = 4;
    private static final float[] LINEAR = new float[256];
    /** By channel (X, Y, B), scale, norm (1, 4) and error (structure, ringing, blurring). */
    private static final double[] WEIGHTS = {
            0.0, 0.0007376606707406586, 0.0, 0.0, 0.0007793481682867309, 0.0,
            0.0, 0.0004371155730107379, 0.0, 1.1041726426657346, 0.00066284834129271, 0.00015231632783718752,
            0.0, 0.0016406437456599754, 0.0, 1.8422455520539298, 11.441172603757666, 0.0,
            0.0007989109436015163, 0.000176816438078653, 0.0, 1.8787594979546387, 10.94906990605142, 0.0,
            0.0007289346991508072, 0.9677937080626833, 0.0, 0.00014003424285435884, 0.9981766977854967, 0.00031949755934435053,
            0.0004550992113792063, 0.0, 0.0, 0.0013648766163243398, 0.0, 0.0,
            0.0, 0.0, 0.0, 7.466890328078848, 0.0, 17.445833984131262,
            0.0006235601634041466, 0.0, 0.0, 6.683678146179332, 0.00037724407979611296, 1.027889937768264,
            225.20515300849274, 0.0, 0.0, 19.213238186143016, 0.0011401524586618361, 0.001237755635509985,
            176.39317598450694, 0.0, 0.0, 24.43300999870476, 0.28520802612117757, 0.0004485436923833408,
            0.0, 0.0, 0.0, 34.77906344483772, 44.835625328877896, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0008680556573291698, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0005313191874358747, 0.0, 0.00016533814161379112, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0004179171803251336, 0.0017290828234722833, 0.0,
            0.0020827005846636437, 0.0, 0.0, 8.826982764996862, 23.19243343998926, 0.0,
            95.1080498811086, 0.9863978034400682, 0.9834382792465353, 0.0012286405048278493, 171.2667255897307, 0.9807858872435379,
            0.0, 0.0, 0.0, 0.0005130064588990679, 0.0, 0.00010854057858411537,
    };

    static {
        for (int i = 0; i < 256; i++) {
            double value = i / 255.0;
            LINEAR[i] = (float) (value <= 0.04045 ? value / 12.92 : Math.pow((value + 0.055) / 1.055, 2.4));
        }
    }

    private final int maxPixels;
    private final float[][] linear, xyb;
    private final float[] product, rows, mean, square, mixed, structure, edges;

    /** @param maxPixels of the tiles to be compared */
    public PhotoSimilarity(int maxPixels) {
        this.maxPixels = maxPixels;
        linear = new float[3][maxPixels];
        xyb = new float[3][maxPixels];
        product = new float[maxPixels];
        rows = new float[maxPixels];
        mean = new float[maxPixels];
        square = new float[maxPixels];
        mixed = new float[maxPixels];
        structure = new float[maxPixels];
        edges = new float[maxPixels];
    }

    /** A tile of the original, prepared for comparing it several times. Needs 48 bytes per pixel. */
    public static final class Original {
        private final int width, height;
        private final List<Scale> scales = new ArrayList<>();

        private Original(int width, int height) {
            this.width = width;
            this.height = height;
        }
    }

    /** By channel. */
    private record Scale(int width, int height, float[][] image, float[][] mean, float[][] square) {
    }

    /** The pixels are RGB values in sRGB, the highest byte is ignored. */
    public Original prepare(int[] pixels, int width, int height) {
        if (width * height > maxPixels)
            throw new IllegalArgumentException("Too large: " + width + " x " + height);
        var result = new Original(width, height);
        toLinear(pixels, width * height);
        for (int scale = 0; scale < SCALES && width >= MIN_SIZE && height >= MIN_SIZE; scale++) {
            if (scale > 0) {
                halve(width, height);
                width = (width + 1) / 2;
                height = (height + 1) / 2;
            }
            int count = width * height;
            var data = new Scale(width, height, new float[3][count], new float[3][count], new float[3][count]);
            toXyb(data.image, count);
            for (int c = 0; c < 3; c++) {
                blur(data.image[c], data.mean[c], width, height);
                blurProduct(data.image[c], data.image[c], data.square[c], width, height);
            }
            result.scales.add(data);
        }
        return result;
    }

    /** The score of the same tile after reducing the photo. */
    public double score(Original original, int[] reduced) {
        toLinear(reduced, original.width * original.height);
        double sum = 0;
        for (int scale = 0; scale < original.scales.size(); scale++) {
            var data = original.scales.get(scale);
            if (scale > 0)
                halve(original.scales.get(scale - 1).width, original.scales.get(scale - 1).height);
            toXyb(xyb, data.width * data.height);
            for (int c = 0; c < 3; c++)
                sum += compare(data, c, (c * SCALES + scale) * 6);
        }
        sum *= 0.9562382616834844;
        sum = 2.326765642916932 * sum - 0.020884521182843837 * sum * sum + 6.248496625763138e-05 * sum * sum * sum;
        return sum > 0 ? 100 - 10 * Math.pow(sum, 0.6276336467831387) : 100;
    }

    private void toLinear(int[] pixels, int count) {
        float[] r = linear[0], g = linear[1], b = linear[2];
        for (int i = 0; i < count; i++) {
            int pixel = pixels[i];
            r[i] = LINEAR[pixel >> 16 & 0xff];
            g[i] = LINEAR[pixel >> 8 & 0xff];
            b[i] = LINEAR[pixel & 0xff];
        }
    }

    /** In place, which works as each target is before the pixels still to be read. */
    private void halve(int width, int height) {
        int halfWidth = (width + 1) / 2, halfHeight = (height + 1) / 2;
        for (float[] plane : linear)
            for (int y = 0; y < halfHeight; y++) {
                int row0 = 2 * y * width, row1 = Math.min(2 * y + 1, height - 1) * width;
                for (int x = 0; x < halfWidth; x++) {
                    int x0 = 2 * x, x1 = Math.min(x0 + 1, width - 1);
                    plane[y * halfWidth + x] = 0.25f
                            * (plane[row0 + x0] + plane[row0 + x1] + plane[row1 + x0] + plane[row1 + x1]);
                }
            }
    }

    /** To the color space used by the metric, with all values between about 0 and 1. */
    private void toXyb(float[][] xyb, int count) {
        float[] red = linear[0], green = linear[1], blue = linear[2];
        float[] outX = xyb[0], outY = xyb[1], outB = xyb[2];
        for (int i = 0; i < count; i++) {
            float r = red[i], g = green[i], b = blue[i];
            float l = cubeRoot(0.30f * r + 0.622f * g + 0.078f * b + BIAS) - BIAS_ROOT;
            float m = cubeRoot(0.23f * r + 0.692f * g + 0.078f * b + BIAS) - BIAS_ROOT;
            float s = cubeRoot(0.24342268924547819f * r + 0.20476744424496821f * g + 0.5518098665095536f * b + BIAS)
                    - BIAS_ROOT;
            float y = 0.5f * (l + m);
            outX[i] = 0.5f * (l - m) * 14 + 0.42f;
            outB[i] = s - y + 0.55f;
            outY[i] = y + 0.01f;
        }
    }

    /** For positive values, faster than {@link Math#cbrt}. */
    private static float cubeRoot(float value) {
        float root = Float.intBitsToFloat(Float.floatToRawIntBits(value) / 3 + 0x2a5137a0);
        root -= (root - value / (root * root)) * (1 / 3f);
        root -= (root - value / (root * root)) * (1 / 3f);
        return root - (root - value / (root * root)) * (1 / 3f);
    }

    private double compare(Scale original, int channel, int weights) {
        int width = original.width, height = original.height, count = width * height;
        float[] image1 = original.image[channel], mean1 = original.mean[channel], square1 = original.square[channel];
        float[] image2 = xyb[channel];
        blur(image2, mean, width, height);
        blurProduct(image2, image2, square, width, height);
        blurProduct(image1, image2, mixed, width, height);

        // separate from adding them up, so the JVM can use vector instructions
        for (int i = 0; i < count; i++) {
            float mu1 = mean1[i], mu2 = mean[i], mu12 = mu1 * mu2;
            float luma = 1 - (mu1 - mu2) * (mu1 - mu2);
            float numerator = 2 * (mixed[i] - mu12) + C2;
            float denominator = square1[i] - mu1 * mu1 + (square[i] - mu2 * mu2) + C2;
            structure[i] = 1 - luma * numerator / denominator;
        }
        for (int i = 0; i < count; i++)
            edges[i] = (1 + Math.abs(image2[i] - mean[i])) / (1 + Math.abs(image1[i] - mean1[i])) - 1;

        double different = 0, different4 = 0, ringing = 0, ringing4 = 0, blurring = 0, blurring4 = 0;
        for (int i = 0; i < count; i++) {
            double error = Math.max(structure[i], 0);
            different += error;
            different4 += power4(error);
            double edge = edges[i], power = power4(edge);
            if (edge > 0) {
                ringing += edge;
                ringing4 += power;
            } else {
                blurring -= edge;
                blurring4 += power;
            }
        }
        return WEIGHTS[weights] * different / count + WEIGHTS[weights + 1] * ringing / count
                + WEIGHTS[weights + 2] * blurring / count + WEIGHTS[weights + 3] * root4(different4 / count)
                + WEIGHTS[weights + 4] * root4(ringing4 / count) + WEIGHTS[weights + 5] * root4(blurring4 / count);
    }

    private static double power4(double value) {
        return value * value * value * value;
    }

    private static double root4(double value) {
        return Math.sqrt(Math.sqrt(value));
    }

    private void blurProduct(float[] a, float[] b, float[] out, int width, int height) {
        for (int i = 0; i < width * height; i++)
            product[i] = a[i] * b[i];
        blur(product, out, width, height);
    }

    /** Pixels outside of the image count as zero, as in the reference implementation. */
    private void blur(float[] in, float[] out, int width, int height) {
        for (int y = 0; y < height; y++) {
            int row = y * width;
            for (int x = 0; x < Math.min(RADIUS, width); x++)
                rows[row + x] = blurBorder(in, row, 1, x, width);
            for (int i = row + RADIUS; i < row + width - RADIUS; i++)
                rows[i] = B0 * in[i] + B1 * (in[i - 1] + in[i + 1]) + B2 * (in[i - 2] + in[i + 2])
                        + B3 * (in[i - 3] + in[i + 3]) + B4 * (in[i - 4] + in[i + 4]);
            for (int x = Math.max(RADIUS, width - RADIUS); x < width; x++)
                rows[row + x] = blurBorder(in, row, 1, x, width);
        }
        for (int y = 0; y < height; y++) {
            int row = y * width;
            if (y < RADIUS || y >= height - RADIUS) {
                for (int x = 0; x < width; x++)
                    out[row + x] = blurBorder(rows, x, width, y, height);
                continue;
            }
            int w2 = 2 * width, w3 = 3 * width, w4 = 4 * width;
            for (int i = row; i < row + width; i++)
                out[i] = B0 * rows[i] + B1 * (rows[i - width] + rows[i + width]) + B2 * (rows[i - w2] + rows[i + w2])
                        + B3 * (rows[i - w3] + rows[i + w3]) + B4 * (rows[i - w4] + rows[i + w4]);
        }
    }

    private static float blurBorder(float[] in, int offset, int step, int position, int size) {
        float sum = B0 * in[offset + position * step];
        for (int k = 1; k <= RADIUS; k++) {
            float weight = k == 1 ? B1 : k == 2 ? B2 : k == 3 ? B3 : B4;
            if (position >= k)
                sum += weight * in[offset + (position - k) * step];
            if (position + k < size)
                sum += weight * in[offset + (position + k) * step];
        }
        return sum;
    }
}
