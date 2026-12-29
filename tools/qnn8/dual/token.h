#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace sensevoice {
constexpr unsigned kVocab = 25055;

// UFIXED_POINT_16 的整行共用正比例尺。先只求最大分数，让编译器向量化，
// 再找第一次出现的位置。CTC 空白为 0，空白胜出时无需再扫一遍。
inline unsigned bestToken(const uint16_t *row) {
  uint16_t peak = row[0];
  for (unsigned i = 1; i < kVocab; ++i)
    peak = std::max(peak, row[i]);
  return std::find(row, row + kVocab, peak) - row;
}
// 调用者已核对帧数和量化参数。只量化有效的 LFR 帧，补齐区写入量化零点。
inline void quantize(const std::vector<float> &input, std::vector<uint16_t> &out,
                     float scale, int32_t offset) {
  auto encode = [=](float v) {
    return static_cast<uint16_t>(
        std::clamp(std::round(v / scale) - offset, 0.f, 65535.f));
  };
  auto tail = std::transform(input.begin(), input.end(), out.begin(), encode);
  std::fill(tail, out.end(), encode(0.f));
}
} // namespace sensevoice
