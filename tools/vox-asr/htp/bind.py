"""只在临时构建目录中适配指定版本的单流入口。"""
from hashlib import sha256
from pathlib import Path
from sys import argv

source = Path(argv[1]).read_bytes()
if sha256(source).hexdigest() != "48506dd4640aab51866e2b067e5c5a6bfd8f75b91e8e0aee2700afab8ea76ef1":
    raise SystemExit("请使用 VoxNexus-sherpa-mnn v0.1.1 的原始源码")
anchor = "  auto encoder_out = encoder_sess_->onForward(encoder_inputs);"
code = source.decode()
if code.count(anchor) != 1:
    raise SystemExit("无法定位编码器入口")
bridge = """  if (voxEncoder) {
    if (!is_single || encoder_inputs.size() != 75 || f_info->dim != std::vector<int>({1,109,80}))
      throw std::runtime_error("Unexpected encoder layout");
    int dims[3] = {1,24,512};
    auto y = MNNUtilsCreateTensor<float>(allocator_, dims, 3);
    voxEncoder->run(encoder_inputs[0]->readMap<float>(), y->writeMap<float>());
    // 单流缓存由 QNN 持有，保留 SDK 所需的状态容器，避免每步来回复制。
    return {y, std::vector<MNN::Express::VARP>(encoder_inputs.begin()+1,encoder_inputs.end())};
  }
"""
Path(argv[2]).write_text(
    '// 涛声独立评测包适配，保留原始版权和许可声明。\n#include "vx_htp.hpp"\n'
    + code.replace(anchor, bridge + anchor)
)
