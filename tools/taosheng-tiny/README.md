# TaoSheng Audio Tiny 的 Android 本地构建

这里使用 Scene Lab 0.9.14 的原始编码器和对应的校准参数。版本仅指声音模型。构建前请阅读 [资产说明与来源](../../app/src/main/assets/taosheng-tiny/NOTICE.txt) 和 [EfficientAT MIT 许可](../../app/src/main/assets/taosheng-tiny/EfficientAT-LICENSE.txt)。保留原样包的使用范围说明，公开再分发与商业使用许可仍需核实。原始录音和训练集不参与构建。

## 重建 arm64-v8a

在仓库根目录执行。需要 Android NDK 28.2.13676358、Python 3.12 和 NumPy 1.26.4。将 `ANDROID_NDK_HOME` 指向 NDK 根目录，`ORT_HEADERS` 指向 ONNX Runtime 1.28 头文件目录，其中应有 `onnxruntime_cxx_api.h`、`onnxruntime_c_api.h` 及其引用的头文件。可设置 `PYTHON` 选择 Python 解释器。

```sh
sh tools/taosheng-tiny/build.sh
```

脚本核对 APK 资产 `taosheng-tiny/taosheng-scene.onnx` 与本目录 `heads.npz` 的 SHA-256，在临时目录生成参数，链接仓库已有的 `libresound_asr_ort.so`，检查依赖和 JNI 导出后替换 `app/src/main/jniLibs/arm64-v8a/libtaosheng_tiny.so`。NDK 目标 API 28，ELF 段按 16 KiB 对齐。只将校准参数编入库中，无需将 `heads.npz` 打入 APK。替换编码器时，需同时复核校准参数、`src/weights.py` 和 `TinyEngine.kt` 的摘要及 JNI 长度约束。

## 输入与返回值

每次传入单声道 16 kHz PCM16 的一段有效范围，长度 1 到 288000 点。每 48000 点调用一次编码器，末尾按实际长度提取特征。常量窗的 63 个输出为零。完整分析使用 `ts_inspect`，仅需标签时使用 `ts_labels`。

返回数组先放 [bridge.h](src/bridge.h) 中 `ts_report` 的 15 个字段值（含 6 个标签位图），再放 `ts_review` 的 3 个字段值。位置均相对于传入的片段起点。其后每窗依次为 36 个 scores、4 个 adjusted、16 个 projection、7 个 ambience。无补齐行，未评估的媒体或插话结果为 -1。JNI 失败要保留原话并交由调用方处理。

## 本机接口测试

macOS 上使用 JDK 21 并设置 `JAVA_HOME`。另将 `ORT_DYLIB` 指向本机支持 ORT API 28 的动态库，将 `KOTLIN_CP` 设为 Kotlin 编译器、标准库和编译器依赖的类路径。复用前述头文件和 Python 环境，运行以下命令。

```sh
sh tools/taosheng-tiny/tests/host.sh
```

测试用文件流代替 Android 的资源读取，编译应用的 Kotlin 入口和 JNI 源文件，使用合成信号验证边界、并发与释放行为。Android 动态链接、设备速度和耗电需另行验证。
