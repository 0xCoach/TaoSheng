#include "decoder.h"
#include <algorithm>
#include <arm_neon.h>

namespace vxfast {
namespace {
struct Quant {
  alignas(64) int8_t bytes[512];
  float mul, sum;
  void compute(const float *x) {
    float32x4_t m = vdupq_n_f32(1e-12f);
    for (int i = 0; i < 512; i += 4)
      m = vmaxq_f32(m, vabsq_f32(vld1q_f32(x + i)));
    mul = vmaxvq_f32(m) / 127.f;
    float32x4_t z = vdupq_n_f32(1.f / mul);
    int32x4_t acc = {};
    for (int i = 0; i < 512; i += 16) {
      int32x4_t a = vcvtnq_s32_f32(vmulq_f32(z, vld1q_f32(x + i)));
      int32x4_t b = vcvtnq_s32_f32(vmulq_f32(z, vld1q_f32(x + i + 4)));
      int32x4_t c = vcvtnq_s32_f32(vmulq_f32(z, vld1q_f32(x + i + 8)));
      int32x4_t d = vcvtnq_s32_f32(vmulq_f32(z, vld1q_f32(x + i + 12)));
      acc += a + b + c + d;
      int16x8_t ab = vmovn_high_s32(vmovn_s32(a), b);
      int16x8_t cd = vmovn_high_s32(vmovn_s32(c), d);
      vst1q_s8(bytes + i, vmovn_high_s16(vmovn_s16(ab), cd));
    }
    sum = vaddvq_s32(acc) * mul;
  }
};
// 一轮计算同时复用四个搜索分支的权重。仅本函数使用 Arm 点积。
template <int R>
__attribute__((target("dotprod"), noinline)) void
mat(const Decoder &model, const Quant *x, float *out) {
  constexpr int N = 512;
  for (int i = 0; i < N; i += 8) {
    const int8_t *w = model.weights + i * 512;
    int32x4_t acc[R][2] = {};
    for (int j = 0; j < 512; j += 16, w += 128) {
      int8x16_t b[R];
#pragma clang loop unroll(full)
      for (int k = 0; k < R; k++)
        b[k] = vld1q_s8(x[k].bytes + j);
#define SUB(L)                                                                 \
  {                                                                            \
    const int8x16_t w0 = vld1q_s8(w + 32 * L), w1 = vld1q_s8(w + 32 * L + 16); \
    for (int k = 0; k < R; k++) {                                              \
      acc[k][0] = vdotq_laneq_s32(acc[k][0], w0, b[k], L);                     \
      acc[k][1] = vdotq_laneq_s32(acc[k][1], w1, b[k], L);                     \
    }                                                                          \
  }
      SUB(0) SUB(1) SUB(2) SUB(3)
#undef SUB
    }
    for (int l = 0; l < 2; l++) {
      auto abc = vld3q_f32((const float *)(model.rows + i + 4 * l));
      for (int k = 0; k < R; k++) {
        const float32x4_t d = vcvtq_f32_s32(acc[k][l]);
        auto bias = vfmaq_n_f32(abc.val[2], abc.val[1], x[k].sum);
        auto y = vfmaq_f32(bias, d, vmulq_n_f32(abc.val[0], x[k].mul));
        vst1q_f32(out + k * N + i + 4 * l, y);
      }
    }
  }
}

} // namespace

void Decoder::decode(const int *x, float *y, int r) const {
  if (!x || !y || r < 1 || r > 4)
    throw std::runtime_error("invalid decoder input");
  static const float zero[512] = {};
  alignas(64) float act[512];
  Quant b[4];

  for (int k = 0; k < r; k++) {
    auto a = x[2 * k], c = x[2 * k + 1];
    if (a >= 3000 || c >= 3000)
      throw std::runtime_error("invalid token");
    const float *p = a < 0 ? zero : embedding[a],
                *q = c < 0 ? zero : embedding[c];
    for (int g = 0; g < 512; g += 4) {
      float32x4x2_t w;
      float32x4_t ax = vld1q_f32(p + g), cx = vld1q_f32(q + g);
      for (int u = 0; u < 4; u++) {
        auto &s = small[g + u];
        w = vld2q_f32(s.w);
        auto t = vfmaq_f32(vmulq_f32(ax, w.val[0]), cx, w.val[1]);
        act[g + u] = std::max(0.f, vaddvq_f32(t) + s.bias);
      }
    }
    b[k].compute(act);
  }
  switch (r) {
  case 1:
    mat<1>(*this, b, y);
    break;
  case 2:
    mat<2>(*this, b, y);
    break;
  case 3:
    mat<3>(*this, b, y);
    break;
  case 4:
    mat<4>(*this, b, y);
    break;
  }
}
} // namespace vxfast
