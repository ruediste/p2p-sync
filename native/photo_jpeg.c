/* Encodes photos as JPEG using mozjpeg. Used by the Android app and by the desktop application. */
#include <setjmp.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>

#include "jpeglib.h"

#define EXPORT __attribute__((visibility("default")))

struct error_handler {
    struct jpeg_error_mgr base;
    jmp_buf target;
};

static void fail(j_common_ptr info) { longjmp(((struct error_handler*)info->err)->target, 1); }
static void silent(j_common_ptr info) { (void)info; }

/*
 * The colors have half of the resolution (4:2:0).
 *
 * rgba:   4 bytes per pixel, the last one is ignored
 * stride: the number of bytes from one row to the next one
 * out:    receives the file, which has to be released by photo_jpeg_free
 *
 * Returns the size of the file, or -1 if it could not be created, for example without enough memory.
 */
EXPORT int64_t photo_jpeg_encode(const uint8_t* rgba, int32_t width, int32_t height, int32_t stride, int32_t quality, uint8_t** out) {
    struct jpeg_compress_struct c;
    struct error_handler errors;
    unsigned long size = 0;
    uint8_t* volatile row = NULL;
    *out = NULL;
    c.err = jpeg_std_error(&errors.base);
    errors.base.error_exit = fail;
    errors.base.output_message = silent;
    if (setjmp(errors.target)) {
        jpeg_destroy_compress(&c);
        free(row);
        free(*out);
        *out = NULL;
        return -1;
    }
    jpeg_create_compress(&c);
    jpeg_mem_dest(&c, out, &size);
    c.image_width = width;
    c.image_height = height;
    c.input_components = 3;
    c.in_color_space = JCS_RGB;
    jpeg_set_defaults(&c);
    jpeg_set_quality(&c, quality, TRUE);
    c.comp_info[0].h_samp_factor = c.comp_info[0].v_samp_factor = 2;
    row = malloc((size_t)width * 3);
    if (!row) longjmp(errors.target, 1);
    jpeg_start_compress(&c, TRUE);
    while (c.next_scanline < c.image_height) {
        const uint8_t* in = rgba + (size_t)c.next_scanline * stride;
        for (int32_t x = 0; x < width; x++) {
            row[x * 3] = in[x * 4];
            row[x * 3 + 1] = in[x * 4 + 1];
            row[x * 3 + 2] = in[x * 4 + 2];
        }
        JSAMPROW rows = (JSAMPROW)row;
        jpeg_write_scanlines(&c, &rows, 1);
    }
    jpeg_finish_compress(&c);
    jpeg_destroy_compress(&c);
    free(row);
    return (int64_t)size;
}

EXPORT void photo_jpeg_free(uint8_t* data) { free(data); }
