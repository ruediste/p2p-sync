# Encoder for Reduced Photos

Creates the JPEG files when [reducing the size of photos](../doc/photos.md#reducing-the-size). The library is used by the Android app and by the desktop application on Linux.

- `photo_jpeg.c`: the only function called by the applications, encoding an image with a given quality
- `photo_jpeg_jni.c`: makes it available on Android, for the class `PhotoEncoder`
- `mozjpeg`: the encoder of [mozjpeg](https://github.com/mozilla/mozjpeg) 4.1.5

## Building

**Android:** done by Gradle together with the app, for `arm64-v8a` and `x86_64`. The versions of the NDK and CMake are defined in `android/app/build.gradle.kts`. The library must not depend on the directory it is built in, as F-Droid compares its build with ours.

**Desktop:** the library for Linux on x86_64 is part of the repository, in `desktop/src/main/resources/native`, so building the application requires no C compiler. After changing something here, build it again, using CMake and GCC:

```bash
native/build_linux.sh
```

Run on another processor, the script adds the library for it. Computers without a library work as well, they just store photos as they are.

## mozjpeg

The files are unchanged, except for `jconfig.h`, `jconfigint.h` and `jversion.h`, which are normally created by the build. Only the ones needed for encoding are included, without the code in assembler for x86. The files are the same without it, but creating them takes about 1.5 times as long on a computer. Phones use the fast version.

To update it, replace the files by those of the new version, and [compare the results](../spikes/photo-reduction/README.md) for some photos.

The licenses are in `mozjpeg/LICENSE.md` and `mozjpeg/README.ijg`.
