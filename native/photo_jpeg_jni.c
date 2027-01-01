/* Makes the encoder available to the class PhotoEncoder of the Android app */
#include <android/bitmap.h>
#include <jni.h>
#include <stdint.h>

int64_t photo_jpeg_encode(const uint8_t*, int32_t, int32_t, int32_t, int32_t, uint8_t**);
void photo_jpeg_free(uint8_t*);

/* The bitmap needs the format ARGB_8888. Returns NULL if it cannot be encoded */
JNIEXPORT jbyteArray JNICALL Java_io_github_ruediste_p2psync_platform_PhotoEncoder_encode(JNIEnv* env, jobject self, jobject bitmap,
                                                                                         jint quality) {
    AndroidBitmapInfo info;
    void* pixels;
    uint8_t* data;
    (void)self;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        AndroidBitmap_lockPixels(env, bitmap, &pixels) != 0)
        return NULL;
    int64_t size = photo_jpeg_encode(pixels, (int32_t)info.width, (int32_t)info.height, (int32_t)info.stride, quality, &data);
    AndroidBitmap_unlockPixels(env, bitmap);
    if (size < 0) return NULL;
    jbyteArray result = size > INT32_MAX ? NULL : (*env)->NewByteArray(env, (jsize)size);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, (jsize)size, (const jbyte*)data);
    photo_jpeg_free(data);
    return result;
}
