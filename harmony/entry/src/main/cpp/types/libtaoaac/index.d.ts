/**
 * native 转码模块：WAV(PCM16 单声道) → M4A(AAC-LC)。
 *
 * encodeWavToM4a 返回 >=0 表示产出文件字节数；<0 为错误码（-1 输入打不开、
 * -2 格式不支持、-4 输出打不开、-1x 编码器、-2x 封装），调用方据此退回 WAV。
 */
export const encodeWavToM4a: (inputPath: string, outputPath: string, bitrate: number) => number;

/**
 * 返回编码器实际会用的码率（把期望值夹进本机能力区间）。
 * UI 的体积预估必须用它，否则预估和落盘文件会对不上。
 */
export const aacBitrate: (want: number) => number;

/** 调试：用 MindSpore Lite C API 探测 NNRT 设备并按 mode 构建/推理指定 .ms 模型，返回摘要串。 */
export const msliteProbe: (modelPath: string, mode: string) => string;

/** 调试：加载 dir 下 sv_chunk0..6.ms 并在 NPU 上链式推理，返回摘要串。 */
export const msliteChain: (dir: string, mode: string) => Promise<string>;

/** 调试：CANN Kit 单模型探测（.om），返回摘要串。 */
export const cannProbe: (path: string, mode: string) => Promise<string>;

/** 调试：CANN Kit 7 段 .om 链式推理（合成输入），返回摘要串。 */
export const cannChain: (dir: string, mode: string) => Promise<string>;

/** 调试：#256c 帧数缩放探针：加载 dir/sv_chunk0..6.om（帧数由 OM 决定），合成输入多次计时逐段耗时。 */
export const cannScale: (dir: string, mode: string) => Promise<string>;

/** 调试：#259 短帧对齐探针：同一批真实短句分别跑 404 基线与 T64 OM，比对 logits/tokens/text。 */
export const cannRealAlign: (wavDir: string, dir404: string, dir64: string, mode: string) => Promise<string>;

/** 调试：#260 动态形状 OM 探针：chunk1 多 profile 加载/按 T 选 profile/与静态 T128、T404 逐元素对比。 */
export const cannDyn1: (dynDir: string, dir128: string, dir404: string, mode: string) => Promise<string>;

/**
 * 生产：加载 SenseVoice NPU 7 段 .om（dir/sv_chunk0..6.om）与 tokens 文本。
 * 返回 "OK\t<loadMs>" 或 "ERR\t<reason>"。
 */
export const npuInit: (omDir: string, tokensText: string, flags?: string, shortDir?: string) => string;

/**
 * 生产：对一段 16k 单声道归一化样本（最长约 24s）做 NPU 离线识别。
 * 返回 "OK\t<lang>\t<text>" 或 "ERR\t<reason>"。
 */
export const npuTranscribe: (samples: Float32Array) => string;

/** 生产：查询 NPU 引擎加载状态。 */
export const npuStatus: () => string;

/** 生产：释放 NPU 模型与张量（worker 释放前调用）。 */
export const npuRelease: () => void;

/** AudioTagging（睡眠/环境声）显式生命周期接口：用完必须 destroy，避免 native heap 泄漏。 */
export interface TagEvent {
  name: string;
  index: number;
  prob: number;
}

export interface TagAudio {
  samples: Float32Array;
  sampleRate: number;
}

export const createAudioTagging: (config: object, mgr?: object) => object;
export const audioTaggingCreateOfflineStream: (handle: object) => object;
export const audioTaggingAcceptWaveform: (stream: object, audio: TagAudio) => void;
export const audioTaggingCompute: (handle: object, stream: object, topK: number) => TagEvent[];
export const audioTaggingDestroyOfflineStream: (stream: object) => void;
export const audioTaggingDestroyTagger: (handle: object) => void;

/** 声纹 campplus 嵌入（全局单 extractor；每次调用创建的 stream/embedding 用后即销毁）。 */
export const speakerEmbedInit: (modelPath: string) => number;
export const speakerEmbedSamples: (samples: Float32Array) => Float32Array;
export const speakerEmbedRelease: () => void;

/** 离线说话人分人（pyannote + campplus 聚类）；diarizeProcess 返回扁平 [start秒,end秒,speaker] 三元组。 */
export const diarizeInit: (segModelPath: string, embedModelPath: string, threads: number) => number;
export const diarizeProcess: (samples: Float32Array) => Float32Array;
export const diarizeRelease: () => void;
// #253 VAD 显式生命周期封装（vad_fix.cpp）
export function vadCreate(modelPath: string, threshold: number, minSpeech: number, minSilence: number, windowSize: number, bufSec: number): object;
export function vadAccept(handle: object, samples: Float32Array): void;
export function vadEmpty(handle: object): boolean;
export function vadFront(handle: object): object;
export function vadPop(handle: object): void;
export function vadFlush(handle: object): void;
export function vadDestroy(handle: object): void;
