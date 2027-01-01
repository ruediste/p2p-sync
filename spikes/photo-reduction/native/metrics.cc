// C interface to the reference implementations of SSIMULACRA 2 and Butteraugli in libjxl, for metrics.py.
// All images are interleaved 8 bit sRGB.
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

#include "lib/jxl/base/span.h"
#include "lib/jxl/butteraugli/butteraugli.h"
#include "lib/jxl/image_bundle.h"
#include "tools/no_memory_manager.h"
#include "tools/ssimulacra2.h"

using jxl::Image3F;

static const float* linearTable() {
  static const std::vector<float> table = [] {
    std::vector<float> t(256);
    for (int i = 0; i < 256; i++) {
      double v = i / 255.0;
      t[i] = v <= 0.04045 ? v / 12.92 : std::pow((v + 0.055) / 1.055, 2.4);
    }
    return t;
  }();
  return table.data();
}

static Image3F linear(const uint8_t* rgb, size_t w, size_t h) {
  auto created = Image3F::Create(jpegxl::tools::NoMemoryManager(), w, h);
  Image3F image = std::move(created).value_();
  const float* table = linearTable();
  for (size_t y = 0; y < h; y++)
    for (int c = 0; c < 3; c++) {
      float* row = image.PlaneRow(c, y);
      const uint8_t* in = rgb + y * w * 3 + c;
      for (size_t x = 0; x < w; x++) row[x] = table[in[x * 3]];
    }
  return image;
}

extern "C" double ssimulacra2(const uint8_t* a, const uint8_t* b, size_t w, size_t h) {
  jxl::ImageMetadata metadata;
  metadata.SetFloat32Samples();
  metadata.color_encoding = jxl::ColorEncoding::LinearSRGB(false);
  JxlMemoryManager* mm = jpegxl::tools::NoMemoryManager();
  jxl::ImageBundle ba(mm, &metadata), bb(mm, &metadata);
  if (!ba.SetFromImage(linear(a, w, h), metadata.color_encoding)) return NAN;
  if (!bb.SetFromImage(linear(b, w, h), metadata.color_encoding)) return NAN;
  auto result = ComputeSSIMULACRA2(ba, bb);
  if (!result.ok()) return NAN;
  return std::move(result).value_().Score();
}

// Fills the map of the local differences (w * h values), and returns its maximum
extern "C" double butteraugli(const uint8_t* a, const uint8_t* b, size_t w, size_t h, float intensity, float* map) {
  jxl::ButteraugliParams params;
  params.intensity_target = intensity;
  auto created = jxl::ImageF::Create(jpegxl::tools::NoMemoryManager(), w, h);
  jxl::ImageF diff = std::move(created).value_();
  double score = NAN;
  if (!jxl::ButteraugliInterface(linear(a, w, h), linear(b, w, h), params, diff, score)) return NAN;
  for (size_t y = 0; y < h; y++) memcpy(map + y * w, diff.Row(y), w * sizeof(float));
  return score;
}
