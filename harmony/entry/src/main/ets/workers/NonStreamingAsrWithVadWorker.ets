import { ErrorEvent, MessageEvents, ThreadWorkerGlobalScope, worker, process } from '@kit.ArkTS';
import {
  OfflineRecognizer,
  OfflineRecognizerConfig,
  OfflineModelConfig,
  OfflineRecognizerResult,
  OfflineStream,
  readWaveFromBinary,
  SileroVadConfig,
  TenVadConfig,
  SpeechSegment,
  Vad,
  VadConfig,
  SpeakerEmbeddingExtractor,
  SpeakerEmbeddingExtractorConfig,
  OfflineSpeakerDiarization,
  OfflineSpeakerDiarizationConfig,
  OfflineSpeakerDiarizationSegment,
  OfflineSpeakerSegmentationModelConfig,
  OfflineSpeakerSegmentationPyannoteModelConfig,
  FastClusteringConfig,
} from 'sherpa_onnx';
import { Context } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog, hidebug } from '@kit.PerformanceAnalysisKit';
import { getOfflineModelConfig } from '../pages/NonStreamingAsrModels';
// B8-COMPILE-PROBE（临时，仅用于取证环境音接口缺失，验证后立即删除）
import {
  createAudioTagging,
  audioTaggingCreateOfflineStream,
  audioTaggingAcceptWaveform,
  audioTaggingCompute,
  audioTaggingDestroyOfflineStream,
  audioTaggingDestroyTagger,
} from 'libtaoaac.so';

const workerPort: ThreadWorkerGlobalScope = worker.workerPort;

const DOMAIN: number = 0x0001;
const TAG: string = 'AUTOTEST';

// B5：worker 脚本装载时刻，用于量「worker init 总耗时」（VAD + ASR 全部就绪）
const WORKER_LOAD_MS: number = Date.now();
const MIC_SAMPLE_RATE: number = 16000;

// ===== B7：后台保活长测状态（心跳与累计计数都在 worker 线程内维护） =====
let b7StartTs: number = 0;
let b7State: string = 'foreground';
let b7Completed: number = 0;
let b7BeatSeq: number = 0;
let b7BeatTimer: number = -1;
let b7CaptureSec: number = 0;
let b7Chunks: number = 0;
let b7InferMs: number = 0;
let b7ProbeRtf: number[] = [];
const B7_PID: number = process.pid;

let peakPssKb: number = 0;

// ===== B10：ASR-only 连续会话内存复测状态 =====
let b10Active: boolean = false;
let b10StopRequested: boolean = false;
let b10SegNo: number = 0;
let b10T0: number = 0;
let b10PeakPssKb: number = 0;
let b10PeakHwmKb: number = 0;
let b10PeakRssKb: number = 0;
let b10CsvRows: string[] = [];
const B10_PID: number = process.pid;
const B10_TARGET_SEGMENTS: number = 120;
const B10_IDLE_SAMPLES: number = 4;
const B10_IDLE_INTERVAL_MS: number = 15000;
// B10 第二轮：120 段长会话 + 节奏化（每 15 段间隙 25 s，总跨度 ≈5 min，满足拔线对照窗口）
const B10_CYCLE_SEGMENTS: number = 15;
const B10_CYCLE_GAP_MS: number = 25000;
// 启动延迟：重新启动后留 45 s 给用户拔线（拔线对照轮）
const B10_START_DELAY_MS: number = 45000;
const B10_PACED: boolean = true;
// 强制 GC 探针：验证逐段 native 增长是否可由 GC finalizer 回收
const B10_GC_PROBE: boolean = true;
const B10_CSV_FILE: string = 'b10-mem-curve.csv';

// ===== B11：成分 A 分阶段内存剖面（ASR-only 摸底轮） =====
// 对照轮只改这一个常量：1 → 2，其余配置/素材/流程完全一致，保证单变量归因。
const B11_NUM_THREADS: number = 1;
// B11 §3.2 杠杆实测：0=cpu 基线；1=关 CPU arena+mem pattern；2=关图优化（GraphOptimizationLevel=0）
// 通过 provider 字段的 `cpu:<config路径>` 语法透传，上游 session.cc 已核实支持。
const B11_PROVIDER_MODE: number = 0;
// 任务卡 §3.1「steady：连续若干段（≥10 段）」；取 12 段，两遍 b5-a1/a2/a3 正好凑满。
const B11_STEADY_SEGMENTS: number = 12;
let b11Active: boolean = false;
let b11EpochMs: number = WORKER_LOAD_MS;
let b11SegDone: number = 0;
let b11FirstDecodeLogged: boolean = false;

// ===== B12：arena off 默认化 + 三态 120 段长会话复测 =====
// provider 模式：0 = cpu 基线（可回退）；1 = 关 ORT CPU arena + mem pattern（本轮默认加载配置）
const B12_PROVIDER_MODE: number = 1;
// 线程：1 = 基线/主复测；2 = arena off 组合复测
const B12_NUM_THREADS: number = 1;
// 兜底专项：true 时故意把配置写到不可达目录，验证回退 cpu 后仍能正常识别（单独一轮构建）
const B12_FORCE_FALLBACK_TEST: boolean = false;
// 120 段 / 8 cycle × 15 段，cycle 间 25 s；音频复用 solo/dialogue/noisy
const B12_TARGET_SEGMENTS: number = 120;
const B12_CYCLE_SEGMENTS: number = 15;
const B12_CYCLE_GAP_MS: number = 25000;
const B12_START_DELAY_MS: number = 10000;
// 静置 12 × 15 s = 3 min（任务卡 §3.2 的 3–5 min 下沿）
const B12_IDLE_SAMPLES: number = 12;
const B12_IDLE_INTERVAL_MS: number = 15000;
const B12_GC_PROBE: boolean = true;
const B12_CSV_FILE: string = 'b12-longrun-curve.csv';
const B12_CONFIG_FILE: string = 'b12-ort.config';

// ===== B13：type14 paraformer-small 换装载复测 =====
// 模型档位：15 = SenseVoice（默认包，可回退）；14 = paraformer-zh-small（本轮实测档）
// 只改这一处即可切换；15 分支与 rawfile 目录保留不删。
const B13_MODEL_TYPE: number = 15;
// 两档模型本体字节（日志留痕用，与 metrics/b13-model.json 对账）
const B13_MODEL_BYTES_SENSEVOICE: number = 239233841;
const B13_MODEL_BYTES_PARAFORMER_SMALL: number = 81828675;
let b12Active: boolean = false;
let b12StopRequested: boolean = false;
let b12SegNo: number = 0;
let b12CycleNo: number = 0;
let b12T0: number = 0;
let b12PeakHwmKb: number = 0;
let b12PeakRssKb: number = 0;
let b12PeakPssKb: number = 0;
let b12CsvRows: string[] = [];
let b12ProviderState: string = 'unset';

interface ProcStatusMem {
  ok: boolean;
  vmrssKb: number;
  vmhwmKb: number;
  rssAnonKb: number;
  rssFileKb: number;
  vmswapKb: number;
  err: string;
}

/** 读本进程 /proc/self/status，一次取齐 VmRSS/VmHWM/RssAnon/RssFile/VmSwap。 */
function b11ReadProcStatus(): ProcStatusMem {
  const r: ProcStatusMem = {
    ok: false, vmrssKb: -1, vmhwmKb: -1, rssAnonKb: -1, rssFileKb: -1, vmswapKb: -1, err: ''
  };
  let fp: fileIo.File | null = null;
  try {
    fp = fileIo.openSync('/proc/self/status', fileIo.OpenMode.READ_ONLY);
    const buf: ArrayBuffer = new ArrayBuffer(8192);
    const n: number = fileIo.readSync(fp.fd, buf);
    const u8: Uint8Array = new Uint8Array(buf);
    let text: string = '';
    for (let i = 0; i < n; i++) {
      text += String.fromCharCode(u8[i]);
    }
    const lines: string[] = text.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const ln: string = lines[i];
      if (ln.indexOf('VmRSS:') == 0) {
        r.vmrssKb = b10KbOf(ln);
      } else if (ln.indexOf('VmHWM:') == 0) {
        r.vmhwmKb = b10KbOf(ln);
      } else if (ln.indexOf('RssAnon:') == 0) {
        r.rssAnonKb = b10KbOf(ln);
      } else if (ln.indexOf('RssFile:') == 0) {
        r.rssFileKb = b10KbOf(ln);
      } else if (ln.indexOf('VmSwap:') == 0) {
        r.vmswapKb = b10KbOf(ln);
      }
    }
    r.ok = r.vmrssKb > 0;
    if (!r.ok) {
      r.err = `parse-partial:rss=${r.vmrssKb}`;
    }
  } catch (e) {
    r.err = String(e);
  } finally {
    if (fp !== null) {
      try {
        fileIo.closeSync(fp);
      } catch (e2) {
        r.err += `|close:${e2}`;
      }
    }
  }
  return r;
}

/**
 * B11 分阶段采样：外部 /proc/self/status（VmRSS/VmHWM/RssAnon/RssFile/VmSwap）
 * + hidebug（PSS/native heap/arkts heap），一行一条，供 host 侧脚本解析成 CSV。
 * 不写应用私有文件：shell uid 读不到沙箱，统一走 hilog（B0/B5/B10 同一口径）。
 */
function b11Sample(stage: string, note: string): void {
  const ts: number = Date.now();
  const tRel: number = (ts - b11EpochMs) / 1000.0;
  const sp: ProcStatusMem = b11ReadProcStatus();
  let pssMb: number = -1;
  let nativeMb: number = -1;
  let arkMb: number = -1;
  try {
    pssMb = parseInt(hidebug.getPss().toString(), 10) / 1024.0;
  } catch (e) {
    log('b11_pss_error', String(e));
  }
  try {
    nativeMb = parseInt(hidebug.getNativeHeapAllocatedSize().toString(), 10) / 1048576.0;
  } catch (e) {
    log('b11_native_error', String(e));
  }
  try {
    arkMb = parseInt(hidebug.getAppVMMemoryInfo().heapUsed.toString(), 10) / 1024.0;
  } catch (e) {
    log('b11_ark_error', String(e));
  }
  hilog.info(DOMAIN, TAG,
    `[AUTOTEST] b11_stage=${stage} ts_ms=${ts} t_rel_s=${tRel.toFixed(2)} vmrss_kb=${sp.vmrssKb} vmhwm_kb=${sp.vmhwmKb} `
      + `rss_anon_kb=${sp.rssAnonKb} rss_file_kb=${sp.rssFileKb} vmswap_kb=${sp.vmswapKb} `
      + `pss_mb=${pssMb.toFixed(1)} native_mb=${nativeMb.toFixed(1)} ark_mb=${arkMb.toFixed(1)} `
      + `threads=${B12_NUM_THREADS} note=${note}`);
}

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, `[AUTOTEST] ${k}=${v}`);
}

/**
 * B12 §3.1：arena off 配置落到应用沙箱 filesDir，provider 走 `cpu:<path>`。
 * 写入失败 / 尺寸不符 / 回读校验失败 / 抛异常 一律回退 `cpu`，并把原因写进 hilog，
 * 保证原生侧不会拿到坏配置路径而 SHERPA_ONNX_EXIT(-1)。
 */
function b12Provider(context: Context): string {
  if (B12_PROVIDER_MODE == 0) {
    b12ProviderState = 'cpu_baseline';
    log('b12_provider_mode', 0);
    log('b12_provider_fallback_reason', 'none');
    return 'cpu';
  }
  const text: string = 'EnableCpuMemArena=0\nEnableMemPattern=0\n';
  // 兜底专项：不可达目录（目录不存在），openSync 必然抛错，用于验证回退路径
  const path: string = B12_FORCE_FALLBACK_TEST
    ? `${context.filesDir}/b12-unreachable/${B12_CONFIG_FILE}`
    : `${context.filesDir}/${B12_CONFIG_FILE}`;
  log('b12_provider_mode', 1);
  log('b12_fallback_test', B12_FORCE_FALLBACK_TEST ? 1 : 0);
  log('b12_ort_config_intended_path', path);
  try {
    const ab: ArrayBuffer = new ArrayBuffer(text.length);
    const u8: Uint8Array = new Uint8Array(ab);
    for (let i = 0; i < text.length; i++) {
      u8[i] = text.charCodeAt(i) & 0xFF;
    }
    const fp = fileIo.openSync(path, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
    const written: number = fileIo.writeSync(fp.fd, ab);
    fileIo.fsyncSync(fp.fd);
    fileIo.closeSync(fp);
    const st = fileIo.statSync(path);
    log('b12_ort_config_path', path);
    log('b12_ort_config_bytes', st.size);
    log('b12_ort_config_text', text.split('\n').join(';'));
    if (written != text.length || st.size != text.length) {
      b12ProviderState = 'fallback:write_size_mismatch';
      log('b12_provider_fallback_reason', `write_size_mismatch,written=${written},size=${st.size}`);
      return 'cpu';
    }
    // 回读校验：文件不可读或缺键时不让路径进入原生解析
    const rfp = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    const rbuf: ArrayBuffer = new ArrayBuffer(256);
    const n: number = fileIo.readSync(rfp.fd, rbuf);
    fileIo.closeSync(rfp);
    const ru8: Uint8Array = new Uint8Array(rbuf);
    let back: string = '';
    for (let i = 0; i < n; i++) {
      back += String.fromCharCode(ru8[i]);
    }
    log('b12_ort_config_readback', back.split('\n').join(';'));
    if (back.indexOf('EnableCpuMemArena=0') < 0 || back.indexOf('EnableMemPattern=0') < 0) {
      b12ProviderState = 'fallback:readback_verify_failed';
      log('b12_provider_fallback_reason', 'readback_verify_failed');
      return 'cpu';
    }
    b12ProviderState = 'arena_off';
    log('b12_provider_fallback_reason', 'none');
    return `cpu:${path}`;
  } catch (e) {
    b12ProviderState = 'fallback:write_exception';
    log('b12_ort_config_error', String(e));
    log('b12_provider_fallback_reason', `write_exception:${e}`);
    return 'cpu';
  }
}

/**
 * B12 逐段/逐 cycle 采样：与 B10/B11 同口径——/proc/self/status（VmRSS/VmHWM/RssAnon/RssFile/VmSwap）
 * + hidebug（PSS/native heap/arkts heap）。一行一条 hilog，供主机侧解析成任务卡规定的 CSV。
 */
function b12Point(cycle: number, seg: number, rtfMs: number, note: string): void {
  const ts: number = Date.now();
  const sp: ProcStatusMem = b11ReadProcStatus();
  let pssMb: number = -1;
  let nativeMb: number = -1;
  let arkMb: number = -1;
  try {
    pssMb = parseInt(hidebug.getPss().toString(), 10) / 1024.0;
  } catch (e) {
    log('b12_pss_error', String(e));
  }
  try {
    nativeMb = parseInt(hidebug.getNativeHeapAllocatedSize().toString(), 10) / 1048576.0;
  } catch (e) {
    log('b12_native_error', String(e));
  }
  try {
    arkMb = parseInt(hidebug.getAppVMMemoryInfo().heapUsed.toString(), 10) / 1024.0;
  } catch (e) {
    log('b12_ark_error', String(e));
  }
  if (sp.vmhwmKb > b12PeakHwmKb) {
    b12PeakHwmKb = sp.vmhwmKb;
  }
  if (sp.vmrssKb > b12PeakRssKb) {
    b12PeakRssKb = sp.vmrssKb;
  }
  if (pssMb * 1024.0 > b12PeakPssKb) {
    b12PeakPssKb = Math.round(pssMb * 1024.0);
  }
  hilog.info(DOMAIN, TAG,
    `[AUTOTEST] b12_point cycle=${cycle} seg=${seg} ts_ms=${ts} vmrss_kb=${sp.vmrssKb} vmhwm_kb=${sp.vmhwmKb} `
      + `rss_anon_kb=${sp.rssAnonKb} rss_file_kb=${sp.rssFileKb} vmswap_kb=${sp.vmswapKb} `
      + `pss_mb=${pssMb.toFixed(1)} native_mb=${nativeMb.toFixed(1)} ark_mb=${arkMb.toFixed(1)} `
      + `rtf_ms=${Math.round(rtfMs)} note=${note}`);
  b12CsvRows.push(`${cycle},${seg},${ts},${sp.vmrssKb},${sp.vmhwmKb},${sp.rssAnonKb},${sp.rssFileKb},`
    + `${sp.vmswapKb},${pssMb.toFixed(1)},${nativeMb.toFixed(1)},${arkMb.toFixed(1)},`
    + `${Math.round(rtfMs)},${note}`);
}

function median(values: number[]): number {
  if (values.length == 0) {
    return 0;
  }
  const s: number[] = values.slice().sort((a: number, b: number) => a - b);
  const mid: number = Math.floor(s.length / 2);
  if (s.length % 2 == 1) {
    return s[mid];
  }
  return (s[mid - 1] + s[mid]) / 2;
}

/**
 * B5 内存埋点：hidebug.getPss()/getVss() 单位为 KB，返回 bigint，这里用 toString 后 parseInt，
 * 避免 bigint→number 的隐式转换在 ArkTS 下报错。
 */
function memCheckpoint(phase: string): void {
  try {
    const tsMs: number = Date.now();
    const pssKb: number = parseInt(hidebug.getPss().toString(), 10);
    const vssKb: number = parseInt(hidebug.getVss().toString(), 10);
    if (pssKb > peakPssKb) {
      peakPssKb = pssKb;
    }
    log(`mem_${phase}_pss_mb`, (pssKb / 1024).toFixed(1));
    log(`mem_${phase}_vss_mb`, (vssKb / 1024).toFixed(1));
    // B6：每个检查点带绝对毫秒时间戳，供与外部 /proc 采样按同一时钟对齐
    log(`mem_${phase}_ts_ms`, tsMs);
    log('mem_peak_pss_mb', (peakPssKb / 1024).toFixed(1));
  } catch (e) {
    log(`mem_${phase}_error`, String(e));
  }
}

/** B6：等待函数，用于解码结束后的空闲静置采样。 */
function sleepMs(ms: number): Promise<void> {
  return new Promise<void>((resolve: () => void) => {
    setTimeout(() => {
      resolve();
    }, ms);
  });
}

// B6：worker 脚本装载即采样一次，作为外部 RSS 序列的起点锚
memCheckpoint('worker_load');
log('worker_load_ts_ms', WORKER_LOAD_MS);
// B11：boot（worker 初始化前）基线；宿主的 before_worker 采样比这一点更早，两者都进剖面表
b11Sample('boot_worker_load', 'worker_script_loaded_before_vad_asr');

let recognizer: OfflineRecognizer;
let vad: Vad; // vad for decoding files
let vadMic: Vad; // vad for mic
let appContext: Context | undefined = undefined; // 初始化时缓存的 context，供自动解码 rawfile 复用

function initVad(context: Context): Vad {
  let mgr = context.resourceManager;
  const config: VadConfig = new VadConfig(
    new SileroVadConfig(
      'silero_vad.onnx',
      0.5,
      0.25,
      0.5,
      512,
    ),
    new TenVadConfig(
      '', // set it to ten-vad.onnx to use ten-vad
      0.5,
      0.25,
      0.5,
      256,
    ),
    16000,
    true,
    1,
  );

  const bufferSizeInSeconds = 60;
  return new Vad(config, bufferSizeInSeconds, mgr);
}

/** B13 §3.2：按模型档位取实际 model 文件路径，供日志留痕（不参与加载）。 */
function b13ModelPath(m: OfflineModelConfig, type: number): string {
  if (type == 14 || type == 0) {
    return m.paraformer.model;
  }
  if (type == 15) {
    return m.senseVoice.model;
  }
  if (type >= 1 && type <= 5) {
    return m.transducer.encoder;
  }
  return m.tokens;
}

function initNonStreamingAsr(context: Context): OfflineRecognizer {
  let mgr = context.resourceManager;
  const config: OfflineRecognizerConfig = new OfflineRecognizerConfig();

  // B3 smoke: SenseVoice 中文，type = 15 -> sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17
  // B13：档位改走常量，type14 = paraformer-zh-small；测完还原 15。
  const type = B13_MODEL_TYPE;
  config.modelConfig = getOfflineModelConfig(type);
  config.modelConfig.debug = false;
  config.ruleFsts = '';
  // B12 §3.1：线程与 provider 走 B12 常量；arena off 为默认加载配置，可切回 cpu 基线。
  config.modelConfig.numThreads = B12_NUM_THREADS;
  config.modelConfig.provider = b12Provider(context);

  // B13 §3.2：按 type 取实际 model 路径，避免 paraformer 档位下 senseVoice.model 为空打 undefined。
  const modelFile: string = b13ModelPath(config.modelConfig, type);
  const modelBytes: number = type == 14 ? B13_MODEL_BYTES_PARAFORMER_SMALL : B13_MODEL_BYTES_SENSEVOICE;

  log('asr_model_type', type);
  log('b13_model_type', B13_MODEL_TYPE);
  log('asr_model_file', modelFile);
  log('asr_tokens_file', config.modelConfig.tokens);
  log('asr_model_bytes', modelBytes);
  log('asr_num_threads', config.modelConfig.numThreads);
  log('asr_provider', config.modelConfig.provider);
  log('b12_provider_state', b12ProviderState);
  log('b12_num_threads', B12_NUM_THREADS);

  b11Sample('pre_asr_load', `asr_ctor_pending,model_bytes=${modelBytes},type=${type},threads=${B12_NUM_THREADS}`);
  const t0: number = Date.now();
  const r: OfflineRecognizer = new OfflineRecognizer(config, mgr);
  const t1: number = Date.now();

  log('model_load_ms', t1 - t0);
  // B11：ASR 模型本体 + ORT session/arena 常驻的增量锚点
  b11Sample('after_asr_load', `asr_ctor_done,model_load_ms=${t1 - t0},threads=${B12_NUM_THREADS}`);
  return r;
}

interface Wave {
  samples: Float32Array;
  sampleRate: number;
}

interface DecodeMetrics {
  text: string;
  plain: string;
  audioSec: number;
  fileSec: number;
  elapsedMs: number;
  vadMs: number;
  segCount: number;
  rtfMedian: number;
  rtfTotal: number;
}

function emptyMetrics(text: string): DecodeMetrics {
  return {
    text: text,
    plain: '',
    audioSec: 0,
    fileSec: 0,
    elapsedMs: 0,
    vadMs: 0,
    segCount: 0,
    rtfMedian: 0,
    rtfTotal: 0,
  };
}

/** VAD 分段 + 逐段解码 + 逐段/汇总 RTF 埋点。文件名仅用于日志。 */
function decodeWave(wave: Wave, sourceName: string, tag: string): DecodeMetrics {
  vad.reset();

  if (wave.sampleRate != 16000) {
    return emptyMetrics(`the sample rate in ${sourceName} is not 16000Hz. Given: ${wave.sampleRate}Hz.\nPlease select a wav file of 16kHz.`);
  }

  const totalSec: number = wave.samples.length / wave.sampleRate;
  log('decode_tag', tag);
  log('decode_source', 'file');
  log('audio_file', sourceName);
  log('audio_sample_rate', wave.sampleRate);
  log('audio_samples', wave.samples.length);
  log('audio_sec_file', totalSec.toFixed(3));

  const resultList: string[] = [];
  const plainList: string[] = [];
  const segRtf: number[] = [];
  const segSecList: number[] = [];
  const segMsList: number[] = [];
  let segIndex: number = 0;
  let audioSec: number = 0;
  let elapsedMs: number = 0;

  let windowSize: number = vad.config.sileroVad.windowSize;

  if (vad.config.tenVad.model != '') {
    windowSize = vad.config.tenVad.windowSize;
  }

  const vadT0: number = Date.now();

  for (let i = 0; i < wave.samples.length; i += windowSize) {
    const thisWindow: Float32Array = wave.samples.subarray(i, i + windowSize)
    vad.acceptWaveform(thisWindow);
    if (i + windowSize >= wave.samples.length) {
      vad.flush();
    }
    while (!vad.isEmpty()) {
      const segment: SpeechSegment = vad.front();
      const _startTime: number = (segment.start / wave.sampleRate);
      const _endTime: number = _startTime + segment.samples.length / wave.sampleRate;

      if (_endTime - _startTime < 0.2) {
        vad.pop();
        continue;
      }

      const startTime: string = _startTime.toFixed(2);
      const endTime: string = _endTime.toFixed(2);

      const progress: number = (segment.start + segment.samples.length) / wave.samples.length * 100;

      workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-progress', progress });

      const stream: OfflineStream = recognizer.createStream();
      stream.acceptWaveform({ samples: segment.samples, sampleRate: wave.sampleRate });

      // ===== 逐段 RTF 计时：只计 decode + getResult，口径按任务卡 B3 §4.5 =====
      const t0: number = Date.now();
      recognizer.decode(stream);
      const result: OfflineRecognizerResult = recognizer.getResult(stream);
      const t1: number = Date.now();
      const decodeMs: number = t1 - t0;
      const segSec: number = segment.samples.length / wave.sampleRate;
      const rtfSeg: number = segSec > 0 ? (decodeMs / 1000.0) / segSec : 0;

      segIndex += 1;
      audioSec += segSec;
      elapsedMs += decodeMs;
      segRtf.push(rtfSeg);
      segSecList.push(segSec);
      segMsList.push(decodeMs);

      const text: string = `${startTime} -- ${endTime} ${result.text}`
      resultList.push(text);
      plainList.push(result.text);

      log('seg', segIndex);
      log('seg_start_sec', startTime);
      log('seg_end_sec', endTime);
      log('seg_sec', segSec.toFixed(3));
      log('seg_elapsed_ms', decodeMs);
      log('seg_rtf', rtfSeg.toFixed(4));
      log('seg_lang', result.lang);
      log('seg_text', `chars=${result.text.length}`);
      memCheckpoint(`seg_${tag}_${segIndex}`);

      // B12：三态长会话的逐段双口径埋点（任务卡 §3.2）
      if (b12Active) {
        b12SegNo += 1;
        b12Point(b12CycleNo, b12SegNo, decodeMs, `decode:${tag}`);
      }

      // B11：首段解码后 / 第 12 段后的稳态锚点（只在 B11 自动跑里生效）
      if (b11Active) {
        b11SegDone += 1;
        if (!b11FirstDecodeLogged) {
          b11FirstDecodeLogged = true;
          b11Sample('after_first_decode', `seg=1,decode_ms=${decodeMs},seg_sec=${segSec.toFixed(2)}`);
        }
        if (b11SegDone == B11_STEADY_SEGMENTS) {
          b11Sample('steady', `seg=${b11SegDone},decode_ms=${decodeMs}`);
        }
      }

      // B10：连续会话逐段双口径埋点（外部 /proc RSS/HWM + hidebug PSS/native/ark）
      if (b10Active) {
        b10SegNo += 1;
        b10LogPoint('decode', b10SegNo, segSec, rtfSeg, tag);
      }

      workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-partial', text });

      vad.pop();

      // B12：凑满 120 段即停，避免超出任务卡节奏
      if (b12Active && b12SegNo >= B12_TARGET_SEGMENTS) {
        b12StopRequested = true;
        log('b12_target_reached', b12SegNo);
        break;
      }

      // B11：稳态锚点取到即收工，避免多跑段数把成分 B 漂移混进稳态对比
      if (b11Active && b11SegDone >= B11_STEADY_SEGMENTS) {
        break;
      }

      // B10：凑满目标段数即可收工，避免超出任务卡 20–30 段区间
      if (b10Active && b10SegNo >= B10_TARGET_SEGMENTS) {
        b10StopRequested = true;
        log('b10_target_reached', b10SegNo);
        break;
      }
    }
    if (b10StopRequested) {
      break;
    }
    // B12：120 段到顶后立刻停掉外层 VAD 窗口循环，否则当前文件剩余段会继续解码
    if (b12StopRequested) {
      break;
    }
  }

  const vadMs: number = Date.now() - vadT0;

  log('seg_count', segIndex);
  log('audio_sec', audioSec.toFixed(3));
  log('elapsed_ms', elapsedMs);
  log('vad_total_ms', vadMs);
  log('rtf_total', audioSec > 0 ? ((elapsedMs / 1000.0) / audioSec).toFixed(4) : '0');
  log('rtf_median', median(segRtf).toFixed(4));
  log('rtf_min', segRtf.length > 0 ? Math.min(...segRtf).toFixed(4) : '0');
  log('rtf_max', segRtf.length > 0 ? Math.max(...segRtf).toFixed(4) : '0');
  log('seg_sec_list', segSecList.map((v: number) => v.toFixed(2)).join(','));
  log('seg_ms_list', segMsList.join(','));

  return {
    text: resultList.join('\n\n'),
    plain: plainList.join(''),
    audioSec: audioSec,
    fileSec: totalSec,
    elapsedMs: elapsedMs,
    vadMs: vadMs,
    segCount: segIndex,
    rtfMedian: median(segRtf),
    rtfTotal: audioSec > 0 ? (elapsedMs / 1000.0) / audioSec : 0,
  };
}

function decodeFile(filename: string, tag: string): DecodeMetrics {
  const fp = fileIo.openSync(filename);
  const stat = fileIo.statSync(fp.fd);
  const arrayBuffer = new ArrayBuffer(stat.size);
  fileIo.readSync(fp.fd, arrayBuffer);
  fileIo.closeSync(fp);
  const data: Uint8Array = new Uint8Array(arrayBuffer);

  const wave: Wave = readWaveFromBinary(data);
  return decodeWave(wave, filename, tag);
}

/**
 * B3 smoke 自动跑法：直接读 rawfile 里的 16kHz 中文样例，走与 From file 完全相同的
 * VAD 分段 + OfflineRecognizer 解码链路，只是文件来源换成打包资源，免去真机点选文件。
 * B5：改为返回逐段指标，供多段 / 重复 3 次统计复用。
 */
async function decodeRawfile(context: Context, name: string, tag: string): Promise<DecodeMetrics> {
  try {
    log('autotest_phase', `decode-rawfile:${tag}`);
    const data: Uint8Array = await context.resourceManager.getRawFileContent(name);
    const wave: Wave = readWaveFromBinary(data);
    const m: DecodeMetrics = decodeWave(wave, name, tag);
    workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: m.text });
    log('autotest_phase', `decode-rawfile-done:${tag}`);
    return m;
  } catch (e) {
    log('autotest_phase', `decode-rawfile-error:${tag}:${e}`);
    workerPort.postMessage({
      msgType: 'non-streaming-asr-vad-decode-error',
      text: `Failed to decode rawfile ${name}: ${e}`
    });
    return emptyMetrics('');
  }
}

/**
 * B5 §3.2 / §3.4：多段文件解码 + 同段连续 3 次 + 每段后内存采样。
 * 顺序：b5-a1(1 段) → b5-a2(2 段) → b5-a3(3 段) → b5-a1 连跑 3 次取中位数。
 */
async function runB5FileAutotest(context: Context): Promise<void> {
  log('autotest_phase', 'b5-multifile-start');
  const files: string[] = ['b5-a1.wav', 'b5-a2.wav', 'b5-a3.wav'];
  for (let i = 0; i < files.length; i++) {
    log('file_index', i + 1);
    log('file_total', files.length);
    await decodeRawfile(context, files[i], `multifile-${i + 1}`);
    memCheckpoint(`after_file${i + 1}`);
  }
  log('autotest_phase', 'b5-multifile-done');

  log('autotest_phase', 'b5-repeat-start');
  const runRtf: number[] = [];
  for (let r = 1; r <= 3; r++) {
    log('repeat_index', r);
    log('repeat_total', 3);
    const m: DecodeMetrics = await decodeRawfile(context, 'b5-a1.wav', `repeat-${r}`);
    runRtf.push(m.rtfMedian);
    log('repeat_rtf_median', m.rtfMedian.toFixed(4));
    memCheckpoint('after_repeat');
  }
  log('run3_rtf_list', runRtf.map((v: number) => v.toFixed(4)).join(','));
  log('run3_rtf_median_overall', median(runRtf).toFixed(4));
  log('autotest_phase', 'b5-repeat-done');
  memCheckpoint('after_all');

  // ===== B6 §3.3：同段 b5-a1 连续 6 次（≥5），保留上面 3 次口径不动 =====
  log('autotest_phase', 'b6-repeat-start');
  const rtfRuns: number[] = [];
  const runAudioSec: string[] = [];
  const runElapsedMs: string[] = [];
  const runSegCount: string[] = [];
  for (let r = 1; r <= 6; r++) {
    log('b6_repeat_index', r);
    const m: DecodeMetrics = await decodeRawfile(context, 'b5-a1.wav', `b6-repeat-${r}`);
    rtfRuns.push(m.rtfMedian);
    runAudioSec.push(m.audioSec.toFixed(3));
    runElapsedMs.push(String(m.elapsedMs));
    runSegCount.push(String(m.segCount));
    log('b6_repeat_rtf', m.rtfMedian.toFixed(4));
    log('b6_repeat_rtf_total', m.rtfTotal.toFixed(4));
    log('b6_repeat_audio_sec', m.audioSec.toFixed(3));
    log('b6_repeat_elapsed_ms', m.elapsedMs);
    log('b6_repeat_seg_count', m.segCount);
    memCheckpoint(`after_b6_repeat_${r}`);
  }
  const medRun: number = median(rtfRuns);
  const minRun: number = Math.min(...rtfRuns);
  const maxRun: number = Math.max(...rtfRuns);
  const outliers: string[] = [];
  for (let r = 0; r < rtfRuns.length; r++) {
    const dev: number = medRun > 0 ? Math.abs(rtfRuns[r] - medRun) / medRun : 0;
    if (dev > 0.15) {
      outliers.push(`${r + 1}:${rtfRuns[r].toFixed(4)}(dev=${(dev * 100).toFixed(1)}%)`);
    }
  }
  log('b6_rtf_runs', rtfRuns.map((v: number) => v.toFixed(4)).join(','));
  log('b6_rtf_audio_sec_runs', runAudioSec.join(','));
  log('b6_rtf_elapsed_ms_runs', runElapsedMs.join(','));
  log('b6_rtf_seg_count_runs', runSegCount.join(','));
  log('b6_rtf_run_count', rtfRuns.length);
  log('b6_rtf_min', minRun.toFixed(4));
  log('b6_rtf_median', medRun.toFixed(4));
  log('b6_rtf_max', maxRun.toFixed(4));
  log('b6_rtf_outliers', outliers.length > 0 ? outliers.join(';') : 'none');
  log('b6_rtf_outlier_count', outliers.length);
  log('autotest_phase', 'b6-repeat-done');

  // ===== B6：解码结束后空闲静置 5 s 再采样，观察内存是否回落 =====
  log('autotest_phase', 'b6-idle-start');
  await sleepMs(5000);
  memCheckpoint('idle_5s');
  log('b6_idle_done_ts_ms', Date.now());
  log('autotest_phase', 'b6-idle-done');

  workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: 'B5 autotest done' });
  workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-progress', progress: 100 });
  log('b6_autotest_all_done_ts_ms', Date.now());
  log('autotest_phase', 'b6-autotest-all-done');
}

// ===== B6-P2：三段真人录音各连续 3 次解码（复用同一条 readWaveFromBinary → VAD → OfflineRecognizer 链，不改参数） =====
const B6P2_CASES: string[] = ['solo_clean.wav', 'dialogue.wav', 'noisy.wav'];
const B6P2_RUNS: number = 3;
const B6P2_TEXT_CHUNK: number = 120;

/** 纯转写文本按 120 字切片写日志，避开 hilog 单行长度限制导致截断。 */
function logTextChunks(caseName: string, run: number, text: string): void {
  let part: number = 0;
  for (let i = 0; i < text.length; i += B6P2_TEXT_CHUNK) {
    part += 1;
    log(`p2_text_${caseName}_r${run}_p${part}`, text.substring(i, i + B6P2_TEXT_CHUNK));
  }
  log(`p2_text_${caseName}_r${run}_parts`, part);
  log(`p2_text_${caseName}_r${run}_chars`, text.length);
}

async function runB6P2Autotest(context: Context): Promise<void> {
  log('autotest_phase', 'b6p2-start');
  log('b6p2_cases', B6P2_CASES.join(','));
  log('b6p2_runs_per_case', B6P2_RUNS);
  const startTs: number = Date.now();
  log('b6p2_start_ts_ms', startTs);

  for (let ci = 0; ci < B6P2_CASES.length; ci++) {
    const file: string = B6P2_CASES[ci];
    const caseName: string = file.substring(0, file.length - 4);
    log('b6p2_case_start', caseName);

    for (let r = 1; r <= B6P2_RUNS; r++) {
      log('b6p2_case', caseName);
      log('b6p2_run', r);
      memCheckpoint(`p2_${caseName}_r${r}_before`);
      const m: DecodeMetrics = await decodeRawfile(context, file, `p2-${caseName}-r${r}`);
      memCheckpoint(`p2_${caseName}_r${r}_after`);

      const rtfFile: number = m.fileSec > 0 ? (m.elapsedMs / 1000.0) / m.fileSec : 0;
      log('p2_run_summary', `case=${caseName},run=${r},file=${file},file_sec=${m.fileSec.toFixed(3)},`
        + `speech_sec=${m.audioSec.toFixed(3)},seg=${m.segCount},elapsed_ms=${m.elapsedMs},`
        + `vad_ms=${m.vadMs},rtf_file=${rtfFile.toFixed(4)},rtf_speech=${m.rtfTotal.toFixed(4)},`
        + `rtf_median_seg=${m.rtfMedian.toFixed(4)}`);
      logTextChunks(caseName, r, m.plain);
    }
    log('b6p2_case_done', caseName);
  }

  log('b6p2_total_ms', Date.now() - startTs);
  log('b6p2_done_ts_ms', Date.now());
  log('autotest_phase', 'b6p2-done');
  workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: 'B6P2 autotest done' });
  workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-progress', progress: 100 });
}

// ===== B8：声纹嵌入 / 说话人分段 / 环境音 527 类 CSV =====
const B8_EMB_MODEL: string = 'campplus.onnx';
const B8_SEG_MODEL: string = 'speakers-v2/model.onnx';
const B8_ENV_CSV: string = 'class_labels_indices.csv';
// 声纹：b5-a1 为 B5 合成样例，solo_clean / dialogue 为 B6-P2 定选真人录音
const B8_EMB_WAVS: string[] = ['b5-a1.wav', 'solo_clean.wav', 'dialogue.wav'];
// 分段：双人对话（预期 2 人）+ 单人独白（预期 1 人）作对照
const B8_DIA_WAVS: string[] = ['dialogue.wav', 'solo_clean.wav'];

/** 余弦相似度，用于核对同一/不同说话人嵌入是否可分。 */
function b8Cosine(a: Float32Array, b: Float32Array): number {
  let dot: number = 0;
  let na: number = 0;
  let nb: number = 0;
  const n: number = Math.min(a.length, b.length);
  for (let i = 0; i < n; i++) {
    dot += a[i] * b[i];
    na += a[i] * a[i];
    nb += b[i] * b[i];
  }
  if (na <= 0 || nb <= 0) {
    return 0;
  }
  return dot / (Math.sqrt(na) * Math.sqrt(nb));
}

function b8L2(v: Float32Array): number {
  let s: number = 0;
  for (let i = 0; i < v.length; i++) {
    s += v[i] * v[i];
  }
  return Math.sqrt(s);
}

/** 前 n 维拼接成一行，避免每维一条日志。 */
function b8Head(v: Float32Array, n: number): string {
  const parts: string[] = [];
  const m: number = Math.min(n, v.length);
  for (let i = 0; i < m; i++) {
    parts.push(v[i].toFixed(6));
  }
  return parts.join(',');
}

function b8FiniteCount(v: Float32Array): number {
  let c: number = 0;
  for (let i = 0; i < v.length; i++) {
    if (isFinite(v[i])) {
      c += 1;
    }
  }
  return c;
}

/** 手工 UTF-8 解码：不依赖 util.TextDecoder，避免 API 版本差异影响 CSV 计数。 */
function b8Utf8Decode(bytes: Uint8Array): string {
  let out: string = '';
  let i: number = 0;
  while (i < bytes.length) {
    const b0: number = bytes[i];
    let cp: number = 0;
    let n: number = 1;
    if (b0 < 0x80) {
      cp = b0;
      n = 1;
    } else if ((b0 & 0xE0) == 0xC0) {
      cp = b0 & 0x1F;
      n = 2;
    } else if ((b0 & 0xF0) == 0xE0) {
      cp = b0 & 0x0F;
      n = 3;
    } else if ((b0 & 0xF8) == 0xF0) {
      cp = b0 & 0x07;
      n = 4;
    } else {
      out += String.fromCharCode(0xFFFD);
      i += 1;
      continue;
    }
    if (i + n > bytes.length) {
      out += String.fromCharCode(0xFFFD);
      break;
    }
    for (let k = 1; k < n; k++) {
      cp = (cp << 6) | (bytes[i + k] & 0x3F);
    }
    if (cp > 0xFFFF) {
      const c2: number = cp - 0x10000;
      out += String.fromCharCode(0xD800 + (c2 >> 10), 0xDC00 + (c2 & 0x3FF));
    } else {
      out += String.fromCharCode(cp);
    }
    i += n;
  }
  return out;
}

/** RFC4180 风格单行切分：display_name 含逗号且整体加引号，不能直接 split(',')。 */
function b8CsvFields(line: string): string[] {
  const out: string[] = [];
  let i: number = 0;
  while (i <= line.length) {
    let f: string = '';
    if (i < line.length && line.charAt(i) == '"') {
      i++;
      while (i < line.length) {
        const c: string = line.charAt(i);
        if (c == '"') {
          if (i + 1 < line.length && line.charAt(i + 1) == '"') {
            f += '"';
            i += 2;
          } else {
            i++;
            break;
          }
        } else {
          f += c;
          i++;
        }
      }
      while (i < line.length && line.charAt(i) != ',') {
        i++;
      }
      out.push(f);
      if (i >= line.length) {
        break;
      }
      i++;
    } else {
      while (i < line.length && line.charAt(i) != ',') {
        f += line.charAt(i);
        i++;
      }
      out.push(f);
      if (i >= line.length) {
        break;
      }
      i++;
    }
  }
  return out;
}

async function b8EmbeddingOne(context: Context, ext: SpeakerEmbeddingExtractor,
  name: string): Promise<Float32Array> {
  const data: Uint8Array = await context.resourceManager.getRawFileContent(name);
  const wave: Wave = readWaveFromBinary(data);
  const sec: number = wave.samples.length / wave.sampleRate;
  log('b8_emb_audio', name);
  log('b8_emb_audio_bytes', data.length);
  log('b8_emb_audio_sr', wave.sampleRate);
  log('b8_emb_audio_samples', wave.samples.length);
  log('b8_emb_audio_sec', sec.toFixed(3));
  if (wave.sampleRate != 16000) {
    log('b8_emb_skip_sr_mismatch', name);
    return new Float32Array(0);
  }

  const st = ext.createStream();
  st.acceptWaveform({ samples: wave.samples, sampleRate: wave.sampleRate });
  st.inputFinished();
  log('b8_emb_ready', ext.isReady(st) ? 1 : 0);

  const t0: number = Date.now();
  const v: Float32Array = ext.compute(st);
  const t1: number = Date.now();
  log('b8_emb_ms', t1 - t0);
  log('b8_emb_rtf', sec > 0 ? ((t1 - t0) / 1000.0 / sec).toFixed(5) : '0');
  log('b8_emb_dim_out', v.length);
  log('b8_emb_l2', b8L2(v).toFixed(6));
  log('b8_emb_finite', b8FiniteCount(v));
  log('b8_emb_head8', b8Head(v, 8));
  log('b8_emb_head16', b8Head(v, 16));
  return v;
}

/** 能力 1：campplus 声纹嵌入。 */
async function b8RunEmbedding(context: Context): Promise<void> {
  log('autotest_phase', 'b8-emb-start');
  const t0: number = Date.now();
  const cfg: SpeakerEmbeddingExtractorConfig = new SpeakerEmbeddingExtractorConfig();
  cfg.model = B8_EMB_MODEL;
  cfg.numThreads = 1;
  cfg.debug = false;
  cfg.provider = 'cpu';
  log('b8_emb_model', cfg.model);
  log('b8_emb_num_threads', cfg.numThreads);

  let ext: SpeakerEmbeddingExtractor;
  try {
    ext = new SpeakerEmbeddingExtractor(cfg, context.resourceManager);
  } catch (e) {
    log('b8_emb_init_error', String(e));
    log('b8_emb_state', 'blocked-at-model-load');
    return;
  }
  log('b8_emb_load_ms', Date.now() - t0);
  log('b8_emb_dim_api', ext.dim);
  memCheckpoint('b8_after_emb_load');

  const vecs: Float32Array[] = [];
  for (let i = 0; i < B8_EMB_WAVS.length; i++) {
    try {
      const v: Float32Array = await b8EmbeddingOne(context, ext, B8_EMB_WAVS[i]);
      vecs.push(v);
    } catch (e) {
      log('b8_emb_error', `${B8_EMB_WAVS[i]}:${e}`);
      vecs.push(new Float32Array(0));
    }
  }

  // 同一 wav 连跑第 2 次，检查嵌入稳定性
  if (vecs.length > 0 && vecs[0].length > 0) {
    try {
      const v2: Float32Array = await b8EmbeddingOne(context, ext, B8_EMB_WAVS[0]);
      log('b8_emb_repeat_cos', b8Cosine(vecs[0], v2).toFixed(6));
    } catch (e) {
      log('b8_emb_repeat_error', String(e));
    }
  }

  // 跨说话人可分性：b5-a1(合成) vs solo_clean(真人) vs dialogue(双人)
  for (let i = 0; i < vecs.length; i++) {
    for (let j = i + 1; j < vecs.length; j++) {
      if (vecs[i].length > 0 && vecs[j].length > 0) {
        log(`b8_emb_cos_${i}_${j}`, b8Cosine(vecs[i], vecs[j]).toFixed(6));
      }
    }
  }
  memCheckpoint('b8_after_emb');
  log('b8_emb_state', 'ok');
  log('autotest_phase', 'b8-emb-done');
}

/** 能力 2：speakers-v2（pyannote segmentation-3.0）+ campplus 的说话人分段。 */
async function b8RunDiarization(context: Context): Promise<void> {
  log('autotest_phase', 'b8-dia-start');
  const seg: OfflineSpeakerSegmentationModelConfig = new OfflineSpeakerSegmentationModelConfig();
  const pyannote: OfflineSpeakerSegmentationPyannoteModelConfig = new OfflineSpeakerSegmentationPyannoteModelConfig();
  pyannote.model = B8_SEG_MODEL;
  seg.pyannote = pyannote;
  seg.numThreads = 1;
  seg.debug = false;
  seg.provider = 'cpu';

  const emb: SpeakerEmbeddingExtractorConfig = new SpeakerEmbeddingExtractorConfig();
  emb.model = B8_EMB_MODEL;
  emb.numThreads = 1;
  emb.debug = false;
  emb.provider = 'cpu';

  const clu: FastClusteringConfig = new FastClusteringConfig();
  clu.numClusters = -1;
  clu.threshold = 0.5;

  const cfg: OfflineSpeakerDiarizationConfig = new OfflineSpeakerDiarizationConfig();
  cfg.segmentation = seg;
  cfg.embedding = emb;
  cfg.clustering = clu;
  cfg.minDurationOn = 0.2;
  cfg.minDurationOff = 0.5;

  log('b8_dia_seg_model', pyannote.model);
  log('b8_dia_emb_model', emb.model);
  log('b8_dia_threshold', clu.threshold);
  log('b8_dia_num_clusters', clu.numClusters);

  const t0: number = Date.now();
  let dia: OfflineSpeakerDiarization;
  try {
    dia = new OfflineSpeakerDiarization(cfg, context.resourceManager);
  } catch (e) {
    log('b8_dia_init_error', String(e));
    log('b8_dia_state', 'blocked-at-model-load');
    return;
  }
  log('b8_dia_load_ms', Date.now() - t0);
  log('b8_dia_sample_rate', dia.sampleRate);
  memCheckpoint('b8_after_dia_load');

  for (let i = 0; i < B8_DIA_WAVS.length; i++) {
    const name: string = B8_DIA_WAVS[i];
    try {
      const data: Uint8Array = await context.resourceManager.getRawFileContent(name);
      const wave: Wave = readWaveFromBinary(data);
      const sec: number = wave.samples.length / wave.sampleRate;
      log('b8_dia_audio', name);
      log('b8_dia_audio_bytes', data.length);
      log('b8_dia_audio_sr', wave.sampleRate);
      log('b8_dia_audio_samples', wave.samples.length);
      log('b8_dia_audio_sec', sec.toFixed(3));
      if (wave.sampleRate != dia.sampleRate) {
        log('b8_dia_skip_sr_mismatch', `${name}:${wave.sampleRate}!=${dia.sampleRate}`);
        continue;
      }

      const t0p: number = Date.now();
      const segs: OfflineSpeakerDiarizationSegment[] = dia.process(wave.samples);
      const t1p: number = Date.now();
      const ms: number = t1p - t0p;
      log('b8_dia_ms', ms);
      log('b8_dia_rtf', sec > 0 ? (ms / 1000.0 / sec).toFixed(5) : '0');
      log('b8_dia_seg_count', segs.length);

      const speakers: number[] = [];
      let covered: number = 0;
      for (let k = 0; k < segs.length; k++) {
        const s: OfflineSpeakerDiarizationSegment = segs[k];
        const dur: number = s.end - s.start;
        covered += dur;
        if (speakers.indexOf(s.speaker) < 0) {
          speakers.push(s.speaker);
        }
        log(`b8_dia_seg_${k}`, `start=${s.start.toFixed(2)},end=${s.end.toFixed(2)},dur=${dur.toFixed(2)},spk=${s.speaker}`);
      }
      speakers.sort((a: number, b: number) => a - b);
      log('b8_dia_speakers', speakers.join('|'));
      log('b8_dia_speaker_count', speakers.length);
      log('b8_dia_speech_sec', covered.toFixed(2));
      log('b8_dia_speech_pct', sec > 0 ? (covered / sec * 100.0).toFixed(1) : '0');
      memCheckpoint(`b8_after_dia_${i}`);
    } catch (e) {
      log('b8_dia_error', `${name}:${e}`);
    }
  }
  log('b8_dia_state', 'ok');
  log('autotest_phase', 'b8-dia-done');
}

/** 能力 3：环境音标签。ArkTS 包无 audio tagging 导出，这里只核对 527 类 CSV 可解析性。 */
async function b8RunEnvCsv(context: Context): Promise<void> {
  log('autotest_phase', 'b8-env-start');
  log('b8_envtag_api', 'missing-in-arkts-export');
  log('b8_envtag_dts', 'libsherpa_onnx.so Index.d.ts: no audioTagging* declaration');
  log('b8_envtag_index_ets', 'Index.ets: no AudioTagging export');
  log('b8_envtag_so_symbols', 'createAudioTagging,audioTaggingCompute,audioTaggingCreateOfflineStream');

  try {
    const data: Uint8Array = await context.resourceManager.getRawFileContent(B8_ENV_CSV);
    log('b8_csv_bytes', data.length);
    const text: string = b8Utf8Decode(data);
    log('b8_csv_chars', text.length);
    const rawLines: string[] = text.split('\n');
    log('b8_csv_line_count', rawLines.length);
    log('b8_csv_header', rawLines.length > 0 ? rawLines[0] : '(empty)');

    let classes: number = 0;
    let parseErr: number = 0;
    let quoted: number = 0;
    let nonEmptyName: number = 0;
    let idxMin: number = 2147483647;
    let idxMax: number = -2147483648;
    const seen: number[] = [];
    const samples: string[] = [];
    for (let i = 0; i < rawLines.length; i++) {
      let line: string = rawLines[i];
      if (line.length > 0 && line.charAt(line.length - 1) == '\r') {
        line = line.substring(0, line.length - 1);
      }
      if (line.length == 0) {
        continue;
      }
      if (i == 0 && line.indexOf('index,') == 0) {
        continue;
      }
      const f: string[] = b8CsvFields(line);
      if (f.length < 3) {
        parseErr += 1;
        continue;
      }
      const idx: number = parseInt(f[0], 10);
      if (isNaN(idx)) {
        parseErr += 1;
        continue;
      }
      classes += 1;
      if (idx < idxMin) {
        idxMin = idx;
      }
      if (idx > idxMax) {
        idxMax = idx;
      }
      if (seen.indexOf(idx) < 0) {
        seen.push(idx);
      }
      if (f[2].length > 0) {
        nonEmptyName += 1;
      }
      if (line.indexOf('"') >= 0) {
        quoted += 1;
      }
      if (samples.length < 3) {
        samples.push(`${f[0]}|${f[1]}|${f[2]}`);
      }
      if (f[0] == '526') {
        samples.push(`${f[0]}|${f[1]}|${f[2]}`);
      }
    }
    log('b8_csv_class_count', classes);
    log('b8_csv_index_min', idxMin);
    log('b8_csv_index_max', idxMax);
    log('b8_csv_index_distinct', seen.length);
    log('b8_csv_parse_errors', parseErr);
    log('b8_csv_quoted_lines', quoted);
    log('b8_csv_nonempty_display_name', nonEmptyName);
    for (let s = 0; s < samples.length; s++) {
      log(`b8_csv_sample_${s}`, samples[s]);
    }
    const ok: boolean = classes == 527 && seen.length == 527 && idxMin == 0 && idxMax == 526 && parseErr == 0;
    log('b8_csv_state', ok ? 'ok-527' : 'mismatch');
  } catch (e) {
    log('b8_csv_error', String(e));
    log('b8_csv_state', 'load-failed');
  }
  log('autotest_phase', 'b8-env-done');
}

/** 能力 3-b：环境音标签推理。包内无 .ets 封装，按 .so 字符串实证的字段名拼装候选配置，只跑一次。 */
interface B8EnvZipformerModel {
  model: string;
}

interface B8EnvCedModel {
  model: string;
}

interface B8EnvModelConfig {
  zipformer: B8EnvZipformerModel;
  ced: B8EnvCedModel;
  numThreads: number;
  debug: boolean;
  provider: string;
}

interface B8EnvConfig {
  model: B8EnvModelConfig;
  labels: string;
  topK: number;
}

interface B8EnvTag {
  name: string;
  prob: number;
}

/** 把 rawfile 落成沙箱绝对路径文件：环境音工厂不接受 resourceManager，只能传真实路径。 */
async function b8StageToSandbox(context: Context, rawName: string, outName: string): Promise<string> {
  const path: string = `${context.filesDir}/${outName}`;
  const data: Uint8Array = await context.resourceManager.getRawFileContent(rawName);
  const ab: ArrayBuffer = new ArrayBuffer(data.length);
  new Uint8Array(ab).set(data);
  const t0: number = Date.now();
  const fp = fileIo.openSync(path, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
  const written: number = fileIo.writeSync(fp.fd, ab);
  fileIo.fsyncSync(fp.fd);
  fileIo.closeSync(fp);
  const st = fileIo.statSync(path);
  log('b8_stage_out', path);
  log('b8_stage_written', written);
  log('b8_stage_size', st.size);
  log('b8_stage_ms', Date.now() - t0);
  return path;
}

async function b8RunEnvTagging(context: Context): Promise<void> {
  log('autotest_phase', 'b8-envtag-infer-start');
  const zm: B8EnvZipformerModel = { model: 'env-tagging/model.int8.onnx' };
  const cm: B8EnvCedModel = { model: '' };
  const mc: B8EnvModelConfig = {
    zipformer: zm, ced: cm, numThreads: 1, debug: false, provider: 'cpu'
  };
  const cfg: B8EnvConfig = { model: mc, labels: B8_ENV_CSV, topK: 5 };
  log('b8_envtag_model', zm.model);
  log('b8_envtag_labels', cfg.labels);
  log('b8_envtag_topk', cfg.topK);

  // 签名探测 1：带 resourceManager（与其他工厂同形）
  let probeTagger: object | undefined = undefined;
  try {
    probeTagger = createAudioTagging(cfg, context.resourceManager);
    log('b8_envtag_sig2', 'accepted');
  } catch (e) {
    log('b8_envtag_sig2_error', String(e));
  } finally {
    if (probeTagger !== undefined) {
      try {
        audioTaggingDestroyTagger(probeTagger);
      } catch (e2) {
        log('b8_envtag_probe_free_error', String(e2));
      }
    }
  }

  // 签名探测 2：按实测单参 + 沙箱绝对路径
  let modelPath: string = '';
  let labelsPath: string = '';
  try {
    modelPath = await b8StageToSandbox(context, 'env-tagging/model.int8.onnx', 'b8-env-model.int8.onnx');
    labelsPath = await b8StageToSandbox(context, B8_ENV_CSV, 'b8-env-labels.csv');
  } catch (e) {
    log('b8_envtag_stage_error', String(e));
    log('b8_envtag_state', 'blocked-at-stage');
    return;
  }
  const zm2: B8EnvZipformerModel = { model: modelPath };
  const mc2: B8EnvModelConfig = {
    zipformer: zm2, ced: cm, numThreads: 1, debug: false, provider: 'cpu'
  };
  const cfg2: B8EnvConfig = { model: mc2, labels: labelsPath, topK: 5 };

  let tagger: object;
  const t0: number = Date.now();
  try {
    tagger = createAudioTagging(cfg2);
  } catch (e) {
    log('b8_envtag_create_error', String(e));
    log('b8_envtag_state', 'blocked-at-create');
    return;
  }
  log('b8_envtag_load_ms', Date.now() - t0);
  log('b8_envtag_state', 'created');
  memCheckpoint('b8_after_envtag_load');

  const name: string = 'b5-a1.wav';
  let st: object | undefined = undefined;
  try {
    const data: Uint8Array = await context.resourceManager.getRawFileContent(name);
    const wave: Wave = readWaveFromBinary(data);
    const sec: number = wave.samples.length / wave.sampleRate;
    log('b8_envtag_audio', name);
    log('b8_envtag_audio_sr', wave.sampleRate);
    log('b8_envtag_audio_sec', sec.toFixed(3));

    log('b8_envtag_stage', 'before-create-stream');
    st = audioTaggingCreateOfflineStream(tagger);
    log('b8_envtag_stage', 'after-create-stream');
    audioTaggingAcceptWaveform(st, { samples: wave.samples, sampleRate: wave.sampleRate });
    log('b8_envtag_stage', 'after-accept-waveform');

    const t1: number = Date.now();
    const res: object = audioTaggingCompute(tagger, st, cfg.topK);
    const t2: number = Date.now();
    log('b8_envtag_compute_ms', t2 - t1);
    log('b8_envtag_rtf', sec > 0 ? ((t2 - t1) / 1000.0 / sec).toFixed(5) : '0');
    log('b8_envtag_result_json', JSON.stringify(res).substring(0, 800));

    const arr: B8EnvTag[] = res as B8EnvTag[];
    if (arr && arr.length !== undefined && arr.length > 0) {
      log('b8_envtag_topn', arr.length);
      for (let i = 0; i < arr.length; i++) {
        log(`b8_envtag_top${i}`, `${arr[i].name}=${arr[i].prob.toFixed(4)}`);
      }
    } else {
      log('b8_envtag_topn', 0);
    }
    log('b8_envtag_state', 'ok');
  } catch (e) {
    log('b8_envtag_infer_error', String(e));
    log('b8_envtag_state', 'blocked-at-infer');
  } finally {
    if (st !== undefined) {
      try {
        audioTaggingDestroyOfflineStream(st);
      } catch (e2) {
        log('b8_envtag_stream_free_error', String(e2));
      }
    }
  }
  try {
    audioTaggingDestroyTagger(tagger);
  } catch (e3) {
    log('b8_envtag_tagger_free_error', String(e3));
  }
  memCheckpoint('b8_after_envtag_infer');
  log('autotest_phase', 'b8-envtag-infer-done');
}

async function runB8Autotest(context: Context): Promise<void> {
  log('autotest_phase', 'b8-start');
  const t0: number = Date.now();
  log('b8_start_ts_ms', t0);

  await b8RunEmbedding(context);
  await b8RunDiarization(context);
  await b8RunEnvCsv(context);
  await b8RunEnvTagging(context);

  log('b8_total_ms', Date.now() - t0);
  log('b8_done_ts_ms', Date.now());
  memCheckpoint('b8_after_all');
  log('autotest_phase', 'b8-done');
  workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: 'B8 autotest done' });
  workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-progress', progress: 100 });
}

// ===== B10：ASR-only 连续会话内存复测 =====
// 口径：①外部 /proc/self/status（VmRSS/VmHWM，应用内自读，跨进程同源）；②hidebug PSS/native/ark。
// 两个口径同时落一条日志，便于与 B6-P1/B6-P2 的 837.6MiB / 558→698MB 直接对账。
interface SelfProcMem {
  ok: boolean;
  vmrssKb: number;
  vmhwmKb: number;
  vmswapKb: number;
  rssAnonKb: number;
  err: string;
}

interface MemPoint {
  ts: number;
  tRel: number;
  vmrssKb: number;
  vmhwmKb: number;
  vmswapKb: number;
  rssAnonKb: number;
  pssMb: number;
  nativeMb: number;
  arkMb: number;
  src: string;
}

function b10KbOf(line: string): number {
  const idx: number = line.indexOf(':');
  if (idx < 0) {
    return -1;
  }
  const v: number = parseInt(line.substring(idx + 1).trim(), 10);
  return isNaN(v) ? -1 : v;
}

/** 直接读自己的 /proc/self/status：拿 VmHWM（hidebug 无同等 API）。失败由调用方降级。 */
function readProcSelfStatus(): SelfProcMem {
  const r: SelfProcMem = {
    ok: false, vmrssKb: -1, vmhwmKb: -1, vmswapKb: -1, rssAnonKb: -1, err: ''
  };
  let fp: fileIo.File | null = null;
  try {
    fp = fileIo.openSync('/proc/self/status', fileIo.OpenMode.READ_ONLY);
    const buf: ArrayBuffer = new ArrayBuffer(4096);
    const n: number = fileIo.readSync(fp.fd, buf);
    const u8: Uint8Array = new Uint8Array(buf);
    let text: string = '';
    for (let i = 0; i < n; i++) {
      text += String.fromCharCode(u8[i]);
    }
    const lines: string[] = text.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const ln: string = lines[i];
      if (ln.indexOf('VmRSS:') == 0) {
        r.vmrssKb = b10KbOf(ln);
      } else if (ln.indexOf('VmHWM:') == 0) {
        r.vmhwmKb = b10KbOf(ln);
      } else if (ln.indexOf('VmSwap:') == 0) {
        r.vmswapKb = b10KbOf(ln);
      } else if (ln.indexOf('RssAnon:') == 0) {
        r.rssAnonKb = b10KbOf(ln);
      }
    }
    r.ok = r.vmrssKb > 0 && r.vmhwmKb > 0;
    if (!r.ok) {
      r.err = `parse-partial:rss=${r.vmrssKb},hwm=${r.vmhwmKb}`;
    }
  } catch (e) {
    r.err = String(e);
  } finally {
    if (fp !== null) {
      try {
        fileIo.closeSync(fp);
      } catch (e2) {
        r.err += `|close:${e2}`;
      }
    }
  }
  return r;
}

function b10Collect(): MemPoint {
  const ts: number = Date.now();
  const p: MemPoint = {
    ts: ts,
    tRel: b10T0 > 0 ? (ts - b10T0) / 1000.0 : 0,
    vmrssKb: -1,
    vmhwmKb: -1,
    vmswapKb: -1,
    rssAnonKb: -1,
    pssMb: 0,
    nativeMb: 0,
    arkMb: 0,
    src: 'none'
  };

  const sp: SelfProcMem = readProcSelfStatus();
  if (sp.ok) {
    p.vmrssKb = sp.vmrssKb;
    p.vmhwmKb = sp.vmhwmKb;
    p.vmswapKb = sp.vmswapKb;
    p.rssAnonKb = sp.rssAnonKb;
    p.src = 'proc_self_status';
  } else {
    log('b10_proc_self_error', sp.err);
    try {
      const ri = hidebug.getRssInfo();
      p.vmrssKb = parseInt(ri.rss.toString(), 10);
      p.vmswapKb = parseInt(ri.swapRss.toString(), 10);
      p.src = 'hidebug_rssinfo';
    } catch (e) {
      p.src = 'none';
      log('b10_rssinfo_error', String(e));
    }
  }

  try {
    p.pssMb = parseInt(hidebug.getPss().toString(), 10) / 1024.0;
  } catch (e) {
    log('b10_pss_error', String(e));
  }
  try {
    p.nativeMb = parseInt(hidebug.getNativeHeapAllocatedSize().toString(), 10) / 1048576.0;
  } catch (e) {
    log('b10_native_error', String(e));
  }
  try {
    p.arkMb = parseInt(hidebug.getAppVMMemoryInfo().heapUsed.toString(), 10) / 1024.0;
  } catch (e) {
    log('b10_ark_error', String(e));
  }

  if (p.pssMb * 1024.0 > b10PeakPssKb) {
    b10PeakPssKb = Math.round(p.pssMb * 1024.0);
  }
  if (p.vmhwmKb > b10PeakHwmKb) {
    b10PeakHwmKb = p.vmhwmKb;
  }
  if (p.vmrssKb > b10PeakRssKb) {
    b10PeakRssKb = p.vmrssKb;
  }
  return p;
}

/** 任务卡 §3.1-2 规定的逐段行；尾部附时间戳/RTF/swap/anon，保持前缀字段可直接 grep。 */
function b10LogPoint(phase: string, seg: number, segSec: number, rtf: number, tag: string): void {
  const p: MemPoint = b10Collect();
  hilog.info(DOMAIN, TAG,
    `[AUTOTEST] mem_after_seg=n=${seg} pid=${B10_PID} vmrss_kb=${p.vmrssKb} vmhwm_kb=${p.vmhwmKb} `
      + `pss_mb=${p.pssMb.toFixed(1)} native_heap_mb=${p.nativeMb.toFixed(1)} ark_heap_mb=${p.arkMb.toFixed(1)} `
      + `ts_ms=${p.ts} t_rel_s=${p.tRel.toFixed(1)} rtf=${rtf.toFixed(4)} seg_sec=${segSec.toFixed(2)} `
      + `vmswap_kb=${p.vmswapKb} rss_anon_kb=${p.rssAnonKb} mem_src=${p.src} tag=${tag} phase=${phase}`);
  b10CsvRows.push(`${phase},${seg},${p.tRel.toFixed(1)},${p.vmrssKb},${p.vmhwmKb},${p.pssMb.toFixed(1)},`
    + `${p.nativeMb.toFixed(1)},${p.arkMb.toFixed(1)},${rtf.toFixed(4)},tag=${tag}`);
}

function b10LogIdle(n: number): void {
  const p: MemPoint = b10Collect();
  hilog.info(DOMAIN, TAG,
    `[AUTOTEST] mem_after_seg=n=0 pid=${B10_PID} vmrss_kb=${p.vmrssKb} vmhwm_kb=${p.vmhwmKb} `
      + `pss_mb=${p.pssMb.toFixed(1)} native_heap_mb=${p.nativeMb.toFixed(1)} ark_heap_mb=${p.arkMb.toFixed(1)} `
      + `ts_ms=${p.ts} t_rel_s=${p.tRel.toFixed(1)} rtf=0 seg_sec=0 `
      + `vmswap_kb=${p.vmswapKb} rss_anon_kb=${p.rssAnonKb} mem_src=${p.src} tag=idle phase=idle n_idle=${n}`);
  b10CsvRows.push(`idle,${n},${p.tRel.toFixed(1)},${p.vmrssKb},${p.vmhwmKb},${p.pssMb.toFixed(1)},`
    + `${p.nativeMb.toFixed(1)},${p.arkMb.toFixed(1)},0,idle#${n}`);
}

/** 自包含导出：写应用私有目录 CSV，并通过 hilog 分块回放（shell uid=2000 读不到沙箱，双保险）。 */
function b10ExportCsv(context: Context, tag: string): void {
  const header: string = 'phase,seg,t_rel_s,vmrss_kb,vmhwm_kb,pss_mb,native_heap_mb,ark_heap_mb,rtf,note\n';
  const text: string = header + b10CsvRows.join('\n') + '\n';
  const path: string = `${context.filesDir}/${B10_CSV_FILE}`;
  try {
    const ab: ArrayBuffer = new ArrayBuffer(text.length);
    const u8: Uint8Array = new Uint8Array(ab);
    for (let i = 0; i < text.length; i++) {
      u8[i] = text.charCodeAt(i) & 0xFF;
    }
    const fp = fileIo.openSync(path, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
    const written: number = fileIo.writeSync(fp.fd, ab);
    fileIo.fsyncSync(fp.fd);
    fileIo.closeSync(fp);
    log('b10_csv_path', path);
    log('b10_csv_bytes', written);
    log('b10_csv_rows', b10CsvRows.length);
  } catch (e) {
    log('b10_csv_write_error', String(e));
  }

  // hilog 回放：单行 <1KB，按 700 字符切片；分块前缀带 export 标记，便于从大缓冲里取最新一份
  const marker: string = `b10_csv_${tag}`;
  const chunk: number = 700;
  let idx: number = 0;
  for (let i = 0; i < text.length; i += chunk) {
    idx += 1;
    log(`${marker}_chunk_${idx}`, text.substring(i, i + chunk));
  }
  log(`${marker}_chunks`, idx);
  log(`${marker}_chars`, text.length);
  log('b10_csv_export_tag', tag);
}

async function runB10Autotest(context: Context): Promise<void> {
  log('autotest_phase', 'b10-start');
  const files: string[] = ['solo_clean.wav', 'dialogue.wav', 'noisy.wav'];
  b10Active = false;
  b10StopRequested = false;
  b10SegNo = 0;
  b10CsvRows = [];
  log('b10_target_segments', B10_TARGET_SEGMENTS);
  log('b10_cycle_segments', B10_CYCLE_SEGMENTS);
  log('b10_cycle_gap_ms', B10_CYCLE_GAP_MS);
  log('b10_paced', B10_PACED ? 1 : 0);
  log('b10_gc_probe', B10_GC_PROBE ? 1 : 0);
  log('b10_pid', B10_PID);
  log('b10_files', files.join(','));
  memCheckpoint('b10_before_loop');

  // 启动延迟：留时间给用户拔线（插线态跑测时也保留，保证两态时序一致）
  log('b10_start_delay_ms', B10_START_DELAY_MS);
  log('b10_start_delay_begin_ts_ms', Date.now());
  await sleepMs(B10_START_DELAY_MS);
  log('b10_start_delay_end_ts_ms', Date.now());

  b10T0 = Date.now();
  b10Active = true;
  log('b10_start_ts_ms', b10T0);

  let cycle: number = 0;
  let audioSec: number = 0;
  let stopReason: string = 'cycle-cap';
  while (b10SegNo < B10_TARGET_SEGMENTS && cycle < 40) {
    cycle += 1;
    const cycleTarget: number = Math.min(B10_TARGET_SEGMENTS, cycle * B10_CYCLE_SEGMENTS);
    log('b10_cycle', `c=${cycle},cycle_target=${cycleTarget},cum_seg=${b10SegNo}`);

    let guard: number = 0;
    while (b10SegNo < cycleTarget && guard < 12) {
      guard += 1;
      const segBefore: number = b10SegNo;
      for (let i = 0; i < files.length; i++) {
        if (b10SegNo >= cycleTarget) {
          break;
        }
        const m: DecodeMetrics = await decodeRawfile(context, files[i], `b10-c${cycle}-f${i + 1}`);
        audioSec += m.audioSec;
        log('b10_file_done', `c=${cycle},f=${files[i]},seg=${m.segCount},audio_sec=${m.audioSec.toFixed(3)},`
          + `elapsed_ms=${m.elapsedMs},rtf=${m.rtfTotal.toFixed(4)},cum_seg=${b10SegNo},cum_audio_sec=${audioSec.toFixed(1)}`);
      }
      if (b10StopRequested) {
        break;
      }
      if (b10SegNo <= segBefore) {
        log('b10_cycle_stall', `c=${cycle},seg=${b10SegNo}`);
        break;
      }
    }

    if (b10StopRequested || b10SegNo >= B10_TARGET_SEGMENTS) {
      stopReason = 'target-reached';
      break;
    }

    if (B10_PACED) {
      log('b10_cycle_gap_begin_ts_ms', Date.now());
      await sleepMs(B10_CYCLE_GAP_MS);
      b10LogPoint('gap', b10SegNo, 0, 0, `gap-c${cycle}`);
      log('b10_cycle_gap_end_ts_ms', Date.now());
    }

    // 中期导出：万一后段 OOM/被杀，hilog 里仍有接近完整的 CSV
    if (cycle % 2 == 0) {
      b10ExportCsv(context, `mid${cycle}`);
    }
  }

  b10Active = false;
  const decodeWallMs: number = Date.now() - b10T0;
  log('b10_decode_phase_ms', decodeWallMs);
  log('b10_total_segments', b10SegNo);
  log('b10_total_audio_sec', audioSec.toFixed(1));
  log('b10_cycles', cycle);
  log('b10_stop_reason', stopReason);
  memCheckpoint('b10_after_loop');

  // 强制 GC 探针：dumpJsRawHeapData(needGC=true) 会先做一次 GC。
  // 若 External 的 finalizer 生效，这里应看到 native heap/PSS 阶降 ~= 逐段累积量。
  if (B10_GC_PROBE) {
    log('autotest_phase', 'b10-gc-probe-start');
    const before: MemPoint = b10Collect();
    log('b10_gc_before', `pss_mb=${before.pssMb.toFixed(1)},native_mb=${before.nativeMb.toFixed(1)},`
      + `rss_kb=${before.vmrssKb},hwm_kb=${before.vmhwmKb},ark_mb=${before.arkMb.toFixed(1)}`);
    try {
      const p: string = await hidebug.dumpJsRawHeapData(true);
      log('b10_gc_dump_path', p);
    } catch (e) {
      log('b10_gc_dump_error', String(e));
    }
    const after: MemPoint = b10Collect();
    log('b10_gc_after', `pss_mb=${after.pssMb.toFixed(1)},native_mb=${after.nativeMb.toFixed(1)},`
      + `rss_kb=${after.vmrssKb},hwm_kb=${after.vmhwmKb},ark_mb=${after.arkMb.toFixed(1)}`);
    log('b10_gc_delta', `pss_mb=${(after.pssMb - before.pssMb).toFixed(1)},`
      + `native_mb=${(after.nativeMb - before.nativeMb).toFixed(1)},rss_kb=${after.vmrssKb - before.vmrssKb}`);
    for (let k = 1; k <= 4; k++) {
      await sleepMs(10000);
      b10LogIdle(200 + k);
    }
    log('autotest_phase', 'b10-gc-probe-done');
  }

  // 静置采样：看是否回落
  log('autotest_phase', 'b10-idle-start');
  log('b10_idle_samples', B10_IDLE_SAMPLES);
  log('b10_idle_interval_ms', B10_IDLE_INTERVAL_MS);
  for (let k = 1; k <= B10_IDLE_SAMPLES; k++) {
    await sleepMs(B10_IDLE_INTERVAL_MS);
    b10LogIdle(k);
  }
  log('autotest_phase', 'b10-idle-done');

  log('b10_peak_pss_mb', (b10PeakPssKb / 1024.0).toFixed(1));
  log('b10_peak_self_hwm_mb', (b10PeakHwmKb / 1024.0).toFixed(1));
  log('b10_peak_self_rss_mb', (b10PeakRssKb / 1024.0).toFixed(1));
  log('b10_end_ts_ms', Date.now());
  log('b10_total_wall_ms', Date.now() - b10T0);

  b10ExportCsv(context, 'final');

  log('autotest_phase', 'b10-done');
  workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: 'B10 autotest done' });
  workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-progress', progress: 100 });
}


// ===== B11：分阶段内存剖面自动跑（ASR-only，固定 12 段稳态） =====
// 顺序：b5-a1(1 段) → b5-a2(2 段) → b5-a3(3 段)，两遍正好 12 段；到第 12 段即停。
async function runB11Autotest(context: Context): Promise<void> {
  log('autotest_phase', 'b11-start');
  log('b11_num_threads', B11_NUM_THREADS);
  log('b11_steady_segments', B11_STEADY_SEGMENTS);
  log('b11_asr_model_bytes', 239233841);
  log('b11_vad_model_bytes', 2327524);
  b11EpochMs = WORKER_LOAD_MS;
  b11Active = true;
  b11SegDone = 0;
  b11FirstDecodeLogged = false;
  log('b11_start_ts_ms', Date.now());
  b11Sample('before_decode', 'post_init_pre_first_decode');

  const files: string[] = ['b5-a1.wav', 'b5-a2.wav', 'b5-a3.wav'];
  let pass: number = 0;
  let audioSec: number = 0;
  let elapsedMs: number = 0;
  while (b11SegDone < B11_STEADY_SEGMENTS && pass < 4) {
    pass += 1;
    for (let i = 0; i < files.length; i++) {
      if (b11SegDone >= B11_STEADY_SEGMENTS) {
        break;
      }
      const m: DecodeMetrics = await decodeRawfile(context, files[i], `b11-p${pass}-f${i + 1}`);
      audioSec += m.audioSec;
      elapsedMs += m.elapsedMs;
      log('b11_file_done', `pass=${pass},file=${files[i]},seg=${m.segCount},audio_sec=${m.audioSec.toFixed(3)},`
        + `elapsed_ms=${m.elapsedMs},rtf=${m.rtfTotal.toFixed(4)},cum_seg=${b11SegDone}`);
    }
  }

  b11Active = false;
  log('b11_segments_done', b11SegDone);
  log('b11_total_audio_sec', audioSec.toFixed(3));
  log('b11_total_decode_ms', elapsedMs);
  log('b11_total_rtf', audioSec > 0 ? ((elapsedMs / 1000.0) / audioSec).toFixed(4) : '0');
  b11Sample('steady_end', `seg=${b11SegDone},audio_sec=${audioSec.toFixed(1)}`);

  // 稳态后静置两点：区分「解码后瞬时留页」与「真正的常驻基线」
  await sleepMs(5000);
  b11Sample('steady_plus5s', 'idle_5s_after_12_segments');
  await sleepMs(5000);
  b11Sample('steady_plus10s', 'idle_10s_after_12_segments');

  log('b11_end_ts_ms', Date.now());
  log('autotest_phase', 'b11-done');
  workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: 'B11 autotest done' });
  workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-progress', progress: 100 });
}

// ===== B12：三态 120 段长会话（ASR-only，8 cycle × 15 段，cycle 间 25 s） =====

/** 自包含导出：CSV 写 filesDir，同时按块回放 hilog（shell uid 读不到沙箱，双保险）。 */
function b12ExportCsv(context: Context, tag: string): void {
  const header: string = 'cycle,seg,ts_ms,vmrss_kb,vmhwm_kb,rss_anon_kb,rss_file_kb,vmswap_kb,pss_mb,native_mb,ark_mb,rtf_ms,note\n';
  const text: string = header + b12CsvRows.join('\n') + '\n';
  const path: string = `${context.filesDir}/${B12_CSV_FILE}`;
  try {
    const ab: ArrayBuffer = new ArrayBuffer(text.length);
    const u8: Uint8Array = new Uint8Array(ab);
    for (let i = 0; i < text.length; i++) {
      u8[i] = text.charCodeAt(i) & 0xFF;
    }
    const fp = fileIo.openSync(path, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
    const written: number = fileIo.writeSync(fp.fd, ab);
    fileIo.fsyncSync(fp.fd);
    fileIo.closeSync(fp);
    log('b12_csv_path', path);
    log('b12_csv_bytes', written);
    log('b12_csv_rows', b12CsvRows.length);
  } catch (e) {
    log('b12_csv_write_error', String(e));
  }

  const marker: string = `b12_csv_${tag}`;
  const chunk: number = 700;
  let idx: number = 0;
  for (let i = 0; i < text.length; i += chunk) {
    idx += 1;
    log(`${marker}_chunk_${idx}`, text.substring(i, i + chunk));
  }
  log(`${marker}_chunks`, idx);
  log(`${marker}_chars`, text.length);
  log('b12_csv_export_tag', tag);
}

async function runB12Autotest(context: Context): Promise<void> {
  log('autotest_phase', 'b12-start');
  const files: string[] = ['solo_clean.wav', 'dialogue.wav', 'noisy.wav'];
  b12Active = false;
  b12StopRequested = false;
  b12SegNo = 0;
  b12CycleNo = 0;
  b12CsvRows = [];
  b12PeakHwmKb = 0;
  b12PeakRssKb = 0;
  b12PeakPssKb = 0;
  log('b12_provider_state', b12ProviderState);
  log('b12_provider_mode', B12_PROVIDER_MODE);
  log('b12_num_threads', B12_NUM_THREADS);
  log('b12_target_segments', B12_TARGET_SEGMENTS);
  log('b12_cycle_segments', B12_CYCLE_SEGMENTS);
  log('b12_cycle_gap_ms', B12_CYCLE_GAP_MS);
  log('b12_idle_samples', B12_IDLE_SAMPLES);
  log('b12_idle_interval_ms', B12_IDLE_INTERVAL_MS);
  log('b12_gc_probe', B12_GC_PROBE ? 1 : 0);
  log('b12_pid', process.pid);
  log('b12_files', files.join(','));
  memCheckpoint('b12_before_loop');

  // 启动延迟：等主机侧 hilog/采样器就位，同时保留与 B10 一致的冷启动后静止段
  log('b12_start_delay_ms', B12_START_DELAY_MS);
  log('b12_start_delay_begin_ts_ms', Date.now());
  await sleepMs(B12_START_DELAY_MS);
  log('b12_start_delay_end_ts_ms', Date.now());

  b12T0 = Date.now();
  b12Active = true;
  log('b12_start_ts_ms', b12T0);
  b12Point(0, 0, 0, 'loop_start');

  let cycle: number = 0;
  let audioSec: number = 0;
  let stopReason: string = 'cycle-cap';
  while (b12SegNo < B12_TARGET_SEGMENTS && cycle < 40) {
    cycle += 1;
    b12CycleNo = cycle;
    const cycleTarget: number = Math.min(B12_TARGET_SEGMENTS, cycle * B12_CYCLE_SEGMENTS);
    log('b12_cycle', `c=${cycle},cycle_target=${cycleTarget},cum_seg=${b12SegNo}`);

    let guard: number = 0;
    while (b12SegNo < cycleTarget && guard < 12) {
      guard += 1;
      const segBefore: number = b12SegNo;
      for (let i = 0; i < files.length; i++) {
        if (b12SegNo >= cycleTarget) {
          break;
        }
        const m: DecodeMetrics = await decodeRawfile(context, files[i], `b12-c${cycle}-f${i + 1}`);
        audioSec += m.audioSec;
        log('b12_file_done', `c=${cycle},f=${files[i]},seg=${m.segCount},audio_sec=${m.audioSec.toFixed(3)},`
          + `elapsed_ms=${m.elapsedMs},rtf=${m.rtfTotal.toFixed(4)},cum_seg=${b12SegNo},cum_audio_sec=${audioSec.toFixed(1)}`);
      }
      if (b12StopRequested) {
        break;
      }
      if (b12SegNo <= segBefore) {
        log('b12_cycle_stall', `c=${cycle},seg=${b12SegNo}`);
        break;
      }
    }

    if (b12StopRequested || b12SegNo >= B12_TARGET_SEGMENTS) {
      stopReason = 'target-reached';
      break;
    }

    log('b12_cycle_gap_begin_ts_ms', Date.now());
    await sleepMs(B12_CYCLE_GAP_MS);
    b12Point(cycle, b12SegNo, 0, `gap-c${cycle}`);
    log('b12_cycle_gap_end_ts_ms', Date.now());

    // 中期导出：后段被 OOM/杀时 hilog 里仍有接近完整的 CSV
    if (cycle % 2 == 0) {
      b12ExportCsv(context, `mid${cycle}`);
    }
  }

  b12Active = false;
  const decodeWallMs: number = Date.now() - b12T0;
  log('b12_decode_phase_ms', decodeWallMs);
  log('b12_total_segments', b12SegNo);
  log('b12_total_audio_sec', audioSec.toFixed(1));
  log('b12_cycles', cycle);
  log('b12_stop_reason', stopReason);
  memCheckpoint('b12_after_loop');

  // 静置：先看自然回落（成分 B），再做强制 GC 锚点，避免 GC 污染静置曲线
  log('autotest_phase', 'b12-idle-start');
  for (let k = 1; k <= B12_IDLE_SAMPLES; k++) {
    await sleepMs(B12_IDLE_INTERVAL_MS);
    b12Point(cycle, b12SegNo, 0, `idle#${k}`);
  }
  log('autotest_phase', 'b12-idle-done');

  if (B12_GC_PROBE) {
    log('autotest_phase', 'b12-gc-probe-start');
    const before: ProcStatusMem = b11ReadProcStatus();
    let beforePss: number = -1;
    let beforeNative: number = -1;
    try {
      beforePss = parseInt(hidebug.getPss().toString(), 10) / 1024.0;
    } catch (e) {
      log('b12_gc_pss_error', String(e));
    }
    try {
      beforeNative = parseInt(hidebug.getNativeHeapAllocatedSize().toString(), 10) / 1048576.0;
    } catch (e) {
      log('b12_gc_native_error', String(e));
    }
    log('b12_gc_before', `pss_mb=${beforePss.toFixed(1)},native_mb=${beforeNative.toFixed(1)},`
      + `rss_kb=${before.vmrssKb},hwm_kb=${before.vmhwmKb}`);
    try {
      const p: string = await hidebug.dumpJsRawHeapData(true);
      log('b12_gc_dump_path', p);
    } catch (e) {
      log('b12_gc_dump_error', String(e));
    }
    const after: ProcStatusMem = b11ReadProcStatus();
    let afterPss: number = -1;
    let afterNative: number = -1;
    try {
      afterPss = parseInt(hidebug.getPss().toString(), 10) / 1024.0;
    } catch (e) {
      log('b12_gc_pss_error', String(e));
    }
    try {
      afterNative = parseInt(hidebug.getNativeHeapAllocatedSize().toString(), 10) / 1048576.0;
    } catch (e) {
      log('b12_gc_native_error', String(e));
    }
    log('b12_gc_after', `pss_mb=${afterPss.toFixed(1)},native_mb=${afterNative.toFixed(1)},`
      + `rss_kb=${after.vmrssKb},hwm_kb=${after.vmhwmKb}`);
    log('b12_gc_delta', `pss_mb=${(afterPss - beforePss).toFixed(1)},`
      + `native_mb=${(afterNative - beforeNative).toFixed(1)},rss_kb=${after.vmrssKb - before.vmrssKb}`);
    for (let k = 1; k <= 4; k++) {
      await sleepMs(10000);
      b12Point(cycle, b12SegNo, 0, `gc#${k}`);
    }
    log('autotest_phase', 'b12-gc-probe-done');
  }

  log('b12_peak_pss_mb', (b12PeakPssKb / 1024.0).toFixed(1));
  log('b12_peak_self_hwm_mb', (b12PeakHwmKb / 1024.0).toFixed(1));
  log('b12_peak_self_rss_mb', (b12PeakRssKb / 1024.0).toFixed(1));
  log('b12_end_ts_ms', Date.now());
  log('b12_total_wall_ms', Date.now() - b12T0);
  b12ExportCsv(context, 'final');
  log('autotest_phase', 'b12-done');
  workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: 'B12 autotest done' });
  workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-progress', progress: 100 });
}

/** B12 §3.3-1：兜底专项——配置文件不可达时回退 cpu，验证识别器正常出文本、无崩溃。 */
async function runB12FallbackTest(context: Context): Promise<void> {
  log('autotest_phase', 'b12-fallback-start');
  log('b12_fallback_test', 1);
  log('b12_provider_mode', B12_PROVIDER_MODE);
  log('b12_provider_state', b12ProviderState);
  await sleepMs(3000);
  const m: DecodeMetrics = await decodeRawfile(context, 'b5-a1.wav', 'b12-fallback');
  log('b12_fallback_provider_effective', b12ProviderState);
  log('b12_fallback_seg_count', m.segCount);
  log('b12_fallback_text', m.plain);
  log('b12_fallback_result', (m.segCount > 0 && m.plain.length > 0) ? 'pass' : 'fail');
  log('autotest_phase', 'b12-fallback-done');
  workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: 'B12 fallback done' });
  workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-progress', progress: 100 });
}

function buildWavHeader(dataBytes: number, sampleRate: number, channels: number, bits: number): Uint8Array {
  const h: Uint8Array = new Uint8Array(44);
  const dv: DataView = new DataView(h.buffer);
  h[0] = 82;  // R
  h[1] = 73;  // I
  h[2] = 70;  // F
  h[3] = 70;  // F
  dv.setUint32(4, 36 + dataBytes, true);
  h[8] = 87;  // W
  h[9] = 65;  // A
  h[10] = 86; // V
  h[11] = 69; // E
  h[12] = 102; // f
  h[13] = 109; // m
  h[14] = 116; // t
  h[15] = 32;  // space
  dv.setUint32(16, 16, true);
  dv.setUint16(20, 1, true);
  dv.setUint16(22, channels, true);
  dv.setUint32(24, sampleRate, true);
  dv.setUint32(28, sampleRate * channels * bits / 8, true);
  dv.setUint16(32, channels * bits / 8, true);
  dv.setUint16(34, bits, true);
  h[36] = 100; // d
  h[37] = 97;  // a
  h[38] = 116; // t
  h[39] = 97;  // a
  dv.setUint32(40, dataBytes, true);
  return h;
}

interface PcmVerify {
  path: string;
  fileBytes: number;
  dataBytes: number;
  samples: number;
  sec: number;
  errPct: number;
  maxAbsDiff: number;
  origMaxAbs: number;
  readMaxAbs: number;
}

/**
 * B5 §3.4：把采集到的 Float32 PCM（/32768 归一化）写成 WAV 落应用沙箱，
 * 写后在应用内回读（文件字节 + 头解析 + readWaveFromBinary 反解），
 * 校验字节数 / 样本数 / 时长（误差 <0.5%），并与原始 Float32 逐样本比对，
 * 以此核对文件链路与麦克风链路的归一化口径是否一致。
 */
function persistAndVerifyPcm(context: Context, samples: Float32Array): PcmVerify {
  const path: string = `${context.filesDir}/b5-mic.wav`;
  const dataBytes: number = samples.length * 2;
  const total: number = 44 + dataBytes;
  const buf: ArrayBuffer = new ArrayBuffer(total);
  const u8: Uint8Array = new Uint8Array(buf);
  u8.set(buildWavHeader(dataBytes, MIC_SAMPLE_RATE, 1, 16), 0);
  const dv: DataView = new DataView(buf);
  for (let i = 0; i < samples.length; i++) {
    let v: number = Math.round(samples[i] * 32768.0);
    if (v > 32767) {
      v = 32767;
    }
    if (v < -32768) {
      v = -32768;
    }
    dv.setInt16(44 + i * 2, v, true);
  }

  const fp = fileIo.openSync(path, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
  const written: number = fileIo.writeSync(fp.fd, buf);
  fileIo.fsyncSync(fp.fd);
  fileIo.closeSync(fp);

  const st = fileIo.statSync(path);
  const rb: ArrayBuffer = new ArrayBuffer(st.size);
  const rfp = fileIo.openSync(path);
  const readBytes: number = fileIo.readSync(rfp.fd, rb);
  fileIo.closeSync(rfp);

  const ru8: Uint8Array = new Uint8Array(rb);
  const rdv: DataView = new DataView(rb);
  const riff: string = String.fromCharCode(ru8[0], ru8[1], ru8[2], ru8[3]);
  const waveTag: string = String.fromCharCode(ru8[8], ru8[9], ru8[10], ru8[11]);
  const ch: number = rdv.getUint16(22, true);
  const sr: number = rdv.getUint32(24, true);
  const bits: number = rdv.getUint16(34, true);
  const dataBytesFile: number = rdv.getUint32(40, true);
  const samplesFile: number = Math.floor(dataBytesFile / (ch * bits / 8));
  const secFile: number = samplesFile / sr;
  const secOrig: number = samples.length / MIC_SAMPLE_RATE;
  const errPct: number = secOrig > 0 ? Math.abs(secFile - secOrig) / secOrig * 100.0 : 0;

  log('pcm_path', path);
  log('pcm_write_bytes', written);
  log('pcm_file_size', st.size);
  log('pcm_read_bytes', readBytes);
  log('pcm_header', `${riff}/${waveTag}/fmtPCM/${ch}ch/${sr}Hz/${bits}bit`);
  log('pcm_data_bytes', dataBytesFile);
  log('pcm_bytes_expected', dataBytes);
  log('pcm_samples_file', samplesFile);
  log('pcm_samples_expected', samples.length);
  log('pcm_sec_file', secFile.toFixed(3));
  log('pcm_sec_original', secOrig.toFixed(3));
  log('pcm_readback_err_pct', errPct.toFixed(4));

  // 归一化口径核对：用 readWaveFromBinary 反解刚写下的 WAV，与本机采集的 Float32 逐样本比
  let maxAbsDiff: number = 0;
  let origMaxAbs: number = 0;
  let readMaxAbs: number = 0;
  try {
    const wave: Wave = readWaveFromBinary(ru8);
    log('pcm_readback_wav_sample_rate', wave.sampleRate);
    log('pcm_readback_wav_samples', wave.samples.length);
    const n: number = Math.min(wave.samples.length, samples.length);
    for (let i = 0; i < n; i++) {
      const d: number = Math.abs(wave.samples[i] - samples[i]);
      if (d > maxAbsDiff) {
        maxAbsDiff = d;
      }
      const a: number = Math.abs(samples[i]);
      if (a > origMaxAbs) {
        origMaxAbs = a;
      }
      const b: number = Math.abs(wave.samples[i]);
      if (b > readMaxAbs) {
        readMaxAbs = b;
      }
    }
  } catch (e) {
    log('pcm_readback_wav_error', String(e));
  }
  log('pcm_orig_max_abs', origMaxAbs.toFixed(6));
  log('pcm_readback_max_abs', readMaxAbs.toFixed(6));
  log('pcm_norm_max_abs_diff', maxAbsDiff.toFixed(8));

  return {
    path: path,
    fileBytes: st.size,
    dataBytes: dataBytesFile,
    samples: samplesFile,
    sec: secFile,
    errPct: errPct,
    maxAbsDiff: maxAbsDiff,
    origMaxAbs: origMaxAbs,
    readMaxAbs: readMaxAbs,
  };
}

/** B5 §3.3：麦克风短录音 → PCM → VAD → 逐段解码，埋点与文件链路同口径。 */
function decodeMic(samples: Float32Array, captureMs: number, readCalls: number, tag: string): DecodeMetrics {
  vadMic.reset();

  const micSec: number = samples.length / MIC_SAMPLE_RATE;
  const expected: number = Math.round(captureMs * MIC_SAMPLE_RATE / 1000.0);
  log('decode_tag', tag);
  log('decode_source', 'mic');
  log('mic_sample_rate', MIC_SAMPLE_RATE);
  log('mic_samples', samples.length);
  log('mic_sec', micSec.toFixed(3));
  log('mic_capture_ms', captureMs);
  log('mic_read_calls', readCalls);
  log('mic_expected_samples', expected);
  log('mic_sample_diff_pct', expected > 0 ? (Math.abs(samples.length - expected) / expected * 100.0).toFixed(4) : '0');

  const resultList: string[] = [];
  const plainList: string[] = [];
  const segRtf: number[] = [];
  const segSecList: number[] = [];
  const segMsList: number[] = [];
  let segIndex: number = 0;
  let audioSec: number = 0;
  let elapsedMs: number = 0;

  let windowSize: number = vadMic.config.sileroVad.windowSize;
  if (vadMic.config.tenVad.model != '') {
    windowSize = vadMic.config.tenVad.windowSize;
  }

  const vadT0: number = Date.now();
  for (let i = 0; i < samples.length; i += windowSize) {
    const thisWindow: Float32Array = samples.subarray(i, i + windowSize)
    vadMic.acceptWaveform(thisWindow);
    if (i + windowSize >= samples.length) {
      vadMic.flush();
    }
    while (!vadMic.isEmpty()) {
      const segment: SpeechSegment = vadMic.front();
      const _startTime: number = (segment.start / MIC_SAMPLE_RATE);
      const _endTime: number = _startTime + segment.samples.length / MIC_SAMPLE_RATE;

      if (_endTime - _startTime < 0.2) {
        vadMic.pop();
        continue;
      }

      const startTime: string = _startTime.toFixed(2);
      const endTime: string = _endTime.toFixed(2);

      const stream: OfflineStream = recognizer.createStream();
      stream.acceptWaveform({ samples: segment.samples, sampleRate: MIC_SAMPLE_RATE });

      const t0: number = Date.now();
      recognizer.decode(stream);
      const result: OfflineRecognizerResult = recognizer.getResult(stream);
      const t1: number = Date.now();
      const decodeMs: number = t1 - t0;
      const segSec: number = segment.samples.length / MIC_SAMPLE_RATE;
      const rtfSeg: number = segSec > 0 ? (decodeMs / 1000.0) / segSec : 0;

      segIndex += 1;
      audioSec += segSec;
      elapsedMs += decodeMs;
      segRtf.push(rtfSeg);
      segSecList.push(segSec);
      segMsList.push(decodeMs);

      const text: string = `${startTime} -- ${endTime} ${result.text}`
      resultList.push(text);
      plainList.push(result.text);

      log('mic_seg', segIndex);
      log('mic_seg_start_sec', startTime);
      log('mic_seg_end_sec', endTime);
      log('mic_seg_sec', segSec.toFixed(3));
      log('mic_seg_elapsed_ms', decodeMs);
      log('mic_seg_rtf', rtfSeg.toFixed(4));
      log('mic_seg_lang', result.lang);
      log('mic_seg_text', `chars=${result.text.length}`);

      workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-mic-partial', text });
      vadMic.pop();
    }
  }

  const vadMs: number = Date.now() - vadT0;
  log('mic_seg_count', segIndex);
  log('mic_audio_sec', audioSec.toFixed(3));
  log('mic_elapsed_ms', elapsedMs);
  log('mic_vad_total_ms', vadMs);
  log('mic_rtf_total', audioSec > 0 ? ((elapsedMs / 1000.0) / audioSec).toFixed(4) : '0');
  log('mic_rtf_median', median(segRtf).toFixed(4));
  log('mic_seg_sec_list', segSecList.map((v: number) => v.toFixed(2)).join(','));
  log('mic_seg_ms_list', segMsList.join(','));

  return {
    text: resultList.join('\n\n'),
    plain: plainList.join(''),
    audioSec: audioSec,
    fileSec: micSec,
    elapsedMs: elapsedMs,
    vadMs: vadMs,
    segCount: segIndex,
    rtfMedian: median(segRtf),
    rtfTotal: audioSec > 0 ? (elapsedMs / 1000.0) / audioSec : 0,
  };
}

/**
 * B7 §3.3：60 s 心跳。格式按任务卡固定，一行内带序号/相对启动秒/累计推理完成段数/前后台/pid。
 * 放在 worker 线程而不是 UI 线程：后台/锁屏时若主线程被冻结，心跳仍能证明 worker 与进程活着。
 */
function b7Beat(): void {
  if (b7StartTs <= 0) {
    return;
  }
  b7BeatSeq += 1;
  const tRel: number = Math.floor((Date.now() - b7StartTs) / 1000);
  hilog.info(DOMAIN, TAG,
    `[AUTOTEST] bg.beat=n=${b7BeatSeq} t_rel_s=${tRel} completed=${b7Completed} state=${b7State} pid=${B7_PID}`);
  log('bg.beat_ts_ms', Date.now());
  log('bg.cap_sec', b7CaptureSec.toFixed(1));
  log('bg.chunks', b7Chunks);
  log('bg.infer_ms', b7InferMs);
}

function b7StartHeartbeat(startTs: number): void {
  if (b7BeatTimer != -1) {
    clearInterval(b7BeatTimer);
  }
  b7StartTs = startTs;
  b7State = 'foreground';
  b7Completed = 0;
  b7BeatSeq = 0;
  b7CaptureSec = 0;
  b7Chunks = 0;
  b7InferMs = 0;
  b7ProbeRtf = [];
  log('b7_heartbeat_start_ts_ms', Date.now());
  log('b7_heartbeat_interval_s', 60);
  log('b7_worker_pid', B7_PID);
  b7BeatTimer = setInterval(() => {
    b7Beat();
  }, 60000);
}

function b7StopHeartbeat(reason: string): void {
  if (b7BeatTimer != -1) {
    clearInterval(b7BeatTimer);
    b7BeatTimer = -1;
  }
  log('b7_heartbeat_stop_ts_ms', Date.now());
  log('b7_stop_reason', reason);
  log('b7_final_beats', b7BeatSeq);
  log('b7_final_completed', b7Completed);
  log('b7_final_chunks', b7Chunks);
  log('b7_final_capture_sec', b7CaptureSec.toFixed(1));
  log('b7_final_infer_ms', b7InferMs);
  log('b7_final_probe_count', b7ProbeRtf.length);
  log('b7_final_probe_rtf', b7ProbeRtf.length > 0 ? b7ProbeRtf.map((v: number) => v.toFixed(4)).join(',') : 'none');
}

/**
 * Defines the event handler to be called when the worker thread receives a message sent by the host thread.
 *
 * @param e message data
 */
workerPort.onmessage = (e: MessageEvents) => {
  const msgType = e.data['msgType'] as string;
  console.log(`msg-type: ${msgType}`)
  if (msgType == 'init-vad' && !vad) {
    const context = e.data['context'] as Context;
    appContext = context;
    const t0: number = Date.now();
    vad = initVad(context);
    log('vad_init_ms', Date.now() - t0);
    log('vad_init_done_ts_ms', Date.now());
    memCheckpoint('after_vad_init');
    // B11：Silero VAD（2.3MB 模型 + 60s 环形缓冲）增量锚点
    b11Sample('after_vad_init', `vad_init_ms=${Date.now() - t0},model_bytes=2327524,buf_sec=60`);
    console.log('init vad done');
    workerPort.postMessage({ 'msgType': 'init-vad-done' });
  }

  if (msgType == 'init-vad-mic' && !vadMic) {
    const context = e.data['context'] as Context;
    const t0: number = Date.now();
    vadMic = initVad(context);
    log('vad_mic_init_ms', Date.now() - t0);
    console.log('init vad mic done');
    workerPort.postMessage({ 'msgType': 'init-vad-mic-done' });
  }

  if (msgType == 'init-non-streaming-asr' && !recognizer) {
    const context = e.data['context'] as Context;
    log('autotest_phase', 'init-non-streaming-asr-start');
    const t0: number = Date.now();
    recognizer = initNonStreamingAsr(context);
    log('asr_init_ms', Date.now() - t0);
    log('worker_init_total_ms', Date.now() - WORKER_LOAD_MS);
    log('init_done_ts_ms', Date.now());
    log('init-non-streaming-asr-done', 'ok');
    memCheckpoint('after_init');
    workerPort.postMessage({ 'msgType': 'init-non-streaming-asr-done' });
  }

  if (msgType == 'init-vad-mic-request' && !vadMic) {
    const context = e.data['context'] as Context;
    const t0: number = Date.now();
    vadMic = initVad(context);
    log('vad_mic_init_ms', Date.now() - t0);
    workerPort.postMessage({ 'msgType': 'init-vad-mic-done' });
  }

  if (msgType == 'autotest-decode-rawfile') {
    const name = e.data['name'] as string;
    if (appContext) {
      decodeRawfile(appContext, name, 'single');
    } else {
      log('autotest_phase', 'decode-rawfile-error:no-context');
    }
  }

  if (msgType == 'autotest-b6p2') {
    if (appContext) {
      runB6P2Autotest(appContext);
    } else {
      log('autotest_phase', 'b6p2-error:no-context');
    }
  }

  if (msgType == 'autotest-b10') {
    if (appContext) {
      runB10Autotest(appContext).catch((err: Error) => {
        log('b10_fatal', err.message);
      });
    } else {
      log('autotest_phase', 'b10-error:no-context');
    }
  }

  if (msgType == 'autotest-b11') {
    if (appContext) {
      runB11Autotest(appContext).catch((err: Error) => {
        log('b11_fatal', err.message);
      });
    } else {
      log('autotest_phase', 'b11-error:no-context');
    }
  }

  if (msgType == 'autotest-b12') {
    if (appContext) {
      if (B12_FORCE_FALLBACK_TEST) {
        runB12FallbackTest(appContext).catch((err: Error) => {
          log('b12_fatal', err.message);
        });
      } else {
        runB12Autotest(appContext).catch((err: Error) => {
          log('b12_fatal', err.message);
        });
      }
    } else {
      log('autotest_phase', 'b12-error:no-context');
    }
  }

  if (msgType == 'autotest-b8') {
    if (appContext) {
      runB8Autotest(appContext).catch((err: Error) => {
        log('b8_fatal', err.message);
      });
    } else {
      log('autotest_phase', 'b8-error:no-context');
    }
  }

  if (msgType == 'autotest-b8-env') {
    const ctx: Context | undefined = appContext;
    if (ctx) {
      b8RunEnvCsv(ctx).then(() => b8RunEnvTagging(ctx)).then(() => {
        workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: 'B8 autotest done' });
      }).catch((err: Error) => {
        log('b8_fatal', err.message);
      });
    } else {
      log('autotest_phase', 'b8-env-error:no-context');
    }
  }

  if (msgType == 'autotest-b5') {
    if (appContext) {
      runB5FileAutotest(appContext);
    } else {
      log('autotest_phase', 'b5-autotest-error:no-context');
    }
  }

  if (msgType == 'non-streaming-asr-vad-decode') {
    const filename = e.data['filename'] as string;
    log('autotest_phase', `decode-file:${filename}`);
    try {
      const m: DecodeMetrics = decodeFile(filename, 'picker');
      workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-done', text: m.text });
    } catch (e) {
      log('decode_error', String(e));
      workerPort.postMessage({ msgType: 'non-streaming-asr-vad-decode-error', text: `Failed to decode ${filename}` });
    }

    workerPort.postMessage({ 'msgType': 'non-streaming-asr-vad-decode-progress', progress: 100 });
  }

  if (msgType == 'non-streaming-asr-vad-mic') {
    const samples: Float32Array = e.data['samples'] as Float32Array;
    const captureMs: number = e.data['captureMs'] as number;
    const readCalls: number = e.data['readCalls'] as number;
    const tag: string = e.data['tag'] as string;
    try {
      let pcm: PcmVerify | undefined = undefined;
      if (appContext) {
        pcm = persistAndVerifyPcm(appContext, samples);
      }
      const m: DecodeMetrics = decodeMic(samples, captureMs, readCalls, tag);
      const textOut: string = m.text == '' ? '(no speech detected)' : m.text;
      workerPort.postMessage({ msgType: 'non-streaming-asr-vad-mic-done', text: textOut });
      log('mic_done_text', textOut);
      if (pcm) {
        log('pcm_verify_summary', `bytes=${pcm.fileBytes}/${44 + pcm.dataBytes}, samples=${pcm.samples}/${samples.length}, sec=${pcm.sec.toFixed(3)}, err=${pcm.errPct.toFixed(4)}%, maxAbsDiff=${pcm.maxAbsDiff}`);
      }
    } catch (e) {
      log('mic_decode_error', String(e));
      workerPort.postMessage({ msgType: 'non-streaming-asr-vad-mic-error', text: `Failed to decode: ${e}` });
    }
  }

  // ===== B7：后台常驻回路 =====
  if (msgType == 'b7-config') {
    const startTs: number = e.data['startTs'] as number;
    b7StartHeartbeat(startTs);
  }

  if (msgType == 'b7-state') {
    b7State = e.data['state'] as string;
    log('b7_worker_state', b7State);
    log('b7_worker_state_ts_ms', Date.now());
  }

  if (msgType == 'b7-chunk') {
    const seq: number = e.data['seq'] as number;
    const samples: Float32Array = e.data['samples'] as Float32Array;
    const captureSec: number = e.data['captureSec'] as number;
    const chunkSec: number = e.data['chunkSec'] as number;
    const readCalls: number = e.data['readCalls'] as number;
    b7CaptureSec = captureSec;
    b7Chunks += 1;
    try {
      const m: DecodeMetrics = decodeMic(samples, Math.round(chunkSec * 1000), readCalls, `b7-chunk-${seq}`);
      b7Completed += m.segCount;
      b7InferMs += m.elapsedMs;
      log('b7_chunk_done', `seq=${seq},seg=${m.segCount},audio_sec=${m.audioSec.toFixed(3)},elapsed_ms=${m.elapsedMs},rtf=${m.rtfTotal.toFixed(4)},completed=${b7Completed},cap_sec=${captureSec.toFixed(1)}`);
      workerPort.postMessage({
        msgType: 'b7-chunk-done', seq: seq, segCount: m.segCount, completed: b7Completed,
        elapsedMs: m.elapsedMs, audioSec: m.audioSec, rtfTotal: m.rtfTotal, captureSec: captureSec
      });
    } catch (err) {
      log('b7_chunk_error', `seq=${seq},err=${err}`);
      workerPort.postMessage({
        msgType: 'b7-chunk-done', seq: seq, segCount: 0, completed: b7Completed,
        elapsedMs: 0, audioSec: 0, rtfTotal: 0, captureSec: captureSec
      });
    }
  }

  if (msgType == 'b7-probe-file') {
    const seq: number = e.data['seq'] as number;
    const name: string = e.data['name'] as string;
    if (appContext) {
      decodeRawfile(appContext, name, `b7-probe-${seq}`).then((m: DecodeMetrics) => {
        b7Completed += m.segCount;
        b7InferMs += m.elapsedMs;
        b7ProbeRtf.push(m.rtfTotal);
        log('b7_probe_done', `seq=${seq},seg=${m.segCount},audio_sec=${m.audioSec.toFixed(3)},elapsed_ms=${m.elapsedMs},rtf=${m.rtfTotal.toFixed(4)},completed=${b7Completed}`);
        workerPort.postMessage({
          msgType: 'b7-probe-done', seq: seq, segCount: m.segCount, completed: b7Completed,
          rtfTotal: m.rtfTotal, elapsedMs: m.elapsedMs
        });
      }).catch((err: Error) => {
        log('b7_probe_error', `seq=${seq},err=${err.message}`);
        workerPort.postMessage({ msgType: 'b7-probe-done', seq: seq, segCount: 0, completed: b7Completed, rtfTotal: 0, elapsedMs: 0 });
      });
    } else {
      log('b7_probe_error', 'no-context');
      workerPort.postMessage({ msgType: 'b7-probe-done', seq: seq, segCount: 0, completed: b7Completed, rtfTotal: 0, elapsedMs: 0 });
    }
  }

  if (msgType == 'b7-stop') {
    const reason: string = e.data['reason'] as string;
    b7StopHeartbeat(reason);
  }
}

/**
 * Defines the event handler to be called when the worker receives a message that cannot be deserialized.
 *
 * @param e message data
 */
workerPort.onmessageerror = (e: MessageEvents) => {
}

/**
 * Defines the event handler to be called when an exception occurs during worker execution.
 *
 * @param e error message
 */
workerPort.onerror = (e: ErrorEvent) => {
  log('worker_error', e.message);
}
