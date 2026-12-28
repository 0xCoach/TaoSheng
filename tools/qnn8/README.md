# 安卓 SenseVoice 短句验证

SM8650 使用 133 帧短图，最多接收 116 帧。按送入识别器的实际 16 kHz 采样点计算，25 ms 窗长、10 ms 步长、不补边，LFR 每 6 帧合成一帧。保留 17 帧约 1.02 秒余量，111759 个采样点可进短图，111760 个采样点起使用 500 帧长图。不会为短图新增切点。

只在指定差量目录的独立 Debug 验证包启用。普通 Debug 和 Release 不包含模型差量。使用 sherpa-onnx 的 [QNN 二进制发布](https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models-qnn-binary) 中 SM8650 的 30 秒和 8 秒 SenseVoice 2024-07-17 INT8。两者的 tokens.txt 相同。编译时用空目录单独存放差量，不要传入模型或音频目录。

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
