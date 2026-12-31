/*
 * The encoders of the prototype: JPEG by jpegli and AVIF by libaom. Used by the desktop with the foreign function API,
 * and by the debug version of the app with encoders_jni.c. Pixels are RGBA with 8 bits each, alpha is ignored.
 *
 * All functions return the size of the result, or -1 if it failed. The caller has to release *out using encoders_free.
 */
#include <avif/avif.h>
#include <setjmp.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "jpegli_encode.h"

struct error_handler {
    struct jpeg_error_mgr base;
    jmp_buf target;
};

static void fail(j_common_ptr info) { longjmp(((struct error_handler*)info->err)->target, 1); }
static void silent(j_common_ptr info) { (void)info; }

int64_t encoders_jpeg(const uint8_t* rgba, int32_t width, int32_t height, int32_t stride, int32_t quality, int32_t full_color,
                      uint8_t** out) {
    struct jpeg_compress_struct c;
    struct error_handler errors;
    unsigned long size = 0;
    uint8_t* volatile row = NULL;
    *out = NULL;
    c.err = jpegli_std_error(&errors.base);
    errors.base.error_exit = fail;
    errors.base.output_message = silent;
    if (setjmp(errors.target)) {
        jpegli_destroy_compress(&c);
        free(row);
        free(*out);
        *out = NULL;
        return -1;
    }
    jpegli_create_compress(&c);
    jpegli_mem_dest(&c, out, &size);
    c.image_width = width;
    c.image_height = height;
    c.input_components = 3;
    c.in_color_space = JCS_RGB;
    jpegli_set_defaults(&c);
    jpegli_set_quality(&c, quality, TRUE);
    c.comp_info[0].h_samp_factor = c.comp_info[0].v_samp_factor = full_color ? 1 : 2;
    row = malloc((size_t)width * 3);
    if (!row) longjmp(errors.target, 1);
    jpegli_start_compress(&c, TRUE);
    while (c.next_scanline < c.image_height) {
        const uint8_t* in = rgba + (size_t)c.next_scanline * stride;
        for (int x = 0; x < width; x++) {
            row[x * 3] = in[x * 4];
            row[x * 3 + 1] = in[x * 4 + 1];
            row[x * 3 + 2] = in[x * 4 + 2];
        }
        JSAMPROW rows = (JSAMPROW)row;
        jpegli_write_scanlines(&c, &rows, 1);
    }
    jpegli_finish_compress(&c);
    jpegli_destroy_compress(&c);
    free(row);
    return (int64_t)size;
}

/* The metadata is optional. The orientation in EXIF is also written the way AVIF defines it. */
int64_t encoders_avif(const uint8_t* rgba, int32_t width, int32_t height, int32_t stride, int32_t quality, int32_t full_color,
                      int32_t speed, int32_t threads, const uint8_t* exif, int32_t exif_size, const uint8_t* xmp, int32_t xmp_size,
                      const uint8_t* profile, int32_t profile_size, uint8_t** out) {
    avifRWData data = AVIF_DATA_EMPTY;
    avifEncoder* encoder = avifEncoderCreate();
    avifImage* image = avifImageCreate(width, height, 8, full_color ? AVIF_PIXEL_FORMAT_YUV444 : AVIF_PIXEL_FORMAT_YUV420);
    avifResult result = encoder && image ? AVIF_RESULT_OK : AVIF_RESULT_OUT_OF_MEMORY;
    *out = NULL;
    if (result == AVIF_RESULT_OK) {
        image->yuvRange = AVIF_RANGE_FULL;
        image->matrixCoefficients = AVIF_MATRIX_COEFFICIENTS_BT601;
        if (profile_size > 0)
            result = avifImageSetProfileICC(image, profile, profile_size);
        else {
            image->colorPrimaries = AVIF_COLOR_PRIMARIES_BT709;
            image->transferCharacteristics = AVIF_TRANSFER_CHARACTERISTICS_SRGB;
        }
    }
    if (result == AVIF_RESULT_OK && exif_size > 0) result = avifImageSetMetadataExif(image, exif, exif_size);
    if (result == AVIF_RESULT_OK && xmp_size > 0) result = avifImageSetMetadataXMP(image, xmp, xmp_size);
    if (result == AVIF_RESULT_OK) {
        avifRGBImage rgb;
        avifRGBImageSetDefaults(&rgb, image);
        rgb.format = AVIF_RGB_FORMAT_RGBA;
        rgb.ignoreAlpha = AVIF_TRUE;
        rgb.pixels = (uint8_t*)rgba;
        rgb.rowBytes = stride;
        result = avifImageRGBToYUV(image, &rgb);
    }
    if (result == AVIF_RESULT_OK) {
        encoder->quality = quality;
        encoder->speed = speed;
        encoder->maxThreads = threads;
        encoder->autoTiling = AVIF_TRUE;
        encoder->codecChoice = AVIF_CODEC_CHOICE_AOM;
        result = avifEncoderWrite(encoder, image, &data);
    }
    if (image) avifImageDestroy(image);
    if (encoder) avifEncoderDestroy(encoder);
    if (result != AVIF_RESULT_OK) {
        fprintf(stderr, "AVIF: %s\n", avifResultToString(result));
        avifRWDataFree(&data);
        return -1;
    }
    *out = data.data;
    return (int64_t)data.size;
}

/* rgba has to be of the size of the image. Only used by the desktop, Android has a decoder. Returns 0 if successful */
int32_t encoders_decode_avif(const uint8_t* data, int64_t size, uint8_t* rgba, int32_t width, int32_t height) {
    avifDecoder* decoder = avifDecoderCreate();
    avifImage* image = avifImageCreateEmpty();
    int32_t failed = 1;
    if (decoder && image) {
        decoder->maxThreads = 4;
        decoder->ignoreExif = decoder->ignoreXMP = AVIF_TRUE;
        if (avifDecoderReadMemory(decoder, image, data, size) == AVIF_RESULT_OK && (int32_t)image->width == width &&
            (int32_t)image->height == height) {
            avifRGBImage rgb;
            avifRGBImageSetDefaults(&rgb, image);
            rgb.format = AVIF_RGB_FORMAT_RGBA;
            rgb.depth = 8;
            rgb.pixels = rgba;
            rgb.rowBytes = width * 4;
            failed = avifImageYUVToRGB(image, &rgb) != AVIF_RESULT_OK;
        }
    }
    if (image) avifImageDestroy(image);
    if (decoder) avifDecoderDestroy(decoder);
    return failed;
}

/* The memory of both libraries is allocated by malloc */
void encoders_free(uint8_t* data) { free(data); }
