# 中文流式转写验证包

这是本地评测工具。只在独立 debug 包中启用，不改设置页、录音、分人、切段及正式包的识别器。代码库不提供模型、编译后的图或厂商二进制文件。

## 准备

- 使用 JDK 21、Android NDK 28.2.13676358，设置 `ANDROID_HOME`。
- `SDK` 指向 [VoxNexus-sherpa-mnn v0.1.1](https://github.com/VoxNexusAI/VoxNexus-sherpa-mnn/releases/tag/v0.1.1) 的 Android arm64-v8a SDK 解压目录，应包含 `include`、`lib`、`licenses`、`LICENSE` 和 `NOTICE`。
- `MODEL` 使用 [中文流式模型的 MNN 文件](https://huggingface.co/voxnexusai/VoxNexus-ASR-zh-28M-v1/tree/7f6646a3e3958a53f79a0959e31db25fe3bf2777/mnn)，将模型的 `LICENSE`、`NOTICE` 与三个模型文件和 `tokens.txt` 放在同一目录。使用前查阅对应许可。
- `OUT` 使用仓库外专用的空输出目录。`OFFLINE` 沿用已有本地识别验证资产，包含基础识别器和 `asr-test.wav`。基础识别器承担失败回退。
- 验证 V75 时，另需上述引擎同版本源码根目录 `ENGINE`、QAIRT 2.40.0.251030 根目录 `QAIRT` 和已验证的 SM8650 编码器上下文 `GRAPH`，同时使用已有的 `dualNative` 运行库目录。上下文必须匹配 `htp/io.inc` 和脚本内的 SHA-256。公开的 MNN 文件不能直接作为该图使用。

## 构建和运行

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

只有显式设置 `CandidateRequest` 的中文或自动语言测试请求才进入验证路径。测试通过 CPU 请求入口复用基础识别器的回退逻辑，实际执行路径以返回值为准。

- CPU 验证要求 `candidateChunks == chunks`、`candidateFallbacks == 0`、`acceleratorRuns == 0`。
- V75 验证要求 `candidateChunks == chunks`、`candidateFallbacks == 0`、`acceleratorRuns >= chunks`。该图只执行编码器。特征计算、解码和搜索仍在 CPU 上进行。
- 在新样本上检查 `resumedChunks == 0`。恢复的块不计入当前运行次数。遇到回退或其他转写任务并发时，单独记录该轮。
- 用不同设备或缺图测试时应能回到原 CPU 识别路径。切换候选时释放原生句柄。切换识别器不会复用上一个识别器的断点。
