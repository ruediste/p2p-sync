// Replaces gauss_blur.cc of libjxl. It is the same filter, but applied directly instead of recursively, which avoids
// the accumulation of rounding errors. The Java port does the same. See "Rounding errors" in report.md
#include <algorithm>
#include <vector>

#include "tools/gauss_blur.h"

namespace jxl {
static const int kSize = 5;
// the weights of the pixel itself and of those at the distance 1 to 4, for sigma 1.5 (calculated by exact.py)
static const float kWeights[kSize] = {0.2646211054881985f, 0.2129285920104222f, 0.1093353727774603f, 0.0360111146583644f, 0.00941436780965374f};

RecursiveGaussian CreateRecursiveGaussian(double) { return RecursiveGaussian(); }

Status FastGaussian(const RecursiveGaussian&, size_t w, size_t h, const GetConstRow& in, const GetRow& temp,
                    const GetRow& out, ThreadPool*) {
  std::vector<float> padded(w + 2 * kSize), zero(w);
  for (size_t y = 0; y < h; y++) {
    std::copy_n(in(y), w, padded.data() + kSize);
    const float* p = padded.data() + kSize;
    float* o = temp(y);
    for (size_t x = 0; x < w; x++) o[x] = kWeights[0] * p[x];
    for (int d = 1; d < kSize; d++)
      for (size_t x = 0; x < w; x++) o[x] += kWeights[d] * (p[(ptrdiff_t)x - d] + p[x + d]);
  }
  for (size_t y = 0; y < h; y++) {
    const float* p = temp(y);
    float* o = out(y);
    for (size_t x = 0; x < w; x++) o[x] = kWeights[0] * p[x];
    for (size_t d = 1; d < kSize; d++) {
      const float* above = y >= d ? temp(y - d) : zero.data();
      const float* below = y + d < h ? temp(y + d) : zero.data();
      for (size_t x = 0; x < w; x++) o[x] += kWeights[d] * (above[x] + below[x]);
    }
  }
  return true;
}
}  // namespace jxl
