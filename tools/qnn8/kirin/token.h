#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace kirin {
// HiAI 的输出为 FP32，任何非有限值都必须触发原来的整块回退。
// 同分时取第一个词元，与逐个严格大于比较一致（包括 +0 和 -0）。
inline int bestToken(const float *row, int size) {
  if (size <= 0) return -1;
  int i = 0;
  float peak = row[0];
#if defined(__aarch64__)
  float32x4_t maxima = vdupq_n_f32(peak);
  uint32x4_t magnitudes = vdupq_n_u32(0);
  for (; i <= size - 4; i += 4) {
    auto scores = vld1q_f32(row + i);
    maxima = vmaxq_f32(maxima, scores);
    magnitudes = vmaxq_u32(magnitudes, vreinterpretq_u32_f32(vabsq_f32(scores)));
  }
  // 去掉符号后，正负无穷和所有 NaN 的位模式均不小于正无穷。
  if (vmaxvq_u32(magnitudes) >= 0x7f800000u) return -1;
  peak = vmaxvq_f32(maxima);
#endif
  for (; i < size; ++i) {
    if (!std::isfinite(row[i])) return -1;
    peak = std::max(peak, row[i]);
  }
  return static_cast<int>(std::find(row, row + size, peak) - row);
}
} // namespace kirin
