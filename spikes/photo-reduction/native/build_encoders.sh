#!/bin/bash
# Builds the encoders of the prototype, jpegli, mozjpeg and AVIF by libaom:
#
#   build_encoders.sh linux            work/lib/libphotoencoders.so
#   build_encoders.sh android [ABI...] android/app/src/debug/jniLibs, default arm64-v8a. Requires the Android NDK
#
# The app can also be built without them. Then only the encoders of Android can be chosen.
set -e
cd "$(dirname "$0")"
native=$PWD
app=$(cd ../../../android/app/src/debug && pwd)
mkdir -p ../work/src ../work/lib
cd ../work/src
get() { # directory, URL
    [ ! -f "$1/.complete" ] || return 0
    mkdir -p "$1"
    curl -sfL --retry 3 "$2" | tar xz -C "$1" --strip-components=1
    touch "$1/.complete"
}
github=https://codeload.github.com
get jpegli "$github/google/jpegli/tar.gz/$(cat "$native/jpegli.revision")"
get mozjpeg "$github/mozilla/mozjpeg/tar.gz/refs/tags/v4.1.5"
get jpegli/third_party/highway "$github/google/highway/tar.gz/271a9a0ed9de1232d9117f1572c3fe28f8542ec1"
get jpegli/third_party/skcms "$github/google/skcms/tar.gz/96d9171c94b937a1b5f0293de7309ac16311b722"
get jpegli/third_party/libjpeg-turbo "$github/libjpeg-turbo/libjpeg-turbo/tar.gz/8ecba3647edb6dd940463fedf38ca33a8e2a73d1"
get jpegli/third_party/zlib "$github/madler/zlib/tar.gz/51b7f2abdade71cd9bb0e7a373ef2610ec6f9daf"
get jpegli/third_party/libpng "$github/glennrp/libpng/tar.gz/872555f4ba910252783af1507f9e7fe1653be252"
get libaom https://storage.googleapis.com/aom-releases/libaom-3.14.1.tar.gz
get libavif "$github/AOMediaCodec/libavif/tar.gz/refs/tags/v1.4.2"

build() { # name, compiler flags for the wrapper, wrapper sources, output, cmake options...
    local name=$1 cc=$2 sources=$3 output=$4 jobs log
    shift 4
    log=$name.log
    local common="-G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON"
    {
        cmake -S jpegli -B $name-jpegli $common "$@" -DBUILD_TESTING=OFF -DJPEGLI_ENABLE_SKCMS=ON -DJPEGLI_ENABLE_TOOLS=OFF \
            -DJPEGLI_ENABLE_DEVTOOLS=OFF -DJPEGLI_ENABLE_OPENEXR=OFF -DJPEGLI_ENABLE_MANPAGES=OFF -DJPEGLI_ENABLE_BENCHMARK=OFF \
            -DJPEGLI_ENABLE_SJPEG=OFF -DJPEGLI_ENABLE_DOXYGEN=OFF -DJPEGLI_ENABLE_JNI=OFF -DJPEGLI_ENABLE_FUZZERS=OFF
        ninja -C $name-jpegli jpegli-static
        cmake -S mozjpeg -B $name-moz $common "$@" -DENABLE_SHARED=OFF -DPNG_SUPPORTED=OFF -DWITH_TURBOJPEG=OFF -DCMAKE_POLICY_VERSION_MINIMUM=3.5
        ninja -C $name-moz jpeg-static
        # only intra prediction is needed for images
        cmake -S libaom -B $name-aom $common "$@" -DENABLE_DOCS=OFF -DENABLE_EXAMPLES=OFF -DENABLE_TESTDATA=OFF -DENABLE_TESTS=OFF \
            -DENABLE_TOOLS=OFF -DCONFIG_WEBM_IO=OFF -DCONFIG_AV1_HIGHBITDEPTH=0
        ninja -C $name-aom aom
        cmake -S libavif -B $name-avif $common "$@" -DAVIF_CODEC_AOM=SYSTEM -DAVIF_LIBYUV=OFF -DAVIF_LIBSHARPYUV=OFF \
            -DAOM_LIBRARY="$PWD/$name-aom/libaom.a" -DAOM_INCLUDE_DIR="$PWD/libaom" -DAVIF_BUILD_APPS=OFF -DAVIF_BUILD_TESTS=OFF
        ninja -C $name-avif avif_static
        $cc -O2 -fPIC -c -DJPEGLI "$native/encoders_jpeg.c" -o $name-jpegli.o -Ijpegli/third_party/libjpeg-turbo \
            $(find $name-jpegli -name jconfig.h -printf '-I%h ')
        $cc -O2 -fPIC -c "$native/encoders_jpeg.c" -o $name-mozjpeg.o -I$name-moz -Imozjpeg
        $cc -O2 -fPIC -shared $sources $name-jpegli.o $name-mozjpeg.o $name-moz/libjpeg.a -o "$output" -Ilibavif/include $name-avif/libavif.a $name-aom/libaom.a \
            $(find $name-jpegli -name libjpegli-static.a) $(find $name-jpegli -name libhwy.a) \
            -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,-s -lm $LINK
    } >"$log" 2>&1 || { tail -30 "$log"; exit 1; }
    ls -l "$output"
}

case "$1" in
linux)
    LINK="-lstdc++ -lpthread" build e-linux gcc "$native/encoders.c" ../lib/libphotoencoders.so
    ;;
android)
    shift
    sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
    ndk=${ANDROID_NDK_HOME:-$(ls -d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -1)}
    [ -d "$ndk" ] || { echo "Install the NDK, for example: sdkmanager 'ndk;30.0.16248370'"; exit 1; }
    for abi in "${@:-arm64-v8a}"; do
        case $abi in
        arm64-v8a) target=aarch64-linux-android34 ;;
        x86_64) target=x86_64-linux-android34 ;;
        *) echo "Unknown ABI $abi"; exit 1 ;;
        esac
        mkdir -p "$app/jniLibs/$abi"
        # pages of 16 KB are required by new phones
        LINK="-static-libstdc++ -lc++_static -lc++abi -ljnigraphics -llog -Wl,-z,max-page-size=16384" \
            build "e-$abi" "$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/clang --target=$target" \
            "$native/encoders.c $native/encoders_jni.c" "$app/jniLibs/$abi/libphotoencoders.so" \
            -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" -DANDROID_ABI=$abi -DANDROID_PLATFORM=android-34
    done
    ;;
*)
    echo "Usage: build_encoders.sh linux | android [ABI...]"
    exit 1
    ;;
esac
