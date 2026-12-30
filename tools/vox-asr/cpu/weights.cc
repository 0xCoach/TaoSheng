#include "decoder.h"
#include <MNN_generated.h>
#include <cstring>

namespace vxfast {
// Kotlin 已校验原始模型摘要。直接重排映射区的权重，不生成第二套资产或解码会话。
void Decoder::load(const void *model, size_t bytes) {
  auto check = [](bool valid) {
    if (!valid)
      throw std::runtime_error("unexpected decoder weights");
  };
  auto data = static_cast<const uint8_t *>(model);
  flatbuffers::Verifier verifier(data, bytes);
  check(MNN::VerifyNetBuffer(verifier));
  int channels = 0;
  bool haveEmbedding = false, haveLinear = false;
  for (auto op : *MNN::GetNet(data)->oplists()) {
    if (op->type() == MNN::OpType_Const) {
      auto blob = op->main_as_Blob();
      auto floats = blob ? blob->float32s() : nullptr;
      if (floats && floats->size() == 3000 * 512) {
        check(!haveEmbedding);
        std::memcpy(embedding, floats->data(), sizeof(embedding));
        haveEmbedding = true;
      }
    }
    if (op->type() != MNN::OpType_Convolution)
      continue;
    auto layer = op->main_as_Convolution2D();
    check(layer && layer->common() && layer->quanParameter() && layer->bias());
    auto params = layer->common();
    auto q = layer->quanParameter();
    int in = params->inputCount() * params->kernelX() * params->kernelY();
    int out = params->outputCount();
    check((in == 8 && out == 4) || (in == 512 && out == 512));
    check(q->type() == 1 && q->aMin() == -128 && q->quantScale() == 1.f &&
          q->readType() == out && q->buffer() && q->alpha() &&
          q->buffer()->size() == 262 + in * out &&
          q->alpha()->size() == out * 2 && layer->bias()->size() == out);
    auto buf = reinterpret_cast<const uint8_t *>(q->buffer()->data());
    check(buf[0] == 2 && buf[5] == 0);
    for (int i = 0; i < 256; i++)
      check(buf[i + 6] == ((i + 128) & 255));
    auto w = buf + 262;
    auto row = [&](int i) {
      float scale = q->alpha()->Get(2 * i + 1);
      return Row{scale, q->alpha()->Get(2 * i) + scale * 128,
                 layer->bias()->Get(i)};
    };
    if (in == 8) {
      check(channels + out <= 512);
      for (int i = 0; i < out; i++) {
        auto t = row(i);
        auto &s = small[channels++];
        s.bias = t.bias;
        for (int j = 0; j < 8; j++)
          s.w[j] = t.scale * (int(w[i * 8 + j]) - 128) + t.offset;
      }
    } else {
      check(!haveLinear);
      haveLinear = true;
      for (int i = 0; i < out; i++)
        rows[i] = row(i);
      // 每 8 个输出通道交错放置 4 个输入，匹配 SDOT 的 4 字节分组。
      auto dst = weights;
      for (int base = 0; base < out; base += 8)
        for (int j = 0; j < in; j += 4)
          for (int i = base; i < base + 8; i++)
            for (int k = 0; k < 4; k++)
              *dst++ = int(w[i * in + j + k]) - 128;
    }
  }
  check(haveEmbedding && haveLinear && channels == 512);
}
} // namespace vxfast
