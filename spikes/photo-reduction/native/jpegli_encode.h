/* lib/jpegli/encode.h uses C++ headers, but its functions can be used by C */
#include <stdio.h>
#include "jpeglib.h"
struct jpeg_error_mgr* jpegli_std_error(struct jpeg_error_mgr* err);
void jpegli_CreateCompress(j_compress_ptr cinfo, int version, size_t structsize);
#define jpegli_create_compress(cinfo) jpegli_CreateCompress((cinfo), JPEG_LIB_VERSION, sizeof(struct jpeg_compress_struct))
void jpegli_mem_dest(j_compress_ptr cinfo, unsigned char** outbuffer, unsigned long* outsize);
void jpegli_set_defaults(j_compress_ptr cinfo);
void jpegli_set_quality(j_compress_ptr cinfo, int quality, boolean force_baseline);
void jpegli_start_compress(j_compress_ptr cinfo, boolean write_all_tables);
JDIMENSION jpegli_write_scanlines(j_compress_ptr cinfo, JSAMPARRAY scanlines, JDIMENSION num_lines);
void jpegli_finish_compress(j_compress_ptr cinfo);
void jpegli_destroy_compress(j_compress_ptr cinfo);
