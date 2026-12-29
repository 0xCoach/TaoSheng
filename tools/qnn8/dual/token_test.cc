// 用主机编译器验证，测试程序不打包到 APK。
#include "token.h"
#include <cassert>
#include <random>

int main() {
  std::vector<uint16_t> row(sensevoice::kVocab);
  assert(sensevoice::bestToken(row.data()) == 0);
  row.back() = UINT16_MAX;
  assert(sensevoice::bestToken(row.data()) == row.size() - 1);
  row[7] = row[8] = UINT16_MAX;
  assert(sensevoice::bestToken(row.data()) == 7);
  row[0] = UINT16_MAX;
  assert(sensevoice::bestToken(row.data()) == 0);

  std::mt19937 random(42);
  for (unsigned trial = 0; trial < 64; ++trial) {
    for (auto &x : row)
      x = random() & (trial % 2 == 0 ? UINT16_MAX : 127);
    assert(sensevoice::bestToken(row.data()) ==
           std::max_element(row.begin(), row.end()) - row.begin());
  }

  // 包括上下限饱和、正负半整数和尾部补齐。
  const std::vector<float> input = {-1e6f, -1.5f, -0.5f, 0, 0.5f, 1.5f, 1e6f};
  std::vector<uint16_t> codes(input.size() + 2);
  sensevoice::quantize(input, codes, 1.f, -10);
  assert((codes == std::vector<uint16_t>{0, 8, 9, 10, 11, 12, 65535, 10, 10}));
}
