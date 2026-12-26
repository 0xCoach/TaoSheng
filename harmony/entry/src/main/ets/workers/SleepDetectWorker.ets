/**
 * 夜间声音检测 worker（对齐原版 NightSoundProcessor / NightDetector 的核心）：
 *  - 同一路 16k 单声道 PCM，2 秒一窗；
 *  - sherpa-onnx AudioTagging zipformer（AudioSet 527 类）逐窗打分；
 *  - Snoring>=0.10、Cough>=0.50；鼾声要求 28 秒内 >=3 个 positive 且 rhythm>=0.7、modulation>=0.3；
 *  - 鼾声 30 秒无命中结束，咳嗽 3 秒无命中结束；
 *  - 只保存事件片段 WAV（不保存整夜 PCM）；VAD 人声段另存为“梦话/夜间人声”片段。
 *
 * 协议（页面 → worker）：init / start / audio / stop / shutdown
 * 协议（worker → 页面）：ready / event / done / error
 */
import { ErrorEvent, MessageEvents, ThreadWorkerGlobalScope, worker } from '@kit.ArkTS';
import { VadNative, VadSegmentView } from '../core/VadNative';
import {
  audioTaggingAcceptWaveform,
  audioTaggingCompute,
  audioTaggingCreateOfflineStream,
  audioTaggingDestroyOfflineStream,
  audioTaggingDestroyTagger,
  createAudioTagging,
} from 'libtaoaac.so';
import { Context } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const workerPort: ThreadWorkerGlobalScope = worker.workerPort;
const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

const RATE: number = 16000;
const WINDOW: number = 32000; // 2 秒
const SUB: number = 8000; // 500ms 包络
const HISTORY_CAP: number = RATE * 60; // 60 秒回看，够鼾声/咳嗽取片段
const SNORE: number = 0.10;
const COUGH: number = 0.50;
const RHYTHM_MIN: number = 0.7;
const MODULATION_MIN: number = 0.3;
const SNORE_GAP_MS: number = 30000;
const COUGH_GAP_MS: number = 3000;
const POSITIVE_MS: number = 28000;
const TALK_MIN_SPEECH: number = 0.5;
/**
 * 梦话的最短时长。夜里 VAD 切出来的 1～2.5 秒“人声”，实测多半是短促的呼噜和翻身气流
 * （用户 2026-12-12 逐条回听确认）。这段时长里连一个完整音节都放不下，不可能是梦话，
 * 所以不再落成 talk 候选，直接按短鼾/环境声就地消化。
 */
const TALK_MIN_MS: number = 2500;
/** 短段判鼾声的低频能量占比门槛（700Hz 低通占比，昨夜真机数据标定 0.80）。 */
const TALK_SHORT_LFR: number = 0.80;
/** 单窗就足以开一段鼾声的强证据：散点短鼾靠它召回，不再要求 28 秒内凑满 3 次。 */
const SNORE_STRONG: number = 0.30;
// 媒体外放（另一台手机刷抖音、电视/电台）不是梦话：AudioSet 的音乐/电视类标签连续命中两窗才排除。
const MEDIA_MUSIC_MIN: number = 0.30;
const MEDIA_TV_MIN: number = 0.25;
const MEDIA_STRONG_MUSIC: number = 0.45;
const MEDIA_STRONG_TV: number = 0.35;
const MEDIA_HITS_MIN: number = 2;
const CACHE_WINDOWS: number = 60; // 2 分钟窗缓存

// ---- N6 夜间上下文事件（对齐原版 SnoreBreaks.find / LoudPicker）----
/** 鼾声中断：安静 10–60 秒，前 30 秒内打过鼾，安静后被一声 ≥15dB 的爆响打断，30 秒内又回到鼾声。 */
const BREAK_QUIET_MIN: number = 10000;
const BREAK_QUIET_MAX: number = 60000;
const BREAK_LOOKBACK: number = 30000;
const BREAK_BURST_DB: number = 15;
const BREAK_BURST_MAX: number = 3000;
/** 静默判据：相对 5 分钟背景 ≤3dB，且前一窗确实吵（否则从安静里切出来的都是“假起点”）。 */
const BREAK_QUIET_DB: number = 3;
/** 巨响：比背景高 25dB、不是说话/鼾声/咳嗽/电视，同一分钟内只记一次。 */
const LOUD_DB: number = 25;
const LOUD_SPEECH_MAX: number = 0.45;
const LOUD_COOLDOWN_MS: number = 60000;
/** 2 秒窗的“电平轨迹”只留 6 分钟，够一次中断的完整前后文。 */
const LEVEL_CAP: number = 180;
/** 中断片段的前后余量：对齐原版 NightTuning.BREAK_BEFORE=5s / BREAK_AFTER=8s。 */
const BREAK_CLIP_BEFORE: number = 5000;
const BREAK_CLIP_AFTER: number = 8000;
/** 单次中断片段封顶 90 秒（安静段最长 60 秒 + 前后余量，防脏数据拼出天量文件）。 */
const BREAK_CLIP_MAX: number = 90000;

interface LevelRow {
  at: number;
  above: number;
  snore: boolean;
}

/** 已判定、等后文够了再取片段的中断（原版 breakClips 的鸿蒙版）。 */
interface PendingBreak {
  startMs: number;
  endMs: number;
  burstDb: number;
}

let levels: LevelRow[] = [];
let breakSeen: Set<number> = new Set<number>();
/** 已经落过事件的结束时刻：原版 duplicates() 的去重口径（同一次中断别记成多条）。 */
let breakEnds: Set<number> = new Set<number>();
/** 等片段的那些中断。 */
let breakPending: PendingBreak[] = [];
let lastLoudAt: number = 0;

const MODEL_REL: string = 'env-tagging/model.int8.onnx';
const LABELS_REL: string = 'class_labels_indices.csv';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface InitMsg {
  msgType: string;
  context: Context;
  sessionDir: string;
  startMs: number;
  /** 用户确认反馈微调后的鼾声门槛；缺省 0.35。 */
  snoreVeto?: number;
}

interface AudioMsg {
  msgType: string;
  samples: Float32Array;
  seq: number;
}

interface ReadyMsg {
  msgType: string;
  ok: boolean;
  loadMs: number;
  modelPath: string;
  windowSize: number;
  err: string;
}

interface EventMsg {
  msgType: string;
  kind: string;
  startMs: number;
  endMs: number;
  score: number;
  aboveDb: number;
  clip: string;
  bytes: number;
  text: string;
  /** 2 秒窗最高鼾声分；用于报告侧复核。 */
  snoreScore?: number;
  /** 2 秒窗最高语音分。 */
  speechScore?: number;
  /** 包络周期性 0..1。 */
  periodicity?: number;
}

interface DoneMsg {
  msgType: string;
  ok: boolean;
  snoreMs: number;
  coughCount: number;
  talkCount: number;
  loudCount: number;
  windows: number;
  err: string;
}

interface TagOutMsg {
  msgType: string;
  w: number;
  db: number;
  bg: number;
  above: number;
  snore: number;
  cough: number;
  speech: number;
  rhythm: number;
  mod: number;
}

interface ErrorMsg {
  msgType: string;
  where: string;
  message: string;
}

/** 整夜声音地图的一格：5 秒的峰值与当时背景。 */
interface EnvOutMsg {
  msgType: string;
  at: number;
  peak: number;
  bg: number;
}

interface Scores {
  snore: number;
  cough: number;
  speech: number;
  music: number;
  media: number;
}

interface TagEvent {
  name: string;
  prob: number;
}

/** 与 .so 实测字段一致；不要加 resourceManager 参数（单参工厂）。 */
interface ZipModel {
  model: string;
}

interface CedModel {
  model: string;
}

interface TagModelConfig {
  zipformer: ZipModel;
  ced: CedModel;
  numThreads: number;
  debug: boolean;
  provider: string;
}

interface TagConfig {
  model: TagModelConfig;
  labels: string;
  topK: number;
}

class Window {
  startMs: number = 0;
  samples: Float32Array = new Float32Array(0);
  snore: number = 0;
  cough: number = 0;
  speech: number = 0;
  music: number = 0;
  media: number = 0;
  rhythm: number = 0;
  modulation: number = 0;
  aboveDb: number = 0;
  db: number = -120;
}

class Span {
  startMs: number = 0;
  endMs: number = 0;
  bestScore: number = 0;
  bestAbove: number = 0;
}

let tagger: object | undefined = undefined;
let vad: VadNative | undefined = undefined;
let windowSize: number = 512;
let sessionDir: string = '';
let sessionStartMs: number = 0;
let ready: boolean = false;

let history: Float32Array = new Float32Array(HISTORY_CAP);
let historyWrite: number = 0;
let pending: Float32Array = new Float32Array(0);
let windowBuf: Float32Array = new Float32Array(WINDOW);
let windowUsed: number = 0;
let windowStartMs: number = 0;
let totalWindows: number = 0;

let envelope: number[] = [];
let dbHistory: number[] = [];
let cache: Window[] = [];
let positive: number[] = [];

let snore: Span | undefined = undefined;
let cough: Span | undefined = undefined;
let eventSeq: number = 0;
let talkSeq: number = 0;
let snoreMs: number = 0;
let coughCount: number = 0;
let talkCount: number = 0;
let loudCount: number = 0;
/** 报告侧用户确认反馈会微调这个门槛：确认是鼾声越多，门槛越低。 */
let snoreVeto: number = 0.35;

/**
 * 整夜声音地图的 5 秒桶。
 * 检测本来每 2 秒算一次 db，但 2 秒一格画整夜是一万五千根柱，既画不动也看不出形状；
 * 原版取 5 秒一格。这里按子窗（0.5 秒）落桶，桶满推到页面；停止时把最后一桶也推出去，
 * 否则最后 5 秒永远是空的。
 */
const ENV_STEP_MS: number = 5000;
let envBucketAt: number = -1;
let envBucketPeak: number = -200;
let envBucketBg: number = -70;

function envFlush(): void {
  if (envBucketAt < 0 || envBucketPeak <= -199) {
    return;
  }
  const out: EnvOutMsg = {
    msgType: 'env', at: envBucketAt, peak: Math.round(envBucketPeak), bg: Math.round(envBucketBg),
  };
  workerPort.postMessage(out);
  envBucketPeak = -200;
}

/** 一个 0.5 秒子窗的峰值落进当前桶；跨桶先把旧桶推出去。 */
function envAccept(subAt: number, peakDb: number, bg: number): void {
  const bucket: number = Math.floor(subAt / ENV_STEP_MS) * ENV_STEP_MS;
  if (envBucketAt < 0) {
    envBucketAt = bucket;
  } else if (bucket !== envBucketAt) {
    envFlush();
    envBucketAt = bucket;
  }
  if (peakDb > envBucketPeak) {
    envBucketPeak = peakDb;
  }
  envBucketBg = bg;
}

function round(v: number): number {
  return Math.round(v);
}

function median(values: number[]): number {
  if (values.length === 0) {
    return -120;
  }
  const v: number[] = values.slice();
  v.sort((a: number, b: number) => a - b);
  const i: number = Math.floor(v.length / 2);
  return v.length % 2 === 1 ? v[i] : (v[i - 1] + v[i]) / 2;
}

function dbOf(rms: number): number {
  const v: number = 20 * Math.log10(Math.max(rms, 1e-6));
  return Math.max(-120, Math.min(0, round(v)));
}

function correlation(values: number[]): number {
  if (values.length < 12) {
    return 0.0;
  }
  const tail: number[] = values.slice(Math.max(0, values.length - 60));
  let mean: number = 0;
  for (let i = 0; i < tail.length; i++) {
    mean += tail[i];
  }
  mean = mean / tail.length;
  const c: number[] = [];
  for (let i = 0; i < tail.length; i++) {
    c.push(tail[i] - mean);
  }
  let best: number = 0.0;
  const maxLag: number = Math.min(12, Math.floor(c.length / 2));
  for (let lag = 4; lag <= maxLag; lag++) {
    let dot: number = 0;
    let aa: number = 0;
    let bb: number = 0;
    for (let i = lag; i < c.length; i++) {
      const a: number = c[i - lag];
      const b: number = c[i];
      dot += a * b;
      aa += a * a;
      bb += b * b;
    }
    if (aa > 1e-15 && bb > 1e-15) {
      const r: number = dot / Math.sqrt(aa * bb);
      if (r > best) {
        best = r;
      }
    }
  }
  return best;
}

function modulation(values: number[]): number {
  if (values.length === 0) {
    return 0.0;
  }
  let mean: number = 0;
  for (let i = 0; i < values.length; i++) {
    mean += values[i];
  }
  mean = mean / values.length;
  let sum: number = 0;
  for (let i = 0; i < values.length; i++) {
    const d: number = values[i] - mean;
    sum += d * d;
  }
  return Math.sqrt(sum / values.length) / (mean + 1e-12);
}

/**
 * 帧包络周期性：10ms 一帧 RMS，在 0.2~2.0 秒滞后的自相关峰值。
 * 鼾声/呼吸是一声声周期气流，峰值通常 >0.4；成句说话语句内部起伏更随机，通常 <0.4。
 * 这是报告侧复核用的第二证据，不替代 AudioSet 的 Snoring 分。
 */
/**
 * 700Hz 一阶低通后的能量占比。鼾声/呼吸/被子摩擦的能量几乎都在 700Hz 以下（实测昨夜
 * 62 条 1 秒级短段，八成以上占比 >0.8），而正常说话的高频辅音占比明显更低。
 * 比谱重心便宜得多，2 秒段算一遍不到 1ms，可以在 worker 里逐段跑。
 */
function lowFreqRatio(x: Float32Array): number {
  const a: number = 0.2157; // 2π*700/16000，归一化后的一阶系数
  let y: number = 0;
  let eLow: number = 0;
  let eAll: number = 0;
  for (let i = 0; i < x.length; i++) {
    const v: number = x[i];
    y += a * (v - y);
    eLow += y * y;
    eAll += v * v;
  }
  if (eAll <= 1e-9) {
    return 0;
  }
  return eLow / eAll;
}

function periodicityOf(x: Float32Array): number {
  const n: number = 400; // 25ms
  const h: number = 160; // 10ms
  if (x.length < n + h * 20) {
    return 0.0;
  }
  const frames: number = Math.floor((x.length - n) / h) + 1;
  const rms: number[] = [];
  for (let f = 0; f < frames; f++) {
    const off: number = f * h;
    let sum: number = 0;
    for (let i = 0; i < n; i++) {
      const v: number = x[off + i];
      sum += v * v;
    }
    rms.push(Math.sqrt(sum / n + 1e-12));
  }
  let mean: number = 0;
  for (let i = 0; i < rms.length; i++) {
    mean += rms[i];
  }
  mean = mean / rms.length;
  const c: number[] = [];
  for (let i = 0; i < rms.length; i++) {
    c.push(rms[i] - mean);
  }
  let base: number = 0;
  for (let i = 0; i < c.length; i++) {
    base += c[i] * c[i];
  }
  if (base < 1e-12) {
    return 0.0;
  }
  const lo: number = 20; // 0.2s
  const hi: number = Math.min(200, Math.floor(c.length / 2)); // 2.0s
  let best: number = 0.0;
  for (let lag = lo; lag <= hi; lag++) {
    let dot: number = 0;
    for (let i = lag; i < c.length; i++) {
      dot += c[i - lag] * c[i];
    }
    const r: number = dot / base;
    if (r > best) {
      best = r;
    }
  }
  return Math.max(0, Math.min(1, best));
}

function appendHistory(samples: Float32Array): void {
  if (samples.length >= HISTORY_CAP) {
    history.set(samples.subarray(samples.length - HISTORY_CAP, samples.length));
    historyWrite += samples.length;
    return;
  }
  const pos: number = historyWrite % HISTORY_CAP;
  const first: number = Math.min(samples.length, HISTORY_CAP - pos);
  history.set(samples.subarray(0, first), pos);
  if (first < samples.length) {
    history.set(samples.subarray(first, samples.length), 0);
  }
  historyWrite += samples.length;
}

function historySlice(fromAbs: number, toAbs: number): Float32Array {
  const earliest: number = Math.max(0, historyWrite - HISTORY_CAP);
  const from: number = Math.max(fromAbs, earliest);
  const to: number = Math.min(toAbs, historyWrite);
  if (to <= from) {
    return new Float32Array(0);
  }
  const out: Float32Array = new Float32Array(to - from);
  const startPos: number = from % HISTORY_CAP;
  const first: number = Math.min(out.length, HISTORY_CAP - startPos);
  out.set(history.subarray(startPos, startPos + first), 0);
  if (first < out.length) {
    out.set(history.subarray(0, out.length - first), first);
  }
  return out;
}

function ensureDir(path: string): void {
  if (!fileIo.accessSync(path)) {
    fileIo.mkdirSync(path, true);
  }
}

/** rawfile 落沙箱：环境音工厂只收绝对路径（B8 真机已证）。 */
async function stageToSandbox(context: Context, raw: string, outName: string): Promise<string> {
  const dir: string = `${context.filesDir}/sleep-model`;
  ensureDir(dir);
  const path: string = `${dir}/${outName}`;
  const data: Uint8Array = await context.resourceManager.getRawFileContent(raw);
  if (fileIo.accessSync(path)) {
    const old = fileIo.statSync(path);
    if (old.size === data.length) {
      log('sleep_stage_reuse', `${outName}:${old.size}`);
      return path;
    }
  }
  const ab: ArrayBuffer = new ArrayBuffer(data.length);
  new Uint8Array(ab).set(data);
  const fp = fileIo.openSync(path, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(fp.fd, ab);
  fileIo.fsyncSync(fp.fd);
  fileIo.closeSync(fp);
  log('sleep_stage', `${outName}:${data.length}`);
  return path;
}

function infer(samples: Float32Array): Scores {
  const out: Scores = { snore: 0, cough: 0, speech: 0, music: 0, media: 0 };
  if (tagger === undefined) {
    return out;
  }
  let stream: object | undefined = undefined;
  try {
    stream = audioTaggingCreateOfflineStream(tagger);
    audioTaggingAcceptWaveform(stream, { samples: samples, sampleRate: RATE });
    const res: object = audioTaggingCompute(tagger, stream, 527);
    const arr: TagEvent[] = res as TagEvent[];
    if (arr !== undefined && arr.length !== undefined) {
      for (let i = 0; i < arr.length; i++) {
        const name: string = arr[i].name;
        const prob: number = arr[i].prob;
        if (name === 'Snoring') {
          out.snore = prob;
        } else if (name === 'Cough') {
          out.cough = prob;
        } else if (name === 'Speech') {
          out.speech = prob;
        } else if (name === 'Music' || name === 'Pop music' || name === 'Background music' ||
          name === 'Soundtrack music' || name === 'Theme music' || name === 'Video game music' ||
          name === 'Electronic music' || name === 'Dance music' || name === 'Vocal music' ||
          name === 'Singing' || name === 'Male singing' || name === 'Female singing') {
          if (prob > out.music) {
            out.music = prob;
          }
        } else if (name === 'Television' || name === 'Radio') {
          if (prob > out.media) {
            out.media = prob;
          }
        }
      }
    }
  } catch (e) {
    log('sleep_infer_error', `${e}`);
  } finally {
    if (stream !== undefined) {
      try {
        audioTaggingDestroyOfflineStream(stream);
      } catch (e2) {
        log('sleep_stream_free_error', `${e2}`);
      }
    }
  }
  return out;
}

function writeWav(path: string, samples: Float32Array): number {
  const n: number = samples.length;
  const buf: ArrayBuffer = new ArrayBuffer(44 + n * 2);
  const dv: DataView = new DataView(buf);
  const put = (off: number, s: string): void => {
    for (let i = 0; i < s.length; i++) {
      dv.setUint8(off + i, s.charCodeAt(i));
    }
  };
  put(0, 'RIFF');
  dv.setUint32(4, 36 + n * 2, true);
  put(8, 'WAVE');
  put(12, 'fmt ');
  dv.setUint32(16, 16, true);
  dv.setUint16(20, 1, true);
  dv.setUint16(22, 1, true);
  dv.setUint32(24, RATE, true);
  dv.setUint32(28, RATE * 2, true);
  dv.setUint16(32, 2, true);
  dv.setUint16(34, 16, true);
  put(36, 'data');
  dv.setUint32(40, n * 2, true);
  for (let i = 0; i < n; i++) {
    let v: number = samples[i];
    if (v > 1) {
      v = 1;
    } else if (v < -1) {
      v = -1;
    }
    dv.setInt16(44 + i * 2, Math.round(v * 32767), true);
  }
  const fp = fileIo.openSync(path, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(fp.fd, buf);
  fileIo.fsyncSync(fp.fd);
  fileIo.closeSync(fp);
  return buf.byteLength;
}

function postEvent(kind: string, startMs: number, endMs: number, score: number, above: number,
  clip: string, bytes: number, text: string, snoreScore: number = 0,
  speechScore: number = 0, periodicity: number = 0): void {
  const msg: EventMsg = {
    msgType: 'event', kind: kind, startMs: startMs, endMs: endMs, score: score,
    aboveDb: above, clip: clip, bytes: bytes, text: text,
    snoreScore: snoreScore, speechScore: speechScore, periodicity: periodicity,
  };
  workerPort.postMessage(msg);
  log('sleep_event', `${kind}:${startMs}:${endMs}:${score.toFixed(3)}:${bytes}`);
}

interface LoudClip {
  rel: string;
  bytes: number;
}

/**
 * 把一段事件对应的 2 秒窗拼成 wav，返回相对 session 目录的路径与字节数。
 * 鼾声/咳嗽/人声/巨响共用这一份：原来只有前三种落片段，"很响的一下"只剩一个时间点，
 * 报告里点不动、也没法回听，等于列了个用户无法核实的东西。
 */
function writeClip(kind: string, startMs: number, endMs: number): LoudClip {
  const out: LoudClip = { rel: '', bytes: 0 };
  const list: Window[] = [];
  for (let i = 0; i < cache.length; i++) {
    const w: Window = cache[i];
    if (w.startMs >= startMs - 2000 && w.startMs < endMs + 2000) {
      list.push(w);
    }
  }
  if (list.length === 0) {
    return out;
  }
  list.sort((a: Window, b: Window) => a.startMs - b.startMs);
  let use: Window[] = list;
  if (kind === 'snore') {
    use = list.slice().sort((a: Window, b: Window) => b.aboveDb - a.aboveDb).slice(0, 15);
    use.sort((a: Window, b: Window) => a.startMs - b.startMs);
  } else if (kind === 'cough' || kind === 'loud') {
    // 咳嗽、巨响只保留最响的 5 个窗：瞬间声不需要整段，长了反而听不出重点。
    use = list.slice().sort((a: Window, b: Window) => b.aboveDb - a.aboveDb).slice(0, 5);
    use.sort((a: Window, b: Window) => a.startMs - b.startMs);
  }
  let total: number = 0;
  for (let i = 0; i < use.length; i++) {
    total += use[i].samples.length;
  }
  if (total === 0) {
    return out;
  }
  const pcm: Float32Array = new Float32Array(total);
  let off: number = 0;
  for (let i = 0; i < use.length; i++) {
    pcm.set(use[i].samples, off);
    off += use[i].samples.length;
  }
  ensureDir(`${sessionDir}/events`);
  const rel: string = `events/${kind}_${eventSeq}.wav`;
  eventSeq += 1;
  try {
    out.bytes = writeWav(`${sessionDir}/${rel}`, pcm);
    out.rel = rel;
  } catch (e) {
    log('sleep_clip_write_error', `${kind}:${e}`);
    out.bytes = 0;
    out.rel = '';
  }
  return out;
}

function saveEvent(kind: string, span: Span): void {
  const list: Window[] = [];
  for (let i = 0; i < cache.length; i++) {
    const w: Window = cache[i];
    if (w.startMs >= span.startMs - 2000 && w.startMs < span.endMs + 2000) {
      list.push(w);
    }
  }
  if (list.length === 0) {
    log('sleep_event_no_clip', `${kind}:${span.startMs}`);
    return;
  }
  list.sort((a: Window, b: Window) => a.startMs - b.startMs);
  let use: Window[] = list;
  if (kind === 'snore') {
    use = list.slice().sort((a: Window, b: Window) => b.aboveDb - a.aboveDb).slice(0, 15);
    use.sort((a: Window, b: Window) => a.startMs - b.startMs);
  } else if (kind === 'cough') {
    use = list.slice(0, 5);
  }
  const clip: LoudClip = writeClip(kind, span.startMs, span.endMs);
  if (clip.bytes === 0) {
    return;
  }
  const rel: string = clip.rel;
  const bytes: number = clip.bytes;
  let best: Window = use[0];
  let bestScore: number = kind === 'snore' ? use[0].snore : use[0].cough;
  for (let i = 1; i < use.length; i++) {
    if (use[i].aboveDb > best.aboveDb) {
      best = use[i];
    }
    const s: number = kind === 'snore' ? use[i].snore : use[i].cough;
    if (s > bestScore) {
      bestScore = s;
    }
  }
  const score: number = bestScore;
  postEvent(kind, span.startMs, span.endMs, score, best.aboveDb, rel, bytes, '');
  if (kind === 'snore') {
    snoreMs += Math.max(0, span.endMs - span.startMs);
  } else if (kind === 'cough') {
    coughCount += 1;
  }
}

function acceptSnore(at: number, scores: Scores, rhythm: number, mod: number, above: number): void {
  while (positive.length > 0 && positive[0] < at - POSITIVE_MS) {
    positive.shift();
  }
  const hit: boolean = scores.snore >= SNORE;
  if (hit) {
    positive.push(at);
  }
  if (snore !== undefined && at - snore.endMs >= SNORE_GAP_MS) {
    saveEvent('snore', snore);
    snore = undefined;
  }
  const accepted: boolean = hit && (snore !== undefined ||
    (positive.length >= 3 && rhythm >= RHYTHM_MIN && mod >= MODULATION_MIN) ||
    (scores.snore >= SNORE_STRONG && rhythm >= RHYTHM_MIN));
  if (accepted) {
    if (snore === undefined) {
      snore = new Span();
      snore.startMs = positive.length > 0 ? positive[0] : at;
      snore.bestScore = scores.snore;
      snore.bestAbove = above;
    }
    snore.endMs = at + 2000;
    if (scores.snore > snore.bestScore) {
      snore.bestScore = scores.snore;
    }
    if (above > snore.bestAbove) {
      snore.bestAbove = above;
    }
  }
}

function acceptCough(at: number, scores: Scores): void {
  if (cough !== undefined && at - cough.endMs >= COUGH_GAP_MS) {
    saveEvent('cough', cough);
    cough = undefined;
  }
  if (scores.cough >= COUGH) {
    if (cough === undefined) {
      cough = new Span();
      cough.startMs = at;
      cough.bestScore = scores.cough;
    }
    cough.endMs = at + 2000;
    if (scores.cough > cough.bestScore) {
      cough.bestScore = scores.cough;
    }
  }
}

/**
 * 鼾声中断（原版 SnoreBreaks.find 的 2 秒窗版）。
 *
 * 为什么不在结算层用 snore 事件倒推：真机上一段鼾声会被合成 20 分钟的整段事件，
 * 段内 10 秒级的呼吸停顿在事件时间轴上根本不可见，只能在窗级别看“电平掉下去—爆响—鼾声回来”。
 * 判据顺序就是呼吸暂停的声学形态，任何一条不满足都不记，宁少不多。
 */
function trackLevel(at: number, above: number, scores: Scores): void {
  levels.push({ at: at, above: above, snore: scores.snore >= SNORE });
  while (levels.length > LEVEL_CAP) {
    levels.shift();
  }
  detectSnoreBreak();
  flushBreaks(at);
  detectLoud(at, above, scores);
}

function detectSnoreBreak(): void {
  const step: number = 2000;
  for (let i = 1; i + 1 < levels.length; i++) {
    const first: LevelRow = levels[i];
    const prev: LevelRow = levels[i - 1];
    // 静默起点：上一窗吵、这一窗安静、时间连续；已经在下面判过的起点不再重复
    if (first.above > BREAK_QUIET_DB || prev.above <= BREAK_QUIET_DB) {
      continue;
    }
    if (prev.at + step !== first.at || breakSeen.has(first.at)) {
      continue;
    }
    let snoreBefore: boolean = false;
    for (let j = Math.max(0, i - Math.round(BREAK_LOOKBACK / step)); j < i; j++) {
      if (levels[j].snore) {
        snoreBefore = true;
        break;
      }
    }
    if (!snoreBefore) {
      continue;
    }
    let end: number = i;
    while (end < levels.length && levels[end].above <= BREAK_QUIET_DB &&
      (end === i || levels[end].at - levels[end - 1].at === step)) {
      end++;
    }
    // 安静还没结束（缓冲到头）：留在原地等下一窗，不能跳过——跳过去这段静默就再也判不到了
    if (end >= levels.length) {
      break;
    }
    const quiet: number = (end - i) * step;
    if (quiet < BREAK_QUIET_MIN || quiet > BREAK_QUIET_MAX ||
      levels[end].above < BREAK_BURST_DB || levels[end].at - levels[end - 1].at !== step) {
      // 必须保证 i 真的往前走：原版是 maxOf(i+1, end)。早期写成 max(i, end-1)，
      // 碰到“安静只有 1 窗（2 秒）就恢复”的形态（end=i+1）会原地打转，
      // worker 直接死循环、整夜事件全停。这是本轮自测复刻算法时抓出来的。
      i = Math.max(i + 1, end);
      continue;
    }
    // 爆响：那一声喘气不超过 3 秒。2 秒窗会把紧接的鼾声并进“爆响”，
    // 所以一旦这段里出现鼾声窗，就以第一声鼾声为爆响的终点（原版 500ms 粒度天然分得开）。
    let burst: number = end;
    while (burst < levels.length && levels[burst].above >= BREAK_BURST_DB &&
      (burst === end || levels[burst].at - levels[burst - 1].at === step)) {
      burst++;
    }
    if ((burst - end) * step > BREAK_BURST_MAX) {
      let firstSnore: number = -1;
      for (let k = end; k < burst; k++) {
        if (levels[k].snore) {
          firstSnore = k;
          break;
        }
      }
      if (firstSnore < 0) {
        i = Math.max(i + 1, end);
        continue;
      }
      burst = firstSnore;
    }
    // 30 秒内必须回到鼾声：这是“暂停后继续睡”和“醒来/换姿势”的分界
    let back: boolean = false;
    for (let k = burst; k < levels.length && levels[k].at <= levels[end].at + BREAK_LOOKBACK; k++) {
      if (levels[k].snore) {
        back = true;
        break;
      }
    }
    if (!back) {
      i = Math.max(i + 1, end);
      continue;
    }
    breakSeen.add(first.at);
    const eventEnd: number = levels[burst - 1].at + step;
    // 原版 duplicates()：结束时刻（那一声爆响）相同的只留最早开始的一条。
    // 2 秒窗在“安静格漂移”时会连出两条同样结束、起点不同的中断，报告里就成了两次。
    if (breakEnds.has(eventEnd)) {
      log('sleep_snore_break_dup', `${first.at}:${eventEnd}`);
      i = Math.max(i + 1, burst);
      continue;
    }
    breakEnds.add(eventEnd);
    // 先登记、不立刻投事件：片段要等爆响后 8 秒的声音进来才完整（原版 breakClips 同理）。
    breakPending.push({ startMs: first.at, endMs: eventEnd, burstDb: levels[end].above });
    log('sleep_snore_break', `${first.at}:${eventEnd}:${quiet}:${levels[end].above}`);
    i = Math.max(i + 1, burst);
  }
}

/**
 * 把等够后文的中断落成事件：片段 = 安静前 5 秒 → 爆响后 8 秒（原版 BREAK_BEFORE/AFTER）。
 *
 * 为什么必须带录音：报告里“鼾声中断 12 次”是一个用户无法核实、也无法反驳的数字。
 * 原版卡 210 专门给每次中断存整段供人工回听确认；鸿蒙之前只留时间点，等于列了个
 * 用户点不动的东西，和“巨响只有时间点”是同一个毛病。
 */
function flushBreaks(nowAt: number): void {
  if (breakPending.length === 0) {
    return;
  }
  const keep: PendingBreak[] = [];
  for (let i = 0; i < breakPending.length; i++) {
    const b: PendingBreak = breakPending[i];
    if (nowAt < b.endMs + BREAK_CLIP_AFTER) {
      keep.push(b);
      continue;
    }
    postBreak(b);
  }
  breakPending = keep;
}

/** 收尾时把还挂着的中断全部落盘（原版 finish() 里 breakClips.forEach{saveBreakClip}）。 */
function flushBreaksAll(): void {
  if (breakPending.length === 0) {
    return;
  }
  const list: PendingBreak[] = breakPending;
  breakPending = [];
  for (let i = 0; i < list.length; i++) {
    postBreak(list[i]);
  }
}

function postBreak(b: PendingBreak): void {
  const from: number = Math.max(b.startMs - BREAK_CLIP_BEFORE, b.endMs - BREAK_CLIP_MAX);
  const to: number = b.endMs + BREAK_CLIP_AFTER;
  const clip: LoudClip = writeClip('break', from, to);
  if (clip.rel === '') {
    log('sleep_snore_break_no_clip', `${b.startMs}`);
  }
  postEvent('snore_break', b.startMs, b.endMs, 0, b.burstDb, clip.rel, clip.bytes, '');
}

function detectLoud(at: number, above: number, scores: Scores): void {
  if (above < LOUD_DB || scores.speech >= LOUD_SPEECH_MAX) {
    return;
  }
  if (scores.snore >= SNORE || scores.cough >= COUGH) {
    return;
  }
  if (scores.media >= MEDIA_TV_MIN || scores.music >= MEDIA_MUSIC_MIN) {
    return;
  }
  if (at - lastLoudAt < LOUD_COOLDOWN_MS) {
    return;
  }
  lastLoudAt = at;
  loudCount += 1;
  // 巨响也要留片段：只给个时间点、点不动，用户就没法判断“这声到底是什么”。
  const clip: LoudClip = writeClip('loud', at, at + 2000);
  postEvent('loud', at, at + 2000, scores.speech, above, clip.rel, clip.bytes, '');
}

function processWindow(samples: Float32Array, at: number): void {
  totalWindows += 1;
  let sum: number = 0;
  for (let i = 0; i < samples.length; i++) {
    const v: number = samples[i];
    sum += v * v;
  }
  const rms: number = Math.sqrt(sum / samples.length);
  const db: number = dbOf(rms);
  const background: number = dbHistory.length > 0 ? median(dbHistory) : db;
  const above: number = db - background;

  for (let j = 0; j < 4; j++) {
    let s: number = 0;
    const from: number = j * SUB;
    const to: number = Math.min((j + 1) * SUB, samples.length);
    for (let i = from; i < to; i++) {
      const v: number = samples[i];
      s += v * v;
    }
    const subRms: number = Math.sqrt(s / Math.max(1, to - from));
    envelope.push(subRms);
    if (envelope.length > 60) {
      envelope.shift();
    }
    // 声音地图：每 0.5 秒一个峰值点，落到 5 秒桶里（bg 用本窗的背景，越靠后越稳）。
    envAccept(at + j * 500, dbOf(subRms), background);
  }
  const rhythm: number = correlation(envelope);
  const mod: number = modulation(envelope);
  dbHistory.push(db);
  if (dbHistory.length > 300) {
    dbHistory.shift();
  }

  const scores: Scores = infer(samples);
  const w: Window = new Window();
  w.startMs = at;
  w.samples = new Float32Array(samples.length);
  w.samples.set(samples);
  w.snore = scores.snore;
  w.cough = scores.cough;
  w.speech = scores.speech;
  w.music = scores.music;
  w.media = scores.media;
  w.rhythm = rhythm;
  w.modulation = mod;
  w.aboveDb = above;
  w.db = db;
  cache.push(w);
  while (cache.length > CACHE_WINDOWS) {
    cache.shift();
  }

  if (totalWindows % 15 === 0) {
    log('sleep_tag', `w=${totalWindows}:db=${db}:bg=${round(background)}:above=${above}:` +
      `snore=${scores.snore.toFixed(3)}:cough=${scores.cough.toFixed(3)}:` +
      `speech=${scores.speech.toFixed(3)}:music=${scores.music.toFixed(3)}:media=${scores.media.toFixed(3)}:` +
      `rhythm=${rhythm.toFixed(2)}:mod=${mod.toFixed(2)}`);
    const tagOut: TagOutMsg = {
      msgType: 'tag', w: totalWindows, db: db, bg: round(background), above: above,
      snore: Number(scores.snore.toFixed(3)), cough: Number(scores.cough.toFixed(3)),
      speech: Number(scores.speech.toFixed(3)), rhythm: Number(rhythm.toFixed(2)),
      mod: Number(mod.toFixed(2)),
    };
    workerPort.postMessage(tagOut);
  }
  acceptSnore(at, scores, rhythm, mod, above);
  acceptCough(at, scores);
  trackLevel(at, above, scores);
}

function handleTalk(seg: VadSegmentView): void {
  const fromAbs: number = Math.max(0, seg.start - Math.round(RATE * 0.3));
  const toAbs: number = Math.min(historyWrite, seg.start + seg.samples.length + Math.round(RATE * 0.2));
  if (toAbs - fromAbs < RATE / 2) {
    return;
  }
  const startMs: number = sessionStartMs + Math.round(fromAbs / RATE * 1000);
  const endMs: number = sessionStartMs + Math.round(toAbs / RATE * 1000);
  if (endMs - startMs < 600) {
    return;
  }
  if (endMs - startMs > 30000) {
    return;
  }
  let speech: number = 0;
  let snoreScore: number = 0;
  let coughScore: number = 0;
  let musicScore: number = 0;
  let mediaScore: number = 0;
  let mediaHits: number = 0;
  let above: number = 0;
  for (let i = 0; i < cache.length; i++) {
    const w: Window = cache[i];
    if (w.startMs + 2000 > startMs && w.startMs < endMs) {
      speech = Math.max(speech, w.speech);
      snoreScore = Math.max(snoreScore, w.snore);
      coughScore = Math.max(coughScore, w.cough);
      musicScore = Math.max(musicScore, w.music);
      mediaScore = Math.max(mediaScore, w.media);
      above = Math.max(above, w.aboveDb);
      if (w.music >= MEDIA_MUSIC_MIN || w.media >= MEDIA_TV_MIN) {
        mediaHits++;
      }
    }
  }
  // VAD 会把鼾声的周期性气流切成“语音”。不再要求“active snore 且 >=0.7”才拦：
  // 只要这段 2 秒窗里有明确的鼾声证据（默认 >=0.35，会随用户确认反馈微调），就不落成梦话。
  // Speech 分对鼾声也会很高（实测 0.98），所以不能再用 speech<0.2 当放行条件。
  if (snoreScore >= snoreVeto || (coughScore >= 0.5 && speech < 0.5)) {
    log('sleep_talk_skip_snore', `snore=${snoreScore.toFixed(2)}:veto=${snoreVeto.toFixed(2)}:` +
      `cough=${coughScore.toFixed(2)}:speech=${speech.toFixed(2)}:dur=${endMs - startMs}`);
    return;
  }
  // 另一台手机刷抖音/电视外放：音乐或电视标签连续出现，按媒体音排除，不当梦话。
  const strongMedia: boolean = musicScore >= MEDIA_STRONG_MUSIC || mediaScore >= MEDIA_STRONG_TV;
  const weakMedia: boolean = mediaHits >= MEDIA_HITS_MIN &&
    (musicScore >= MEDIA_MUSIC_MIN || mediaScore >= MEDIA_TV_MIN);
  if (strongMedia && mediaHits >= 1 || weakMedia) {
    log('sleep_talk_skip_media',
      `hits=${mediaHits}:music=${musicScore.toFixed(2)}:media=${mediaScore.toFixed(2)}:dur=${endMs - startMs}`);
    return;
  }
  // VAD 会把提示音/环境短音也切成段；Speech 分数太低的不进梦话列表，避免堆一串无意义片段。
  if (speech < TALK_MIN_SPEECH) {
    log('sleep_talk_skip_low_speech', `speech=${speech.toFixed(2)}:dur=${endMs - startMs}`);
    return;
  }
  const pcm: Float32Array = historySlice(fromAbs, toAbs);
  if (pcm.length === 0) {
    return;
  }
  const periodic: number = periodicityOf(pcm);
  const lfr: number = lowFreqRatio(pcm);
  const durMs: number = endMs - startMs;
  // 短段就地消化：说一句话最少也要一两秒，不到 2.5 秒的段不可能是完整梦话。
  // 判定依据换成低频能量占比（昨夜真机数据标定 0.80），鼾声/呼吸/翻身摩擦都在这一侧；
  // 判成鼾声的并入 snoreMs，其余按环境声丢弃，都不再进 talk/pending。
  if (durMs < TALK_MIN_MS) {
    if (lfr >= TALK_SHORT_LFR || periodic >= 0.40 || snoreScore >= 0.10) {
      snoreMs += Math.max(0, durMs);
      log('sleep_short_snore', `dur=${durMs}:lfr=${lfr.toFixed(2)}:per=${periodic.toFixed(2)}:` +
        `snore=${snoreScore.toFixed(2)}`);
    } else {
      log('sleep_short_drop', `dur=${durMs}:lfr=${lfr.toFixed(2)}:speech=${speech.toFixed(2)}`);
    }
    return;
  }
  ensureDir(`${sessionDir}/talk`);
  const rel: string = `talk/${talkSeq}.wav`;
  talkSeq += 1;
  let bytes: number = 0;
  try {
    bytes = writeWav(`${sessionDir}/${rel}`, pcm);
  } catch (e) {
    log('sleep_talk_write_error', `${e}`);
    return;
  }
  talkCount += 1;
  postEvent('talk', startMs, endMs, speech, above, rel, bytes, '',
    snoreScore, speech, periodic);
}

function drainVad(): void {
  if (vad === undefined) {
    return;
  }
  while (!vad.isEmpty()) {
    const segment: VadSegmentView = vad.front();
    try {
      handleTalk(segment);
    } catch (e) {
      log('sleep_vad_segment_error', `${e}`);
    } finally {
      vad.pop();
    }
  }
}

function feed(samples: Float32Array): void {
  if (!ready || samples.length === 0) {
    return;
  }
  appendHistory(samples);

  // 2 秒窗只消费“本次新到”的 PCM；pending 是 VAD 的 512 样本余量，不能重复进窗口。
  let off: number = 0;
  while (off < samples.length) {
    const n: number = Math.min(samples.length - off, WINDOW - windowUsed);
    windowBuf.set(samples.subarray(off, off + n), windowUsed);
    windowUsed += n;
    off += n;
    if (windowUsed === WINDOW) {
      processWindow(windowBuf, windowStartMs);
      windowStartMs += 2000;
      windowBuf = new Float32Array(WINDOW);
      windowUsed = 0;
    }
  }

  if (vad !== undefined) {
    let buf: Float32Array;
    if (pending.length > 0) {
      buf = new Float32Array(pending.length + samples.length);
      buf.set(pending, 0);
      buf.set(samples, pending.length);
    } else {
      buf = samples;
    }
    let voff: number = 0;
    while (voff + windowSize <= buf.length) {
      const frame: Float32Array = buf.subarray(voff, voff + windowSize);
      vad.acceptWaveform(frame);
      voff += windowSize;
      drainVad();
    }
    if (voff < buf.length) {
      pending = buf.slice(voff, buf.length);
    } else {
      pending = new Float32Array(0);
    }
  }
}

function resetSession(): void {
  history = new Float32Array(HISTORY_CAP);
  historyWrite = 0;
  pending = new Float32Array(0);
  windowBuf = new Float32Array(WINDOW);
  windowUsed = 0;
  windowStartMs = sessionStartMs;
  totalWindows = 0;
  envelope = [];
  dbHistory = [];
  envBucketAt = -1;
  envBucketPeak = -200;
  envBucketBg = -70;
  cache = [];
  positive = [];
  snore = undefined;
  cough = undefined;
  eventSeq = 0;
  talkSeq = 0;
  snoreMs = 0;
  coughCount = 0;
  talkCount = 0;
  loudCount = 0;
  levels = [];
  breakSeen = new Set<number>();
  breakEnds = new Set<number>();
  breakPending = [];
  lastLoudAt = 0;
}

async function onInit(msg: InitMsg): Promise<void> {
  const t0: number = Date.now();
  let err: string = '';
  let modelPath: string = '';
  try {
    sessionDir = msg.sessionDir;
    sessionStartMs = msg.startMs;
    ensureDir(sessionDir);
    ensureDir(`${sessionDir}/events`);
    ensureDir(`${sessionDir}/talk`);
    const mp: string = await stageToSandbox(msg.context, MODEL_REL, 'night-model.int8.onnx');
    const lp: string = await stageToSandbox(msg.context, LABELS_REL, 'night-labels.csv');
    modelPath = mp;
    const zm: ZipModel = { model: mp };
    const cm: CedModel = { model: '' };
    const mc: TagModelConfig = { zipformer: zm, ced: cm, numThreads: 1, debug: false, provider: 'cpu' };
    const cfg: TagConfig = { model: mc, labels: lp, topK: 527 };
    const t1: number = Date.now();
    tagger = createAudioTagging(cfg);
    log('sleep_tagger_load_ms', Date.now() - t1);
    if (vad !== undefined) {
      try {
        vad.release();
      } catch (eOld) {
        log('sleep_vad_release_error', `${eOld}`);
      }
      vad = undefined;
    }
    vad = new VadNative(msg.context, 0.25, 0.15, 0.5, 512, 60);
    windowSize = vad.windowSize;
    resetSession();
    ready = true;
    log('sleep_tagger_ready', `${modelPath}:${Date.now() - t0}ms`);
  } catch (e) {
    err = `${e}`;
    ready = false;
    if (tagger !== undefined) {
      try {
        audioTaggingDestroyTagger(tagger);
      } catch (e2) {
        log('sleep_tagger_free_error', `${e2}`);
      }
      tagger = undefined;
    }
    log('sleep_init_error', err);
  }
  const out: ReadyMsg = {
    msgType: 'ready', ok: err === '' && tagger !== undefined && vad !== undefined,
    loadMs: Date.now() - t0, modelPath: modelPath, windowSize: windowSize, err: err,
  };
  workerPort.postMessage(out);
}

function onStop(): void {
  try {
    if (vad !== undefined) {
      vad.flush();
      drainVad();
    }
  } catch (e) {
    log('sleep_vad_flush_error', `${e}`);
  }
  // #253：VAD 60 秒环形缓冲约 3.84MB，会话结束立即释放（上游 new Vad 没有 destroy，只能等 GC）。
  if (vad !== undefined) {
    try {
      vad.release();
    } catch (e2) {
      log('sleep_vad_release_error', `${e2}`);
    }
    vad = undefined;
  }
  if (snore !== undefined) {
    saveEvent('snore', snore);
    snore = undefined;
  }
  if (cough !== undefined) {
    saveEvent('cough', cough);
    cough = undefined;
  }
  // 还挂着的中断收尾落盘：最后 8 秒后文不会再有，但不能把这一条丢掉。
  flushBreaksAll();
  // 最后一桶还没满 5 秒，不推就永远缺最后几秒（图上结尾会莫名断开）。
  envFlush();
  const out: DoneMsg = {
    msgType: 'done', ok: true, snoreMs: snoreMs, coughCount: coughCount,
    talkCount: talkCount, loudCount: loudCount, windows: totalWindows, err: '',
  };
  workerPort.postMessage(out);
  log('sleep_worker_done', `${snoreMs}:${coughCount}:${talkCount}:${totalWindows}`);
  ready = false;
}

workerPort.onmessage = (e: MessageEvents) => {
  const type: string = (e.data as Record<string, string>).msgType;
  try {
    if (type === 'init') {
      const initMsg: InitMsg = e.data as InitMsg;
      const v: number = initMsg.snoreVeto ?? 0.35;
      snoreVeto = Number.isNaN(v) ? 0.35 : Math.max(0.15, Math.min(0.6, v));
      onInit(initMsg).catch((err: Error) => {
        const out: ErrorMsg = { msgType: 'error', where: 'init', message: `${err}` };
        workerPort.postMessage(out);
      });
    } else if (type === 'audio') {
      feed((e.data as AudioMsg).samples);
    } else if (type === 'stop') {
      onStop();
    } else if (type === 'shutdown') {
      if (tagger !== undefined) {
        try {
          audioTaggingDestroyTagger(tagger);
        } catch (err2) {
          log('sleep_tagger_free_error', `${err2}`);
        }
        tagger = undefined;
      }
      if (vad !== undefined) {
        try {
          vad.release();
        } catch (err3) {
          log('sleep_vad_release_error', `${err3}`);
        }
        vad = undefined;
      }
      workerPort.close();
    }
  } catch (err) {
    const out: ErrorMsg = { msgType: 'error', where: type, message: `${err}` };
    workerPort.postMessage(out);
    log('sleep_worker_error', `${type}:${err}`);
  }
};

workerPort.onerror = (err: ErrorEvent) => {
  const out: ErrorMsg = { msgType: 'error', where: 'worker', message: err.message };
  workerPort.postMessage(out);
};
