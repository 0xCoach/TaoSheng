# 涛声 TaoSheng · HarmonyOS NEXT 原生客户端

这是 [涛声 TaoSheng](https://github.com/0xCoach/TaoSheng) 的 HarmonyOS NEXT 原生实现（ArkTS / ArkUI / C++），面向纯血鸿蒙手机，不依赖卓易通等安卓兼容层。界面、数据格式与交互尽量对齐 Android 原版，并针对鸿蒙的后台保活、权限、桌面卡片与本地语音能力做了原生适配。

> 当前目录是社区移植代码，默认以独立包名 `app.resound.harmony` 构建，不与 Android 版 `app.resound` 冲突；本目录不包含任何签名材料、账号或 API Key。

## 功能概览

- **常驻录音与转写**：全天人声分段、云端转写（自定义兼容 OpenAI 的接口）与本地离线转写，支持 WiFi-only、重试与断点续转。
- **本地语音能力**：SenseVoice / Paraformer 离线识别、Silero VAD、pyannote 说话人分段、CAM++ 声纹、环境声音识别；可选麒麟 NPU 加速（见下）。
- **整理与记忆**：按天整理事件 / 记忆，支持自定义整理模型、技能与提示词、专题、回顾、问问（基于当天记录检索问答）。
- **待办与提醒**：自然语言新增待办、强提醒（系统代理提醒）、一键加手机日历、桌面「今日待办」卡片。
- **睡眠监测**：夜间自动进入睡眠监测，记录鼾声、梦话、环境声音、夜间报告与多夜趋势。
- **位置足迹**：记录全天位置、在家/地点停留与路线事件（仅保存在本机）。
- **备份与同步**：本机加密备份、原版涛声备份导入、坚果云推送与邮箱推送（格式与原版对齐；凭据由用户在设置页填写）。
- **桌面卡片与快捷控制**：录音快捷卡片（暂停 / 继续 / 记一下 / 加待办）与今日待办卡片。
- **高级诊断**：对齐原版格式的问题记录导出，并附带鸿蒙设备与权限补充信息。

## 环境要求

- DevEco Studio（支持 HarmonyOS 6.1.1(24) 及以上；本目录 `targetSdkVersion` 为 `26.0.0`）
- 一个 HarmonyOS 真机（已实测华为 HarmonyOS 7.0 真机）
- ohpm（DevEco Studio 自带）与 SDK 的 `hdc`、`hvigorw`

## 构建与运行

1. 下载本地模型（约 360 MB，不进 Git 仓库）：

   ```bash
   python scripts/fetch_models.py
   python scripts/fetch_models.py --check   # 可选：检查模型是否齐全
   ```

2. 安装依赖：

   ```bash
   ohpm install --all
   ```

3. 在 DevEco Studio 中打开 `harmony/` 目录，进入 **File → Project Structure → Signing Configs** 勾选自动签名（为 `app.resound.harmony` 生成属于你本机的调试签名），然后运行到真机。

   也可以命令行构建未签名 HAP（需要配置本机签名后才能安装）：

   ```bash
   hvigorw assembleHap --no-daemon
   ```

   本目录的 `build-profile.json5` 故意留空 `signingConfigs`，避免把个人证书路径和口令带进仓库。如需改包名，请改 `AppScope/app.json5` 的 `bundleName`；代码里的提醒、重启等入口会从运行时读取当前包名，无需再改源码。

4. 首次启动按引导授予麦克风、通知、后台运行与位置权限；位置用于「位置足迹」，只在本地使用。

## 本地模型

标准 ONNX 模型由 `scripts/fetch_models.py` 下载到 `entry/src/main/resources/rawfile/`，脚本会按 SHA-256 校验：

| 用途 | 放置位置 | 大小 | SHA-256 |
| --- | --- | ---: | --- |
| SenseVoice 离线转写（CPU 主档） | `sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/model.int8.onnx` + `tokens.txt` | 239,233,841 B | `c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51` |
| Paraformer 中文轻量档 | `sherpa-onnx-paraformer-zh-small-2024-03-09/model.int8.onnx` + `tokens.txt` | 81,828,675 B | `3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec` |
| 说话人分段 pyannote 3.0 | `speakers-v2/model.onnx` | 5,992,913 B | `220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079` |
| 环境声音 zipformer | `env-tagging/model.int8.onnx` + `class_labels_indices.csv` | 27,038,066 B | `69304b8a1b96bbe6b7d16c24079f0732c65faf3568a14cb82a8238c709afe76c` |
| 静音检测 Silero VAD | `silero_vad.onnx` | 2,327,524 B | `1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3` |
| 声纹嵌入 CAM++ | `campplus.onnx` | 28,281,138 B | `f682b514c05d947ee3fa91cd6ec6c5c7543479a128373fa29b1faedccd21fd11` |

下载源优先级：

- SenseVoice、pyannote 分段、环境音：`OpenRecode/TaoSheng-models`（ModelScope，固定提交 `8c9fb74a04920e12bf1d43f49649a841469ad5ef`），并带 GitHub `k2-fsa/sherpa-onnx` Releases 备用源；
- Paraformer：`hf-mirror.com/csukuangfj/sherpa-onnx-paraformer-zh-small-2024-03-09`，备用 Hugging Face 原站；
- Silero VAD 与 CAM++：从上游 `0xCoach/TaoSheng` 固定提交 `0044b136ce91099f3ff8904169b37b05b0bb9f91` 的源码包中提取（与 Android 版随包文件一致）。

说明：

- 模型体积大且有各自许可证，因此不直接入库；完整校验值与备用源写死在 `scripts/fetch_models.py` 中。
- **可选 NPU 模型**：`rawfile/npu_om/sv_chunk0..6.om` 与 `rawfile/npu_om128/sv_chunk0..6.om` 是面向麒麟 NPU 的离线转换产物（约 1.9 GB，特定机型/固件相关），不在仓库和下载脚本内。缺少它们或设备不支持时，本地转写会自动回退到 CPU ONNX 模型，功能不受影响。
- 其他小体积提示词与同音词表在 `rawfile/` 中随源码提供，相关许可证见 `THIRD_PARTY_NOTICES.md`。

## 目录结构

```
harmony/
├── AppScope/                     应用级配置（包名、版本、图标）
├── entry/                        主模块
│   ├── src/main/ets/
│   │   ├── entryability/         应用入口、恢复与后台任务
│   │   ├── pages/                主壳与各功能页（ArkUI）
│   │   ├── common/               通用卡片、抽屉、Dock 等组件
│   │   ├── core/                 录音/转写/整理/备份/权限/日程等业务核心
│   │   ├── workers/              本地 ASR、声纹、环境音等 Worker
│   │   └── widget/               桌面卡片与 FormAbility
│   ├── src/main/cpp/             本地 AAC 导出、NPU/ONNX 适配等 C++ 代码
│   └── src/main/resources/       图标、字符串、页面配置、提示词与模型目录
├── scripts/fetch_models.py       本地模型下载与 SHA-256 校验
├── licenses/                     第三方许可证
├── THIRD_PARTY_NOTICES.md        第三方组件与模型声明
└── build-profile.json5           构建配置（不含签名材料）
```

## 数据与兼容性

- **原版备份**：支持导入 Android 版涛声的加密/未加密备份（`RESOUND-ENC-1` 格式，PBKDF2-HMAC-SHA256 + AES-GCM），由 `core/OrigRestore.ets` 转换到鸿蒙版本地数据。
- **坚果云 / 邮箱推送**：推送数据结构与文件命名对齐原版；推送账号、应用密码、邮箱授权码等均由用户在设置页填写，只存在本机沙箱，不预置、不上传。
- **云端整理 / 转写**：支持用户自定义兼容 OpenAI 接口的服务商与大模型配置；不内置任何 API Key。
- **本地密钥**：`core/LocalSecrets.ets` 仅在应用沙箱保存用户填写的密钥；源码里没有默认密钥，日志只记录「是否已配置」，不打印密钥值。

## 隐私与调试开关

- 默认不把转写原文、位置坐标或完整诊断正文写入系统日志；「高级诊断」仅在用户主动导出时生成文件。
- 内部真机自测用到的 `--ps ...` 调试参数（如 `selftest`、`origflow`、`crashprobe`）默认全部关闭，由 `core/Runtime.ets` 的 `allowDebugHooks` 控制；公开发布请保持为 `false`，本地自动化验收可临时改为 `true`。

## 已知限制

- 鸿蒙端目前没有接入官方云端服务，也不支持「问问」多轮工具调用的全部 Android 新特性；以本目录实际实现为准。
- 麒麟 NPU 的 `.om` 模型需要自行转换并放到 `rawfile/npu_om*`，仓库不提供二进制；默认走 CPU 模型。
- 本目录未包含 Android 版的全部自动化测试；真机回归主要在华为 HarmonyOS 7.0 真机上完成。欢迎在 Issue / PR 中补充其他机型的验证结果。
- 上游 Android 仍在快速迭代；跨端数据格式或接口变更时，需要同步更新 `core/OrigRestore.ets` 等兼容代码。

## 许可证与贡献

- 本目录遵循仓库根目录的 `LICENSE.md`（FSL-1.1-MIT，Copyright 2026 0xCoach）；向本仓库提交 PR 即适用根目录 `CLA.md`（CLA v2.0）的约定。
- 第三方模型、提示词与同音词表的许可证见 `THIRD_PARTY_NOTICES.md` 及 `licenses/`、`entry/src/main/resources/rawfile/homophones/`。