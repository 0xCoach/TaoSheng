# 中文流式转写组件

可单独构建 CPU 组件，也可在独立 debug 包中验证其他引擎。未提供组件的构建沿用原有识别流程。代码库不提供模型、编译后的图或厂商二进制文件。

## 准备

- 使用 JDK 21、Android NDK 28.2.13676358，设置 `ANDROID_HOME`。
- `SDK` 指向 [VoxNexus-sherpa-mnn v0.1.1](https://github.com/VoxNexusAI/VoxNexus-sherpa-mnn/releases/tag/v0.1.1) 的 Android arm64-v8a SDK 解压目录，应包含 `include`、`lib`、`licenses`、`LICENSE` 和 `NOTICE`。
- `MODEL` 使用 [中文流式模型的 MNN 文件](https://huggingface.co/voxnexusai/VoxNexus-ASR-zh-28M-v1/tree/7f6646a3e3958a53f79a0959e31db25fe3bf2777/mnn)，将模型的 `LICENSE`、`NOTICE` 与三个模型文件和 `tokens.txt` 放在同一目录。使用前查阅对应许可。
- `OUT` 使用仓库外专用的空输出目录。`OFFLINE` 沿用已有本地识别验证资产，包含基础识别器和 `asr-test.wav`。基础识别器承担失败回退。
- 验证 V75 时，另需上述引擎同版本源码根目录 `ENGINE`、QAIRT 2.40.0.251030 根目录 `QAIRT` 和已验证的 SM8650 编码器上下文 `GRAPH`，同时使用已有的 `dualNative` 运行库目录。上下文必须匹配 `htp/io.inc` 和脚本内的 SHA-256。公开的 MNN 文件不能直接作为该图使用。

## 集成 CPU 组件

设置 `ENGINE` 为上面 SDK 同版本的源码根目录，`MNN` 为 MNN 3.6.2 源码目录，包含 schema/current 和 3rd_party/flatbuffers。模型文件保持原样，首次使用时在独立识别进程校验摘要。预处理参数只驻留在内存。编译器仅对点积内核启用 dotprod。不要对整个动态库使用 `-march=armv8.2-a+dotprod`。

```sh
bash tools/vox-asr/build.sh "$SDK" "$MODEL" "$OUT" "$ENGINE" "$MNN"
./gradlew -PlocalAsrValidation -PofflineModels="$OFFLINE" -PvoxCpuNative="$OUT" \
  :app:assembleDebug :app:assembleDebugAndroidTest
```

在无适配加速器且支持点积的 ARM64 测试设备上运行 `app.resound.transcribe.local.UnsupportedCpuTest`。用例会在独立验证包的私有目录模拟词表不可安装，校验本次请求完成和后续请求不再重试。

完整版构建可加 `-PvoxCpuNative="$OUT"` 或单次设置 `TAOSHENG_VOX_CPU_NATIVE`。与已有离线模型和加速库构建参数配合使用。CPU 组件目录、验证目录分开使用。`-PvoxNative` 只用于下面的独立评测，不能与 CPU 组件混用。

使用和分发前检查模型随附的 LICENSE、NOTICE 和 SDK 许可，并按要求完成登记。CPU 组件包含许可、声明及关于页署名。商用登记入口见 [VoxNexus](https://voxnexus.ai/community-license/register)。

## 独立评测包的构建和运行

仅测 CPU 时在仓库根目录执行以下命令。

```sh
bash tools/vox-asr/build.sh "$SDK" "$MODEL" "$OUT"
./gradlew -PlocalAsrValidation -PofflineModels="$OFFLINE" -PvoxNative="$OUT" \
  :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest \
  --tests app.resound.transcribe.local.VoxTokensTest
```

具备 V75 制品时改用以下命令。脚本只在临时目录中适配单流编码入口，编译后删除临时源文件。

```sh
bash tools/vox-asr/build.sh "$SDK" "$MODEL" "$OUT" "$ENGINE" "$QAIRT" "$GRAPH"
./gradlew -PlocalAsrValidation -PofflineModels="$OFFLINE" -PdualNative="$DUAL" \
  -PvoxNative="$OUT" :app:assembleDebug :app:assembleDebugAndroidTest
```

安装上述两个 debug 测试包后，可在已选定的测试设备上运行以下用例。

```sh
adb shell am instrument -w -e class app.resound.transcribe.local.VoxDeviceTest \
  app.resound.validation.vox.test/androidx.test.runner.AndroidJUnitRunner
```

## 如何确认执行路径

使用 `-PvoxNative` 时，只有显式设置 `CandidateRequest` 的中文或自动语言测试请求才进入验证路径。测试通过 CPU 请求入口复用基础识别器的回退逻辑，实际执行路径以返回值为准。

- CPU 验证要求 `candidateChunks == chunks`、`candidateFallbacks == 0`、`acceleratorRuns == 0`。
- V75 验证要求 `candidateChunks == chunks`、`candidateFallbacks == 0`、`acceleratorRuns >= chunks`。该图只执行编码器。特征计算、解码和搜索仍在 CPU 上进行。
- 在新样本上检查 `resumedChunks == 0`。恢复的块不计入当前运行次数。遇到回退或其他转写任务并发时，单独记录该轮。
- 用不同设备或缺图测试时应能回到原 CPU 识别路径。切换候选时释放原生句柄。切换识别器不会复用上一个识别器的断点。
