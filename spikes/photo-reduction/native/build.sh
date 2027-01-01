#!/bin/bash
# Downloads and builds the reference implementations of the metrics, and the JPEG encoders which are not
# available as Python package. The result is work/lib/lib{metrics,metrics_exact,jpegli,mozjpeg}.so
set -e
cd "$(dirname "$0")"
native=$PWD
mkdir -p ../work/src ../work/lib
cd ../work/src
get() { # directory, repository, revision
    [ ! -f "$1/.complete" ] || return 0
    mkdir -p "$1"
    curl -sfL --retry 3 "https://codeload.github.com/$2/tar.gz/$3" | tar xz -C "$1" --strip-components=1
    touch "$1/.complete"
}
get libjxl libjxl/libjxl refs/tags/v0.11.1
get jpegli google/jpegli "$(cat "$native/jpegli.revision")"
get mozjpeg mozilla/mozjpeg refs/tags/v4.1.5
get libjxl/third_party/brotli google/brotli 36533a866ed1ca4b75cf049f4521e4ec5fe24727
get libjxl/third_party/highway google/highway 457c891775a7397bdb0376bb1031e6e027af1c48
get libjxl/third_party/skcms google/skcms 42030a771244ba67f86b1c1c76a6493f873c5f91
get libjxl/third_party/zlib madler/zlib 51b7f2abdade71cd9bb0e7a373ef2610ec6f9daf
get libjxl/third_party/libpng glennrp/libpng f135775ad4e5d4408d2e12ffcc71bb36e6b48551
get jpegli/third_party/highway google/highway 271a9a0ed9de1232d9117f1572c3fe28f8542ec1
get jpegli/third_party/skcms google/skcms 96d9171c94b937a1b5f0293de7309ac16311b722
get jpegli/third_party/libjpeg-turbo libjpeg-turbo/libjpeg-turbo 8ecba3647edb6dd940463fedf38ca33a8e2a73d1
get jpegli/third_party/zlib madler/zlib 51b7f2abdade71cd9bb0e7a373ef2610ec6f9daf
get jpegli/third_party/libpng glennrp/libpng 872555f4ba910252783af1507f9e7fe1653be252

common="-G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DBUILD_TESTING=OFF -DCMAKE_POLICY_VERSION_MINIMUM=3.5"
off() { # prefix, options to switch off
    local prefix=$1 name
    shift
    for name; do echo "-D${prefix}_ENABLE_$name=OFF"; done
}
options="TOOLS DEVTOOLS OPENEXR MANPAGES BENCHMARK EXAMPLES SJPEG DOXYGEN VIEWERS PLUGINS JNI FUZZERS"
cmake -S libjxl -B b-jxl $common $(off JPEGXL $options JPEGLI) >b-jxl.log 2>&1 || { tail b-jxl.log; exit 1; }
cmake -S jpegli -B b-jpegli $common -DJPEGLI_ENABLE_SKCMS=ON $(off JPEGLI $options) >b-jpegli.log 2>&1 || { tail b-jpegli.log; exit 1; }
cmake -S mozjpeg -B b-moz $common -DENABLE_SHARED=OFF -DPNG_SUPPORTED=OFF >b-moz.log 2>&1 || { tail b-moz.log; exit 1; }
ninja -C b-jxl jxl jxl_cms jxl_gauss_blur >>b-jxl.log 2>&1 || { tail -30 b-jxl.log; exit 1; }
ninja -C b-jpegli jpegli-static >>b-jpegli.log 2>&1 || { tail -30 b-jpegli.log; exit 1; }
ninja -C b-moz jpeg-static >>b-moz.log 2>&1 || { tail -30 b-moz.log; exit 1; }

hidden="-Wl,--exclude-libs,ALL -Wl,--no-undefined"
metrics() { # library, implementation of the blur
    g++ -std=c++17 -O3 -march=x86-64-v2 -fPIC -shared -DJXL_STATIC_DEFINE -DJXL_CMS_STATIC_DEFINE -Ilibjxl -Ilibjxl/lib/include -Ib-jxl/lib/include \
        -Ilibjxl/third_party/highway "$native/metrics.cc" libjxl/tools/ssimulacra2.cc libjxl/tools/no_memory_manager.cc -o "../lib/$1" "$2" \
        $(find b-jxl/lib -name 'libjxl.a' -o -name 'libjxl_cms.a') b-jxl/third_party/highway/libhwy.a \
        $(find b-jxl -name 'libbrotlienc.a') $(find b-jxl -name 'libbrotlidec.a') $(find b-jxl -name 'libbrotlicommon.a') -lpthread -lm $hidden
}
metrics libmetrics.so b-jxl/tools/libjxl_gauss_blur.a
metrics libmetrics_exact.so "$native/exact_blur.cc"
gcc -O2 -fPIC -c "$native/jpeg.c" -o b-moz/wrapper.o -Imozjpeg -Ib-moz
g++ -shared b-moz/wrapper.o b-moz/libjpeg.a -o ../lib/libmozjpeg.so -lm $hidden
g++ -O2 -fPIC -DJPEGLI -x c++ -c "$native/jpeg.c" -o b-jpegli/wrapper.o -Ijpegli -Ijpegli/third_party/libjpeg-turbo \
    $(find b-jpegli -name jconfig.h -printf '-I%h ')
g++ -shared b-jpegli/wrapper.o $(find b-jpegli -name libjpegli-static.a) $(find b-jpegli -name libhwy.a) -o ../lib/libjpegli.so -lm -lpthread $hidden
ls -l ../lib
