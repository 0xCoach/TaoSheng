// 测试使用构建时已校验的原版前端头文件，不链接 HiAI。
#include "fft.h"
#include "sv_frontend.h"
#include <cassert>
#include <cstring>
#include <random>

int main() {
  static_assert(svfe::kFftSize == 512);
  std::mt19937 random(37);
  double input[512]{}, re[512], im[512], fastRe[512], fastIm[512];
  for (int n = 0; n < 64; ++n) {
    for (int i = 0; i < svfe::kFrameLength; ++i)
      input[i] = n == 0 ? 0. : static_cast<int16_t>(random());
    svfe::Fft512(input, re, im);
    kirin::fft512(input, fastRe, fastIm);
    assert(std::memcmp(re, fastRe, sizeof re) == 0);
    assert(std::memcmp(im, fastIm, sizeof im) == 0);
  }
}
