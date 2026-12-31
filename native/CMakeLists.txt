# The encoder for reduced photos, see README.md
cmake_minimum_required(VERSION 3.22)
project(photojpeg C)

if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()
set(CMAKE_C_FLAGS_RELEASE "-O3 -DNDEBUG")
set(CMAKE_C_FLAGS_RELWITHDEBINFO "-O3 -DNDEBUG -g")

file(GLOB MOZJPEG CONFIGURE_DEPENDS mozjpeg/*.c)
# included by other files
list(FILTER MOZJPEG EXCLUDE REGEX "/(jccolext|jstdhuff)\\.c$")
if(CMAKE_SYSTEM_PROCESSOR MATCHES "aarch64|arm64")
  # all phones. On other processors, encoding takes about 1.5 times as long, with the same result
  file(GLOB NEON CONFIGURE_DEPENDS mozjpeg/simd/arm/*.c mozjpeg/simd/arm/aarch64/*.c)
  list(FILTER NEON EXCLUDE REGEX "ext-neon\\.c$")
  list(FILTER MOZJPEG EXCLUDE REGEX "/jsimd_none\\.c$")
  list(APPEND MOZJPEG ${NEON})
endif()
add_library(photojpeg SHARED photo_jpeg.c ${MOZJPEG})
target_include_directories(photojpeg PRIVATE mozjpeg mozjpeg/simd/arm)
target_compile_definitions(photojpeg PRIVATE NEON_INTRINSICS)
# The result must not depend on the directory, as F-Droid compares its build with ours
target_compile_options(photojpeg PRIVATE -fvisibility=hidden -ffunction-sections -fdata-sections -w
  "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=.")
target_link_options(photojpeg PRIVATE -Wl,--gc-sections -Wl,--build-id=none -Wl,--no-undefined)
if(ANDROID)
  target_sources(photojpeg PRIVATE photo_jpeg_jni.c)
  target_link_libraries(photojpeg PRIVATE jnigraphics)
  # new phones use memory pages of 16 KB
  target_link_options(photojpeg PRIVATE -Wl,-z,max-page-size=16384)
else()
  target_link_libraries(photojpeg PRIVATE m)
endif()
