#pragma once
#include <cstddef>
#include <cstdint>
#include <stdexcept>

namespace vxfast {
struct Row {
  float scale, offset, bias;
};
struct Small {
  float w[8], bias;
};
struct Decoder {
  float embedding[3000][512];
  Small small[512];
  Row rows[512];
  alignas(64) int8_t weights[512 * 512];

  void load(const void *model, size_t bytes);
  void decode(const int *tokens, float *output, int beams) const;
};

// 仅在当前识别器初始化及同步解码期间绑定，不跨线程共享。
inline thread_local Decoder *active = nullptr;
struct Scope {
  Decoder *previous = active;
  explicit Scope(Decoder *decoder) { active = decoder; }
  ~Scope() { active = previous; }
};
} // namespace vxfast
