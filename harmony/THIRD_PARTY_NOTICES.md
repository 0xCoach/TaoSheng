# 第三方组件与模型声明

本目录中的鸿蒙原生代码与资源遵循仓库根目录的 `LICENSE.md`（FSL-1.1-MIT）。以下第三方组件、模型与数据按各自许可证分发，特此声明。

## 随源码分发的资源

| 资源 | 位置 | 许可证 / 说明 |
| --- | --- | --- |
| 同音词词表 `common-words.txt`、`readings.txt`、`tiny-single.txt` | `entry/src/main/resources/rawfile/homophones/` | 来自上游 TaoSheng，沿用 jieba（MIT）、pinyin-data（MIT）、TinyPinyin（Apache-2.0）、aho-corasick（Apache-2.0）的许可；许可证原文随目录附带 |
| 提示词模板 `ask.md`、`digest.md`、`review.md` | `entry/src/main/resources/rawfile/` | 来自上游 TaoSheng 项目，遵循仓库根目录 `LICENSE.md` |
| Silero VAD 许可证原文 | `licenses/SILERO_LICENSE.txt` | MIT License，Copyright (c) 2020-present Silero Team |

## 本地模型（由 `scripts/fetch_models.py` 下载，不直接入库）

| 模型 | 来源 | 许可证 / 版权 |
| --- | --- | --- |
| SenseVoice / FunASR（`sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17`） | `k2-fsa/sherpa-onnx` Releases；`OpenRecode/TaoSheng-models` 镜像 | 遵循 FunASR 上游模型许可说明（见 <https://github.com/modelscope/FunASR>） |
| Paraformer zh-small（`sherpa-onnx-paraformer-zh-small-2024-03-09`） | `csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09`；`k2-fsa/sherpa-onnx` Releases | 遵循 FunASR / Paraformer 上游模型许可 |
| Pyannote segmentation 3.0（`sherpa-onnx-pyannote-segmentation-3-0`） | `k2-fsa/sherpa-onnx` Releases | MIT License，Copyright (c) 2022 CNRS |
| Zipformer audio tagging（`zipformer-small-2024-04-15`） | `OpenRecode/TaoSheng-models` 镜像；`k2-fsa/sherpa-onnx` Releases | 遵循上游音频标签模型卡许可（k2-fsa/sherpa-onnx） |
| 3D-Speaker CAM++（`campplus.onnx`） | 上游 `0xCoach/TaoSheng` 仓库 `app/src/main/assets/voiceprint/campplus.onnx` | Apache License 2.0（3D-Speaker / 涛声上游随包） |
| Silero VAD（`silero_vad.onnx`） | 上游 `0xCoach/TaoSheng` 仓库 `app/src/main/assets/silero_vad.onnx` | MIT License，Copyright (c) 2020-present Silero Team |

## 运行时依赖

| 组件 | 说明 |
| --- | --- |
| sherpa-onnx HarmonyOS HAR（`sherpa_onnx` 1.13.3） | 本地离线语音识别、VAD、说话人分段与环境音推理；Apache-2.0（k2-fsa/sherpa-onnx） |
| OpenHarmony / HarmonyOS SDK 与 `@ohos/hypium` | 遵循各自随 SDK 附带的许可证 |

## 可选 NPU 模型

`entry/src/main/resources/rawfile/npu_om/` 与 `npu_om128/` 下的 `.om` 文件是针对特定麒麟设备离线转换的模型，不属于本仓库源码与默认下载内容；如自行生成或分发，请同时遵守原 SenseVoice / FunASR 模型的许可条款。