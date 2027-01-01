/* Encodes interleaved 8 bit RGB to JPEG. Compiled once for jpegli and once for mozjpeg, for encoders.py. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#ifdef JPEGLI
#include "lib/jpegli/encode.h"
#define F(name) jpegli_##name
#undef jpeg_create_compress
#define CREATE(c) jpegli_create_compress(c)
#else
#include "jpeglib.h"
#define F(name) jpeg_##name
#define CREATE(c) jpeg_create_compress(c)
#endif

#ifdef __cplusplus
extern "C" {
#endif
/* subsampling: 420, 422 or 444. Returns the size, the caller has to free *out */
long encode_jpeg(const uint8_t* rgb, int w, int h, int quality, int subsampling, uint8_t** out) {
  struct jpeg_compress_struct c;
  struct jpeg_error_mgr err;
  unsigned long size = 0;
  *out = NULL;
  c.err = F(std_error)(&err);
  CREATE(&c);
  F(mem_dest)(&c, out, &size);
  c.image_width = w;
  c.image_height = h;
  c.input_components = 3;
  c.in_color_space = JCS_RGB;
  F(set_defaults)(&c);
  F(set_quality)(&c, quality, TRUE);
  c.comp_info[0].h_samp_factor = subsampling == 444 ? 1 : 2;
  c.comp_info[0].v_samp_factor = subsampling == 420 ? 2 : 1;
  F(start_compress)(&c, TRUE);
  while (c.next_scanline < c.image_height) {
    JSAMPROW row = (JSAMPROW)(rgb + (size_t)c.next_scanline * w * 3);
    F(write_scanlines)(&c, &row, 1);
  }
  F(finish_compress)(&c);
  F(destroy_compress)(&c);
  return (long)size;
}
void free_jpeg(uint8_t* p) { free(p); }
#ifdef __cplusplus
}
#endif
