# 安卓内置 SenseVoice 与说话人模型

Release 默认内置。普通 Debug 保留下载流程，指定 `-PofflineModels=/path/to/models` 或环境变量 `TAOSHENG_OFFLINE_MODELS` 时也可构建离线 Debug。构建需要 Python 3.9+ 和 JDK 21，手机无需 Python。模型不进 Git。

- 在线构建按固定提交取 [涛声 SenseVoice 手机端离线加速包](https://modelscope.cn/models/OpenRecode/TaoSheng-SenseVoice-Edge) 和原版说话人分段压缩包，校验 SHA-256 后缓存到模块构建目录下的 asr-cache。Gradle --offline 只使用缓存，不发起下载。
- 本地资源目录放 `TaoSheng-SenseVoiceSmall-INT8-CPU-QNN6-Kirin-v1.0.0.zip` 和 `sherpa-onnx-pyannote-segmentation-3-0.tar.bz2`，后者也可以用对应的 model.onnx。无需把整个目录拷进 assets。只生成经过校验的模型、词表、补充数据、许可和清单。
- 初次准备在本地从 APK 安装，已验证的文件优先复用。QNN 按 SoC 只展开本机长图。SM8650 第一次遇到符合条件的短句时后台准备短图，本条仍可走长图。K8S1 麒麟资源和 SM8650 双图资源已包含，默认构建仍使用 sherpa 单图接口。共享双图和 HiAI 仅随对应的原生构建参数启用。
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

独立离线 Debug 包和 Release 包可以传入 `-PdualNative`。用 macOS 的 NDK 28.2.13676358 和 QAIRT 2.40.0.251030 的头文件。运行时加载 APK 已有的 libQnnHtp 和 libQnnSystem。将以下两个压缩包核对 SHA-256 后解压到同一个外部依赖目录，不将 SDK、依赖或编译产物放进源码仓库。

- [kaldi-native-fbank v1.22.4](https://codeload.github.com/csukuangfj/kaldi-native-fbank/tar.gz/refs/tags/v1.22.4) `257fea639585ca6ee00860493bb9d7ab32488b8a5407ffe434c1f361ea545fae`
- [Kiss FFT](https://codeload.github.com/mborgerding/kissfft/zip/febd4caeed32e33ad8b2e0bb5ea77542c40f18ec) `497103e664168ebe39580b757adbe616f6cf85a16572af581ca7bc42d0ab13fd`

以下变量均使用绝对路径，DUAL 指向单独的输出目录。

```sh
bash tools/qnn8/dual/build.sh "$DEPS" "$QAIRT/include/QNN" "$DUAL"
./gradlew --offline -PofflineModels="$MODELS" -PlocalAsrValidation -PdualNative="$DUAL" :app:assembleDebug :app:assembleDebugAndroidTest
```

采样版使用 `./gradlew -Pprofileable -PdualNative="$DUAL" :app:assembleRelease`，与已安装版本核对签名后才可覆盖。Release 不传原生库目录时使用原有加载器。

独立 Debug 验证包沿用上面的 BundledDeviceTest。SM8650 上先验证短句，再用 10 秒 PCM 核对服务 PID、模型累计加载数保持不变。查看 TaoDual 日志，确认同一进程只打印一次加载、先后完成 graph=133 和 graph=500。仅出现安装成功或有转写文本不足以证明两张图均已执行。其余五种骁龙只在内置离线模型的独立验证包中尝试对应的短图。

## 麒麟 HiAI 自动试用

需要外部华为 HiAI DDK 6.0.1.0、K8S1 解码与 SenseVoice 前端头文件（文件名和摘要见 kirin/headers.sha256）。KIRIN 为单独的外部输出目录。原生构建使用 macOS 和 Android NDK 28.2.13676358，SDK 与模型数据不提交。

```sh
bash tools/qnn8/kirin/build.sh "$HIAI_ROOT" "$K8S1_HEADERS" "$KIRIN"
./gradlew --offline -PofflineModels="$MODELS" -PdualNative="$DUAL" -PkirinNative="$KIRIN" :app:assembleRelease
```

正式包不传 `-Pprofileable`。构建后核对签名、两份原生库及声明，确认清单未开启采样。当前 HiAI 库仅按 4 KiB 页对齐，仅在 4 KiB 页设备尝试加载。其他页大小或页大小未知时跳过 HiAI。

首次使用本机自动语言转写时，如果设备标识命中华为、荣耀、麒麟或相关容器且没有匹配的 QNN，独立转写服务按需测试 HiAI。自检使用包内 3 秒语音，不访问个人录音作为测试样本。选择 CPU 可关闭尝试。如果容器完全隐藏机型和运行环境，可能无法命中。DDK 以 NPU 设备类型逐片校验和加载 OM，执行七片推理。只对通过文本检查的图尝试转写。每张图按系统指纹、安装包更新时间和模型摘要缓存检查结果。自检日志使用 TaoKirin，驱动层是否真正调度 NPU 需另行核实。

在目标设备上分别测试短句与 10 秒以上的音频，确认 128 和 404 两组的执行记录，区分自检、实际执行、降级和超时。检查 107/108 与 400/401 帧边界、手动 CPU、重新安装后复测、无驱动回退。不要把 CPU 识别成功视为 NPU 验证通过。

## 跨机型验证

仅 Android 10 及以上的 ARM64 设备。安卓 12 起才能按系统提供的 SoC 标识匹配 QNN。先核对真实芯片和驱动，不能按品牌推断。验证包的包名是 `app.resound.validation`，与日常版隔离。以下命令中的原生库按上文构建。

```sh
./gradlew --offline -PofflineModels="$MODELS" -PlocalAsrValidation -PdeviceProbe \
    -PdualNative="$DUAL" -PkirinNative="$KIRIN" :app:assembleDebug :app:assembleDebugAndroidTest
mkdir -p "$DIR"
cp app/build/outputs/apk/debug/app-debug.apk "$DIR/TaoSheng-Validation.apk"
cp app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk "$DIR/TaoSheng-Validation-test.apk"
```

- 只支持装 APK 的云真机，安装第一个包，打开「涛声转写自测」并点「开始离线自测」。只申请唤醒锁。分别运行两次 3 秒和两次 12 秒语音，截取含型号、芯片、用时、实际选路与关键词命中数的结果。12 秒由内置 3 秒样本重复组成，只验证选路。关键词命中不能替代字错率。
- 有 ADB 时使用下面的对照命令。先用内置样本确认设备可用，再用同一批有标注的短句和连续录音比较。只安装独立验证包和对应测试 APK。省略 `--apks` 可以复用已安装的版本。运行期间不要手动启动自测。
- 不传 `-PdeviceProbe` 可保留完整应用的调试入口和后台任务。要验证应用内自动准备模型或说话人功能，用这个构建。默认采样版和普通发布版都不包含自测界面。

```sh
python3 tools/qnn8/device_matrix.py --serial "$SERIAL" --apks "$DIR" \
    --aapt "$ANDROID_HOME/build-tools/36.0.0/aapt" --out "$DIR/smoke.json"
python3 tools/qnn8/device_matrix.py --serial "$SERIAL" --cases "$CASES" --out "$DIR/clips.json"
python3 tools/qnn8/device_matrix.py --serial "$SERIAL" --cases "$CASES" --power --out "$DIR/power.json"
```

使用新输出文件。每组至少两段 16 kHz 单声道有符号小端 PCM16，无文件头，每段最长 5 分钟，每组最多 128 MiB。文件名使用字母、数字、下划线和连字符，配对 `name.pcm` 与 UTF-8 `name.ref`。按文件名排序，使用无个人信息的公开语料。只传 PCM 到指定设备，脚本结束时清除本次私有样本目录和逐条转写文件。报告保留样本名、输入摘要、识别结果摘要及汇总，不保存原文。设备断连时需检查验证包内是否残留本次文件。

基准组使用独立 QNN 长图或串行 CPU，自动组使用实际选路。每轮重启验证包。模型准备耗时单列，首请求含冷服务加载。除首次加载外，切换后端、恢复和重试不计入热推理。`pairedWarm` 按两边都符合条件的同一批样本汇总，给出中位数和 P95。`installedModelsKiB` 是测试时整个模型目录的分配量，可能含基准组或旧文件。`pssKiB` 是服务进程快照，不包含全部加速器内存。`cpuMs` 为相同进程的累计 CPU 时间。

- SM8650 上核对同一进程的 `driverSignals`、两张图执行次数和加载次数。其他五种骁龙核对各自的 Stub、CDSP FastRPC 打开同代 Skel 的日志、sherpa QNN 记录及短图命中。系统过滤日志时标记待核实。单独看到库名不足以证明执行成功。
- HiAI 接口返回、CPU 回退和驱动是否真正调度 NPU 分开判断。无适配驱动的设备检查是否稳定选择 CPU。自动分块沿用原有停顿边界，额外切分只在 `ShortPauseDeviceTest` 显式开启。
- `--power` 仅用于拔电、无线调试的真机。按基准、自动、自动、基准的顺序跑四轮，保持亮度、温度和后台负载相近。从模型安装后到整批识别完成读取整机电量计，单位为微安时。充电、电量计不可用、数值反升或没有可辨变化时返回空值。不同机型分别比较，不用模拟器或 CPU 毫秒推算续航。

## 可选的环境音加速

在仓库根目录执行，使用 Python 3.11 以上版本。第四个参数是与 [stage.py](../env-sound/htp/stage.py) 中 SHA-256 一致的资源包。权重和厂商库均由本地构建环境提供。

```sh
bash tools/qnn8/dual/build.sh "$DEPS" "$QAIRT/include/QNN" "$NATIVE" "$ENV_HTP_ZIP"
./gradlew --offline -PofflineModels="$MODELS" -PdualNative="$NATIVE" -PkirinNative="$KIRIN_NATIVE" :app:assembleRelease
```

不传第四个参数时请使用新的输出目录，环境音继续走 CPU。环境音的 CPU 模型和类别表仍按原流程准备。检查 release 的 BuildConfig.ENV_HTP、APK 内 assets/env-htp/ 及 libtaosheng_dual.so 的 EnvHtpNative 入口。用真机核实独立进程执行与失败回退，验证边界见 [交付说明](../../docs/任务卡/070-环境音NPU实验-交付说明.md)。
