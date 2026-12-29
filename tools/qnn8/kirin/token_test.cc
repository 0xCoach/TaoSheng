#include "token.h"
#include <cassert>
#include <limits>
#include <random>
#include <vector>

int main() {
  std::vector<float> row(25055, -2.f);
  auto best = [&]() { return kirin::bestToken(row.data(), row.size()); };
  row.back() = 7.f;
  assert(best() == 25054);
  row[11] = row[12] = 7.f;
  assert(best() == 11);
  for (int i : {0, 13, 25054}) {
    for (float v : {INFINITY, -INFINITY, std::numeric_limits<float>::quiet_NaN()}) {
      row[i] = v;
      assert(best() == -1);
    }
    row[i] = -2.f;
  }
  std::fill(row.begin(), row.end(), -0.f);
  row[9] = 0.f;
  assert(best() == 0);
  std::mt19937 random(42);
  for (int test = 0; test < 64; ++test) {
    for (auto &x : row) x = static_cast<int>(random() % 10000) - 6000;
    assert(best() == std::max_element(row.begin(), row.end()) - row.begin());
  }
}
