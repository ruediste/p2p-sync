/* Makes the encoders available to the class PhotoEncoders of the debug version of the app */
#include <android/bitmap.h>
#include <jni.h>
#include <stdint.h>

int64_t encoders_jpegli(const uint8_t*, int32_t, int32_t, int32_t, int32_t, int32_t, uint8_t**);
int64_t encoders_mozjpeg(const uint8_t*, int32_t, int32_t, int32_t, int32_t, int32_t, uint8_t**);
int64_t encoders_avif(const uint8_t*, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, int32_t, const uint8_t*, int32_t,
                      const uint8_t*, int32_t, const uint8_t*, int32_t, uint8_t**);
int32_t encoders_decode_avif(const uint8_t*, int64_t, uint8_t*, int32_t, int32_t);
void encoders_free(uint8_t*);

static jbyteArray result(JNIEnv* env, int64_t size, uint8_t* data) {
    jbyteArray array = NULL;
    if (size >= 0) {
        array = (*env)->NewByteArray(env, (jsize)size);
        if (array) (*env)->SetByteArrayRegion(env, array, 0, (jsize)size, (const jbyte*)data);
        encoders_free(data);
    }
    return array;
}

static int lock(JNIEnv* env, jobject bitmap, AndroidBitmapInfo* info, void** pixels) {
    return AndroidBitmap_getInfo(env, bitmap, info) == 0 && info->format == ANDROID_BITMAP_FORMAT_RGBA_8888 &&
           AndroidBitmap_lockPixels(env, bitmap, pixels) == 0;
}

JNIEXPORT jbyteArray JNICALL Java_io_github_ruediste_p2psync_photo_PhotoEncoders_jpeg(JNIEnv* env, jobject self, jobject bitmap,
                                                                                     jint quality, jboolean fullColor,
                                                                                     jboolean mozjpeg) {
    AndroidBitmapInfo info;
    void* pixels;
    uint8_t* data = NULL;
    if (!lock(env, bitmap, &info, &pixels)) return NULL;
    int64_t size = (mozjpeg ? encoders_mozjpeg : encoders_jpegli)(pixels, info.width, info.height, info.stride, quality, fullColor, &data);
    AndroidBitmap_unlockPixels(env, bitmap);
    return result(env, size, data);
}

JNIEXPORT jbyteArray JNICALL Java_io_github_ruediste_p2psync_photo_PhotoEncoders_avif(JNIEnv* env, jobject self, jobject bitmap,
                                                                                     jint quality, jboolean fullColor, jint speed,
                                                                                     jint threads, jbyteArray exif, jbyteArray xmp,
                                                                                     jbyteArray profile) {
    AndroidBitmapInfo info;
    void* pixels;
    uint8_t* data = NULL;
    jbyteArray arrays[3] = {exif, xmp, profile};
    jbyte* metadata[3];
    jsize sizes[3];
    if (!lock(env, bitmap, &info, &pixels)) return NULL;
    for (int i = 0; i < 3; i++) {
        metadata[i] = arrays[i] ? (*env)->GetByteArrayElements(env, arrays[i], NULL) : NULL;
        sizes[i] = metadata[i] ? (*env)->GetArrayLength(env, arrays[i]) : 0;
    }
    int64_t size = encoders_avif(pixels, info.width, info.height, info.stride, quality, fullColor, speed, threads,
                                 (uint8_t*)metadata[0], sizes[0], (uint8_t*)metadata[1], sizes[1], (uint8_t*)metadata[2], sizes[2],
                                 &data);
    for (int i = 0; i < 3; i++)
        if (metadata[i]) (*env)->ReleaseByteArrayElements(env, arrays[i], metadata[i], JNI_ABORT);
    AndroidBitmap_unlockPixels(env, bitmap);
    return result(env, size, data);
}

/* Returns whether the photo was decoded into the bitmap, which has to be of the same size */
JNIEXPORT jboolean JNICALL Java_io_github_ruediste_p2psync_photo_PhotoEncoders_decodeAvif(JNIEnv* env, jobject self, jbyteArray data,
                                                                                         jobject bitmap) {
    AndroidBitmapInfo info;
    void* pixels;
    int32_t failed = 1;
    if (!lock(env, bitmap, &info, &pixels)) return JNI_FALSE;
    jbyte* bytes = info.stride == info.width * 4 ? (*env)->GetByteArrayElements(env, data, NULL) : NULL;
    if (bytes) {
        failed = encoders_decode_avif((uint8_t*)bytes, (*env)->GetArrayLength(env, data), pixels, info.width, info.height);
        (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    }
    AndroidBitmap_unlockPixels(env, bitmap);
    return !failed;
}
