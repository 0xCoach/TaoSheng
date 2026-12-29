#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>

namespace kirin {
// 只记录 512 点傅里叶变换中与输入无关的下标和旋转因子。
// 使用原始 double 递推的次序构造旋转因子，不做快速数学近似。
struct Plan512 {
  uint16_t reverse[512]{};
  double real[512]{}, imag[512]{};

  Plan512() {
    for (int i = 0; i < 512; i++) {
      unsigned v = i;
      for (int bit = 0; bit < 9; bit++, v >>= 1)
        reverse[i] = (reverse[i] << 1) | (v & 1);
    }
    for (int half = 1; half < 512; half *= 2) {
      const double angle = -3.14159265358979323846 / half;
      const double wr = std::cos(angle), wi = std::sin(angle);
      double a = 1.0, b = 0.0;
      for (int i = half; i < 2 * half; ++i) {
        real[i] = a;
        imag[i] = b;
        const double next = a * wr - b * wi;
        b = a * wi + b * wr;
        a = next;
      }
    }
  }
};

inline void fft512(const double *input, double *re, double *im) {
  static const Plan512 plan;
  for (int i = 0; i < 512; i++) re[i] = input[plan.reverse[i]];
  std::fill_n(im, 512, 0.);
  for (int half = 1; half < 512; half *= 2) {
    for (int base = 0; base < 512; base += 2 * half) {
      for (int j = 0; j < half; ++j) {
        const int u = base + j, v = u + half;
        const double a = plan.real[half + j], b = plan.imag[half + j];
        const double x = re[v] * a - im[v] * b;
        const double y = re[v] * b + im[v] * a;
        re[v] = re[u] - x;
        im[v] = im[u] - y;
        re[u] += x;
        im[u] += y;
      }
    }
  }
}
} // namespace kirin
