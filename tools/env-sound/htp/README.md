# Android 环境音模型构建与验证

加速图只支持 Zipformer-small 2024-04-15 的 10 秒输入，形状为 1 × 1000 × 80。其他长度继续用原 CPU 路径，不补齐、不截断。安卓正式构建可使用经校验的资源包，当前只在 SM8650 的后台模式启用。详见 [构建入口](../../qnn8/README.md)。这里不分发任何权重、SDK、样本或厂商运行库。

## 构建顺序

以下命令在本目录运行。示例中用环境变量指定已下载的上游浮点模型和新的工作目录。测试版本为 Python 3.11 以上、ONNX 1.17、ORT 1.22.1、NumPy 1.26.4、JDK 21、QAIRT 2.40。不要使用 Python 的 -O 模式。

```sh
python prepare.py "$MODEL" "$WORK"
python kirin.py "$WORK/mobile.onnx" "$WORK/kirin.onnx"
python test_pack.py
```

1. `prepare.py` 只接受指定摘要的原始浮点 ONNX。固定特征帧数并移除空张量。两个后端共用数值稳定的 Softplus 写法，避免计算大正数的指数。只有通用候选图会额外改写位置索引和归约等运算。
2. 在已配置 QAIRT 的 Linux 环境中，把 `sstable.onnx` 用 `qnn-onnx-converter` 转为 `zstable.cpp` 和配套二进制。参数为 `--input_layout x NTF --float_bitwidth 16 --no_simplification`。用 `qnn-model-lib-generator` 生成 x86_64-linux-clang 模型库，随后用 `qnn-context-binary-generator` 和 `libQnnHtp.so` 分芯片生成文件。扩展库为 `libQnnHtpNetRunExtensions.so`，图名 zstable、VTCM 8 MiB。SM8650 使用 O=3，其他目标 O=1。SoC 与 DSP 编号见 `targets.py`。不要直接复用其他芯片的二进制。
3. 把六个输出命名为 `SM编号.bin`。紧接着在同目录执行下列步骤。清单必须由可信构建产生，不能只信任下载文件自己附带的摘要。

```sh
for chip in 8450 8475 8550 8650 8750 8850; do
  qnn-context-binary-utility --context_binary="$WORK/SM$chip.bin" --json_file="$WORK/SM$chip.meta.json"
done
python targets.py "$WORK" > "$WORK/targets.json"
python pack.py "$WORK" "$WORK/targets.json" "$WORK/bundle" --kirin "$WORK/kirin.onnx"
javac --release 11 -d "$WORK" ../../../app/src/main/java/app/resound/envsound/EnvRestore.java EnvCandidate.java
java -cp "$WORK" EnvCandidate SM8650 qcom
```

## 还原与验证

- 用 `EnvCandidate` 选择候选项。骁龙必须精确匹配。麒麟或卓易通标识只允许尝试探测。品牌本身不证明有可用的 NPU。未知机型沿用 CPU。
- 调用 `java -cp "$WORK" app.resound.envsound.EnvRestore 芯片编号 公共文件 差量文件 公共文件SHA256 差量文件SHA256 输出路径`。麒麟候选编号为 0。传入私有目录内的路径。构建工具固定整包摘要，应用固定公共文件、设备差量与还原文件的摘要。
- 输入为大端整数。公共文件由 ENVPOOL1、32 位块数和 zlib 压缩的 256 字节块序列组成。差量头由 ENVDIFF2、芯片编号、目标字节数、公共池块数、引用数、公共文件和目标文件各 32 字节 SHA-256 组成。后接一个 zlib 流，依次存每个引用前的原文字节数、从 0 开始累加的有符号 32 位块编号差、全部原文。公共块从 1 编号。解析器限制长度、目标位置、块编号和解压终点。目标文件验证通过后才会在同目录原子替换。
- `kirin.py` 将大矩阵变为与 HTP 兼容的 FP16 排列，补入的权重列在计算前去掉，不改音频。加载时应先常量折叠。该图是 NNAPI 候选，不是华为 HiAI OM。Android 端用 NDK API 29 以上和带 NNAPI 的 ORT 编译 `nnapi_probe.cpp`，链接 `-lonnxruntime -lneuralnetworks`。参数是还原的模型和小端 float32 特征文件，每窗输出 527 个小端 float32 分数。非零退出时丢弃全部输出。工具禁用 CPU 回退。即使探测通过，也要核实厂商驱动实际执行位置和结果。
