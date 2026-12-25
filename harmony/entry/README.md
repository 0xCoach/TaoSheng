# entry 模块

涛声 HarmonyOS 的主模块：ArkUI 页面、录音与常驻前台任务、本地转写 Worker、云端转写/整理、睡眠监测、位置足迹、桌面卡片及 C++ 音频/推理适配。

- 依赖 `sherpa_onnx`（1.13.3，通过 ohpm 安装）与本地 C++ 库 `libtaoaac.so`。
- 本地模型文件不在仓库内，请先在 `harmony/` 目录执行 `python scripts/fetch_models.py`。
- 完整构建、签名与运行说明见上级目录的 [`../README.md`](../README.md)。