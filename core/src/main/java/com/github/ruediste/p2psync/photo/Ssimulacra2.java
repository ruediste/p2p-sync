package com.github.ruediste.p2psync.photo;

import java.util.Arrays;

/**
 * SSIMULACRA 2, a metric imitating human vision. It compares a photo with the
 * original: 100 means identical. At normal viewing distance, an average person
 * does not notice a difference from 80 on side by side, and from 85 on when
 * switching between the images.
 *
 * <p>
 * Port of the reference implementation in libjxl, version 0.11.1, which is
 * <i>Copyright (c) the JPEG XL Project Authors</i> and available under the BSD
 * 3-Clause license, see <code>META-INF/LICENSE.libjxl</code>.
 *
 * <p>
 * Only for images of at least 128 x 128 pixels, the scores are those of the
 * reference implementation: it assigns the weights to the wrong scales for smaller
 * ones. The remaining differences are its rounding errors, up to about two points
 * for scores above 80.
 *
 * <p>
 * An instance contains the buffers for one size of images, so it can be reused,
 * but only by one thread at a time. With the size of a tile, 512 x 512 pixels, it
 * requires about 20 MB, and each prepared image 6 MB.
 */
public final class Ssimulacra2 {
    private static final int SCALES = 6;
    private static final int MIN_SIZE = 8;
    private static final float C2 = 0.0009f;

    /**
     * For each color component and scale: the weights of the mean of the structural
     * difference, of added edges and of lost edges, and those of their 4-norms.
     */
    private static final double[] WEIGHTS = {
            // X
            0.0, 0.0007376606707406586, 0.0, 0.0, 0.0007793481682867309, 0.0,
            0.0, 0.0004371155730107379, 0.0, 1.1041726426657346, 0.00066284834129271, 0.00015231632783718752,
            0.0, 0.0016406437456599754, 0.0, 1.8422455520539298, 11.441172603757666, 0.0,
            0.0007989109436015163, 0.000176816438078653, 0.0, 1.8787594979546387, 10.94906990605142, 0.0,
            0.0007289346991508072, 0.9677937080626833, 0.0, 0.00014003424285435884, 0.9981766977854967, 0.00031949755934435053,
            0.0004550992113792063, 0.0, 0.0, 0.0013648766163243398, 0.0, 0.0,
            // Y
            0.0, 0.0, 0.0, 7.466890328078848, 0.0, 17.445833984131262,
            0.0006235601634041466, 0.0, 0.0, 6.683678146179332, 0.00037724407979611296, 1.027889937768264,
            225.20515300849274, 0.0, 0.0, 19.213238186143016, 0.0011401524586618361, 0.001237755635509985,
            176.39317598450694, 0.0, 0.0, 24.43300999870476, 0.28520802612117757, 0.0004485436923833408,
            0.0, 0.0, 0.0, 34.77906344483772, 44.835625328877896, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
            // B (B - Y)
            0.0, 0.0008680556573291698, 0.0, 0.0, 0.0, 0.0,
            0.0, 0.0005313191874358747, 0.0, 0.00016533814161379112, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0004179171803251336, 0.0017290828234722833, 0.0,
            0.0020827005846636437, 0.0, 0.0, 8.826982764996862, 23.19243343998926, 0.0,
            95.1080498811086, 0.9863978034400682, 0.9834382792465353, 0.0012286405048278493, 171.2667255897307, 0.9807858872435379,
            0.0, 0.0, 0.0, 0.0005130064588990679, 0.0, 0.00010854057858411537,
    };

    /**
     * If the weights of a color component and scale have a smaller sum, they are ignored. This changes the score by less
     * than 0.01, but omits two of three components for the full resolution, which takes most of the time.
     */
    private static final double NEGLIGIBLE = 0.002;

    private static boolean isUsed(int scale, int component) {
        double sum = 0;
        for (int i = 0; i < 6; i++)
            sum += WEIGHTS[(component * SCALES + scale) * 6 + i];
        return sum >= NEGLIGIBLE;
    }

    /** The value of sRGB as linear light. */
    private static final float[] LINEAR = new float[256];
    static {
        for (int i = 0; i < 256; i++) {
            double value = i / 255.0;
            LINEAR[i] = (float) (value <= 0.04045 ? value / 12.92 : Math.pow((value + 0.055) / 1.055, 2.4));
        }
    }

    private static final float OPSIN_BIAS = 0.0037930732552754493f;
    private static final float OPSIN_BIAS_ROOT = (float) Math.cbrt(OPSIN_BIAS);

    /** One scale of an image. The arrays of components which are not used are null. */
    private static final class Scale {
        final int width;
        final int height;
        /** The components of the color space XYB. */
        final float[][] xyb = new float[3][];
        final float[][] mean = new float[3][];
        /** The blurred square of the components. */
        final float[][] square = new float[3][];

        Scale(int index, int width, int height) {
            this.width = width;
            this.height = height;
            for (int c = 0; c < 3; c++)
                if (isUsed(index, c)) {
                    xyb[c] = new float[width * height];
                    mean[c] = new float[width * height];
                    square[c] = new float[width * height];
                }
        }
    }

    /** An image prepared for the comparison. */
    public static final class Prepared {
        private final int width;
        private final int height;
        private final Scale[] scales;

        private Prepared(int width, int height) {
            this.width = width;
            this.height = height;
            var result = new Scale[SCALES];
            int count = 0;
            for (int w = width, h = height; count < SCALES; w = (w + 1) / 2, h = (h + 1) / 2) {
                result[count] = new Scale(count, w, h);
                count++;
                if (w < MIN_SIZE || h < MIN_SIZE)
                    break;
            }
            scales = Arrays.copyOf(result, count);
        }
    }

    private final int width;
    private final int height;
    private final Prepared original;
    private final Prepared candidate;
    /** Linear light. Halved in place for each scale. */
    private final float[][] linear;
    private final float[] product;
    private final float[] productBlurred;
    private final GaussianBlur blur;

    public Ssimulacra2(int width, int height) {
        if (width < MIN_SIZE || height < MIN_SIZE)
            throw new IllegalArgumentException("The image is too small: " + width + " x " + height);
        this.width = width;
        this.height = height;
        original = new Prepared(width, height);
        candidate = new Prepared(width, height);
        linear = new float[3][width * height];
        product = new float[width * height];
        productBlurred = new float[width * height];
        blur = new GaussianBlur(width, height);
    }

    /** Prepares the original, which can then be compared with several candidates. */
    public Prepared prepare(PixelImage original) {
        var result = new Prepared(width, height);
        prepare(original, result);
        return result;
    }

    public double score(PixelImage original, PixelImage image) {
        prepare(original, this.original);
        return score(this.original, image);
    }

    public double score(Prepared original, PixelImage image) {
        if (original.width != width || original.height != height)
            throw new IllegalArgumentException("The original has another size");
        prepare(image, candidate);
        double sum = 0;
        for (int i = 0; i < original.scales.length; i++)
            for (int c = 0; c < 3; c++)
                if (original.scales[i].xyb[c] != null)
                    sum += compare(original.scales[i], candidate.scales[i], c, (c * SCALES + i) * 6);

        sum *= 0.9562382616834844;
        sum = 2.326765642916932 * sum - 0.020884521182843837 * sum * sum + 6.248496625763138e-05 * sum * sum * sum;
        return sum > 0 ? 100 - 10 * Math.pow(sum, 0.6276336467831387) : 100;
    }

    private void prepare(PixelImage image, Prepared result) {
        if (image.width() != width || image.height() != height)
            throw new IllegalArgumentException("Expected an image of " + width + " x " + height + " pixels");
        float[] red = linear[0], green = linear[1], blue = linear[2];
        int[] pixels = image.pixels();
        for (int i = 0; i < pixels.length; i++) {
            int pixel = pixels[i];
            red[i] = LINEAR[pixel >> 16 & 0xff];
            green[i] = LINEAR[pixel >> 8 & 0xff];
            blue[i] = LINEAR[pixel & 0xff];
        }
        for (int i = 0; i < result.scales.length; i++) {
            var scale = result.scales[i];
            if (i > 0)
                for (float[] component : linear)
                    halve(component, result.scales[i - 1], scale);
            toXyb(linear, scale);
            for (int c = 0; c < 3; c++) {
                if (scale.xyb[c] == null)
                    continue;
                blur.apply(scale.xyb[c], scale.mean[c], scale.width, scale.height);
                multiply(scale.xyb[c], scale.xyb[c], scale.width * scale.height);
                blur.apply(product, scale.square[c], scale.width, scale.height);
            }
        }
    }

    private void multiply(float[] a, float[] b, int count) {
        for (int i = 0; i < count; i++)
            product[i] = a[i] * b[i];
    }

    /** In place, as the values written are never read afterwards. */
    private static void halve(float[] values, Scale from, Scale to) {
        for (int y = 0; y < to.height; y++) {
            int row1 = 2 * y * from.width, row2 = Math.min(2 * y + 1, from.height - 1) * from.width;
            for (int x = 0; x < to.width; x++) {
                int x1 = 2 * x, x2 = Math.min(2 * x + 1, from.width - 1);
                values[y * to.width + x] = (values[row1 + x1] + values[row1 + x2] + values[row2 + x1] + values[row2 + x2]) * 0.25f;
            }
        }
    }

    /** To the color space XYB, moved to the range 0 to 1. */
    private static void toXyb(float[][] linear, Scale scale) {
        float[] red = linear[0], green = linear[1], blue = linear[2];
        float[] outX = scale.xyb[0], outY = scale.xyb[1], outB = scale.xyb[2];
        int count = scale.width * scale.height;
        if (outX == null && outB == null) {
            for (int i = 0; outY != null && i < count; i++) {
                float r = red[i], g = green[i], b = blue[i];
                float l = cubeRoot(0.30f * r + 0.622f * g + 0.078f * b + OPSIN_BIAS) - OPSIN_BIAS_ROOT;
                float m = cubeRoot(0.23f * r + 0.692f * g + 0.078f * b + OPSIN_BIAS) - OPSIN_BIAS_ROOT;
                outY[i] = 0.5f * (l + m) + 0.01f;
            }
            return;
        }
        for (int i = 0; i < count; i++) {
            float r = red[i], g = green[i], b = blue[i];
            float l = cubeRoot(0.30f * r + 0.622f * g + 0.078f * b + OPSIN_BIAS) - OPSIN_BIAS_ROOT;
            float m = cubeRoot(0.23f * r + 0.692f * g + 0.078f * b + OPSIN_BIAS) - OPSIN_BIAS_ROOT;
            float s = cubeRoot(0.24342268924547819f * r + 0.20476744424496821f * g + 0.55180986650955360f * b + OPSIN_BIAS)
                    - OPSIN_BIAS_ROOT;
            float x = 0.5f * (l - m), y = 0.5f * (l + m);
            if (outX != null)
                outX[i] = x * 14f + 0.42f;
            if (outY != null)
                outY[i] = y + 0.01f;
            if (outB != null)
                outB[i] = s - y + 0.55f;
        }
    }

    /** Only for positive values. Much faster than Math.cbrt, and exact enough. */
    static float cubeRoot(float value) {
        float root = Float.intBitsToFloat(Float.floatToRawIntBits(value) / 3 + 0x2a5137a0);
        root = (2 * root + value / (root * root)) * (1 / 3f);
        root = (2 * root + value / (root * root)) * (1 / 3f);
        return (2 * root + value / (root * root)) * (1 / 3f);
    }

    /** The weighted sum of the differences of one color component. */
    private double compare(Scale original, Scale image, int c, int weights) {
        double result = 0;
        int count = original.width * original.height;
        if (WEIGHTS[weights] != 0 || WEIGHTS[weights + 3] != 0) {
            multiply(original.xyb[c], image.xyb[c], count);
            blur.apply(product, productBlurred, original.width, original.height);
            result += structure(original.mean[c], image.mean[c], original.square[c], image.square[c], count, WEIGHTS[weights],
                    WEIGHTS[weights + 3]);
        }
        if (WEIGHTS[weights + 1] != 0 || WEIGHTS[weights + 2] != 0 || WEIGHTS[weights + 4] != 0 || WEIGHTS[weights + 5] != 0)
            result += edges(original.xyb[c], original.mean[c], image.xyb[c], image.mean[c], count, weights);
        return result;
    }

    private double structure(float[] mean1, float[] mean2, float[] square1, float[] square2, int count, double weightMean,
            double weightNorm) {
        double sum = 0, sum4 = 0;
        for (int i = 0; i < count; i++) {
            float m1 = mean1[i], m2 = mean2[i];
            float numeratorMean = 1f - (m1 - m2) * (m1 - m2);
            float numerator = 2 * (productBlurred[i] - m1 * m2) + C2;
            float denominator = (square1[i] - m1 * m1) + (square2[i] - m2 * m2) + C2;
            double difference = Math.max(1.0 - numeratorMean * numerator / denominator, 0.0);
            sum += difference;
            sum4 += difference * difference * (difference * difference);
        }
        return weightMean * (sum / count) + weightNorm * Math.sqrt(Math.sqrt(sum4 / count));
    }

    private static double edges(float[] image1, float[] mean1, float[] image2, float[] mean2, int count, int weights) {
        double added = 0, added4 = 0, lost = 0, lost4 = 0;
        for (int i = 0; i < count; i++) {
            double difference = (1.0 + Math.abs(image2[i] - mean2[i])) / (1.0 + Math.abs(image1[i] - mean1[i])) - 1.0;
            double square = difference * difference;
            if (difference > 0) {
                added += difference;
                added4 += square * square;
            } else {
                lost -= difference;
                lost4 += square * square;
            }
        }
        return WEIGHTS[weights + 1] * (added / count) + WEIGHTS[weights + 2] * (lost / count)
                + WEIGHTS[weights + 4] * Math.sqrt(Math.sqrt(added4 / count))
                + WEIGHTS[weights + 5] * Math.sqrt(Math.sqrt(lost4 / count));
    }
}
