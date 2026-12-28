# 安卓内置 SenseVoice 与说话人模型

Release 默认内置。普通 Debug 保留下载流程，指定 `-PofflineModels=/path/to/models` 或环境变量 `TAOSHENG_OFFLINE_MODELS` 时也可构建离线 Debug。构建需要 Python 3.9+ 和 JDK 21，手机无需 Python。模型不进 Git。

- 在线构建按固定提交取 [涛声 SenseVoice 手机端离线加速包](https://modelscope.cn/models/OpenRecode/TaoSheng-SenseVoice-Edge) 和原版说话人分段压缩包，校验 SHA-256 后缓存到模块构建目录下的 asr-cache。Gradle --offline 只使用缓存，不发起下载。
- 本地资源目录放 `TaoSheng-SenseVoiceSmall-INT8-CPU-QNN6-Kirin-v1.0.0.zip` 和 `sherpa-onnx-pyannote-segmentation-3-0.tar.bz2`，后者也可以用对应的 model.onnx。无需把整个目录拷进 assets。只生成经过校验的模型、词表、补充数据、许可和清单。
- 初次准备在本地从 APK 安装，已验证的文件优先复用。QNN 按 SoC 只展开本机长图。SM8650 第一次遇到符合条件的短句时后台准备短图，本条仍可走长图。K8S1 麒麟资源和 SM8650 双图资源已包含，默认构建仍使用 sherpa 单图接口。共享双图验证包另见下方，未启用 HiAI。
- 说话人分段与转写共用现有开关和任务状态，环境声音识别属于其他功能。原有调试用差量入口仅供复测，不要同时指定两种资产。

```sh
./gradlew :app:assembleRelease
./gradlew --offline -PofflineModels=/path/to/models -PlocalAsrValidation :app:assembleDebug :app:assembleDebugAndroidTest
adb shell am instrument -w -e class app.resound.transcribe.BundledDeviceTest app.resound.validation.test/androidx.test.runner.AndroidJUnitRunner
```

## 旧版单独差量验证方法


SM8650 使用 133 帧短图，最多接收 116 帧。按送入识别器的实际 16 kHz 采样点计算，25 ms 窗长、10 ms 步长、不补边，LFR 每 6 帧合成一帧。保留 17 帧约 1.02 秒余量，111759 个采样点可进短图，111760 个采样点起使用 500 帧长图。不会为短图新增切点。

TSQDELTA 路径仅在指定差量目录的独立 Debug 验证包启用。使用 sherpa-onnx 的 [QNN 二进制发布](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models-qnn-binary) 中 SM8650 的 30 秒和 8 秒 SenseVoice 2024-07-17 INT8。两者的 tokens.txt 相同。编译时用空目录单独存放差量，不要传入模型或音频目录。

```sh
mkdir -p "$WORK/assets"
python3 tools/qnn8/pack.py "$BASE/model.bin" "$SHORT/model.bin" "$WORK/assets/sm8650-8.qdelta"
./gradlew -PlocalAsrValidation -Pqnn8Assets="$WORK/assets" :app:assembleDebug :app:assembleDebugAndroidTest
```

生成器读取两个完整模型并建立 128 字节块索引，只在电脑上运行。不同 zlib 实现可能产生不同的压缩流，生成结果必须与应用清单逐字节对应，否则验证包拒绝安装短模型。

## TSQDELTA v1

固定 120 字节头，小端序，整数均为 32 位。没有路径、可执行数据、可选字段或尾随数据。

| 字节偏移 | 字段 | 本验证包 |
|---|---|---|
| 0 | 八字节 ASCII | TSQDELTA |
| 8、12、16、20 | 格式版本、芯片编号、模型版本、精度位数 | 1、8650、20240717、8 |
| 24、28 | 基础和目标输入帧数 | 500、133 |
| 32、36 | 基础和目标文件字节数 | 255995904、253992960 |
| 40、44 | 指令数、未压缩字面量字节数 | 22208、9656832 |
| 48、52 | 两段 zlib 流各自的压缩字节数 | 指令在前，字面量在后 |
| 56、88 | 基础、目标文件的原始 SHA-256 值 | 各 32 字节 |

指令流逐条给出有符号偏移和正长度。偏移 -1 表示顺序读字面量，否则从基础文件指定偏移读取。读写长度及非负偏移按 128 字节对齐。应用内置可信清单固定整个补丁、基础文件、目标文件和词表的摘要。补丁最多 16 MiB，指令至多 262144 条，字面量至多 32 MiB。检查复制范围、剩余输出、两段流结束、无多余输入、精确总量。目标按 128 KiB 缓冲流式写入同目录临时文件，校验后同步、原子替换并写独立就绪标记。中断后忽略未完成文件，重新安装基础模型时一起清除。任何拒绝都不删除基础模型。

## 复测

1. 在独立验证包准备 SM8650 基础模型。运行 `python3 tools/qnn8/corpus.py "$EVAL_ALI_FAR" "$WORK/corpus"`，需要 ffmpeg 的 libopus。使用远场第一个声道，取两端各 150 毫秒无其他标注的片段，固定种子分时长抽样。将 corpus 和 pcm 两目录放进验证包私有 files 目录。另用 --holdout 输出到 "$WORK/holdout/corpus"，将整个 holdout 放进 files，选取同会议不同片段。避免覆盖已有文件。
2. 每组使用新服务进程。指定 `adb shell am instrument -w -e class app.resound.transcribe.QnnShortDeviceTest -e mode install app.resound.validation.test/androidx.test.runner.AndroidJUnitRunner` 安装并复核模型。改用下表模式采集，每次立即导出验证包 files/bench.tsv 和 files/battery.tsv。若系统冻结测试进程，将验证包保持在前台重测。
3. TSV 各列为文件名、实际采样点、服务 PID、短块数、累计加载数、加载毫秒、推理毫秒、请求微秒、服务累计 CPU 毫秒、文本。核对同一 PID 的 HTP V75 Stub、FastRPC CDSP 打开 Skel 日志和 sherpa QNN 图加载记录。记录 dumpsys meminfo 和进程状态中的 VmHWM。电池列为单调毫秒、是否充电、系统电量计和瞬时电流，仅供整机对照。
4. 运行 `python3 tools/qnn8/score.py "$WORK/corpus/labels.tsv" baseline.tsv auto.tsv`。文字按 NFKC 转小写并保留字母和数字，计算总编辑距离除以标注总字符数。固定文件顺序及采样点数量，保留空转写。模型加载和第一条不计入热耗时。

| 模式 | 内容 |
|---|---|
| 30、auto | 115 段 Ogg 基准与自动分流 |
| pcm30、pcm | 同一批前 100 段原始 PCM，走共享 PCM 通路 |
| pcmHold30、pcmHold | 另选的 47 段 PCM，含 4 段长句 |
| mixed30、mixed | 8 段极短和 8 段长句交替 |
| cold30、cold | 仅第一段，分别测试进程冷启动 |
| recover | 专用故障注入断言，需在短模型加载期间让独立测试服务退出，确认新服务用长模型完成同一请求 |

## SM8650 共享上下文验证包

独立离线 Debug 包或显式启用采样的 Release 包可以传入 `-PdualNative`。用 macOS 的 NDK 28.2.13676358 和 QAIRT 2.40.0.251030 的头文件。运行时加载 APK 已有的 libQnnHtp 和 libQnnSystem。将以下两个压缩包核对 SHA-256 后解压到同一个外部依赖目录，不将 SDK、依赖或编译产物放进源码仓库。

- [kaldi-native-fbank v1.22.4](https://codeload.github.com/csukuangfj/kaldi-native-fbank/tar.gz/refs/tags/v1.22.4) `257fea639585ca6ee00860493bb9d7ab32488b8a5407ffe434c1f361ea545fae`
- [Kiss FFT](https://codeload.github.com/mborgerding/kissfft/zip/febd4caeed32e33ad8b2e0bb5ea77542c40f18ec) `497103e664168ebe39580b757adbe616f6cf85a16572af581ca7bc42d0ab13fd`

以下变量均使用绝对路径，DUAL 指向单独的输出目录。

```sh
bash tools/qnn8/dual/build.sh "$DEPS" "$QAIRT/include/QNN" "$DUAL"
./gradlew --offline -PofflineModels="$MODELS" -PlocalAsrValidation -PdualNative="$DUAL" :app:assembleDebug :app:assembleDebugAndroidTest
```

采样版使用 `./gradlew -Pprofileable -PdualNative="$DUAL" :app:assembleRelease`，与已安装版本核对签名后才可覆盖。普通 Release 仍使用原有加载器。

独立 Debug 验证包沿用上面的 BundledDeviceTest。SM8650 上先验证短句，再用 10 秒 PCM 核对服务 PID、模型累计加载数保持不变。查看 TaoDual 日志，确认同一进程只打印一次加载、先后完成 graph=133 和 graph=500。仅出现安装成功或有转写文本不足以证明两张图均已执行。非 SM8650 设备仍走原有选择逻辑。

## 麒麟 HiAI 自动试用（可采样版）

需要外部华为 HiAI DDK 6.0.1.0、K8S1 解码与 SenseVoice 前端头文件（文件名和摘要见 kirin/headers.sha256）。KIRIN 为单独的外部输出目录。原生构建使用 macOS 和 Android NDK 28.2.13676358，SDK 与模型数据不提交。

```sh
bash tools/qnn8/kirin/build.sh "$HIAI_ROOT" "$K8S1_HEADERS" "$KIRIN"
./gradlew -Pprofileable -PdualNative="$DUAL" -PkirinNative="$KIRIN" :app:assembleRelease
```

首次使用本机自动语言转写时，如果设备标识命中华为、荣耀、麒麟或相关容器且没有匹配的 QNN，独立转写服务按需测试 HiAI。自检使用包内 3 秒语音，不访问个人录音作为测试样本。选择 CPU 可关闭尝试。如果容器完全隐藏机型和运行环境，可能无法命中。DDK 以 NPU 设备类型逐片校验和加载 OM，执行七片推理。只对通过文本检查的图尝试转写。每张图按系统指纹、安装包更新时间和模型摘要缓存检查结果。自检日志使用 TaoKirin，驱动层是否真正调度 NPU 需另行核实。

在目标设备上分别测试短句与 10 秒以上的音频，确认 128 和 404 两组的执行记录，区分自检、实际执行、降级和超时。检查 107/108 与 400/401 帧边界、手动 CPU、重新安装后复测、无驱动回退。不要把 CPU 识别成功视为 NPU 验证通过。
