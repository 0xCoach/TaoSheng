"""仅适配已核对过的流式模型。保留 SDK 的特征、编码、联合网络和搜索。"""
from hashlib import sha256
from pathlib import Path
from sys import argv

source = Path(argv[1]).read_bytes()
if sha256(source).hexdigest() != "48506dd4640aab51866e2b067e5c5a6bfd8f75b91e8e0aee2700afab8ea76ef1":
    raise SystemExit("请使用 VoxNexus-sherpa-mnn v0.1.1 的原始源码")
code = source.decode()
init = "  decoder_sess_ = std::unique_ptr<MNN::Express::Module>("
run = "  auto decoder_out = decoder_sess_->onForward({decoder_input});"
if code.count(init) != 1 or code.count(run) != 1:
    raise SystemExit("无法定位预测器入口")
code = code.replace(init, """  if (vxfast::active) {
    vxfast::active->load(model_data, model_data_length);
    vocab_size_ = 3000;
    context_size_ = 2;
    return;
  }
""" + init)
code = code.replace(run, """  if (vxfast::active) {
    const auto *info = decoder_input->getInfo();
    if (!info || info->dim.size() != 2 || info->dim[1] != 2 ||
        info->dim[0] < 1 || info->dim[0] > 4)
      throw std::runtime_error("unexpected decoder shape");
    int dims[2] = {info->dim[0], 512};
    auto out = MNNUtilsCreateTensor<float>(allocator_, dims, 2);
    vxfast::active->decode(decoder_input->readMap<int>(), out->writeMap<float>(), dims[0]);
    return out;
  }
""" + run)
Path(argv[2]).write_text('// TaoSheng: use the CPU predictor for pinned Mandarin weights.\n'
                         '#include "decoder.h"\n' + code)
