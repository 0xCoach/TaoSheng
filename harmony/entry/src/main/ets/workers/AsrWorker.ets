/**
 * 阶段 1 流式 ASR worker：VAD 切段 + 逐段离线解码。
 * 协议（页面 → worker）：init / audio / stop / shutdown
 * 协议（worker → 页面）：ready / segment / stopped / error
 */
import { ErrorEvent, MessageEvents, ThreadWorkerGlobalScope, worker, process } from '@kit.ArkTS';
import {
  OfflineRecognizer,
  OfflineRecognizerConfig,
  OfflineModelConfig,
  OfflineRecognizerResult,
  OfflineStream,
  SileroVadConfig,
  TenVadConfig,
  SpeechSegment,
  Vad,
  VadConfig,
} from 'sherpa_onnx';
import { Context } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { tierModelConfig, tierModelPath } from '../core/ModelTier';

const workerPort: ThreadWorkerGlobalScope = worker.workerPort;
const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const SAMPLE_RATE: number = 16000;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface InitMsg {
  msgType: string;
  context: Context;
  tier: number;
  numThreads: number;
  arenaOff: boolean;
  vadOnly: boolean;
}

interface AudioMsg {
  msgType: string;
  samples: Float32Array;
  seq: number;
}

interface CtrlMsg {
  msgType: string;
}

interface ReadyMsg {
  msgType: string;
  ok: boolean;
  tier: number;
  loadMs: number;
  modelFile: string;
  provider: string;
  windowSize: number;
  err: string;
}

interface SegmentMsg {
  msgType: string;
  index: number;
  text: string;
  startSec: number;
  endSec: number;
  decodeMs: number;
  rtf: number;
  lang: string;
}

interface StoppedMsg {
  msgType: string;
  segments: number;
  audioSec: number;
  decodeMs: number;
}

interface SegmentAudioMsg {
  msgType: string;
  index: number;
  startSec: number;
  endSec: number;
  samples: Float32Array;
}

interface ErrorMsg {
  msgType: string;
  where: string;
  message: string;
}

let recognizer: OfflineRecognizer | undefined = undefined;
let vad: Vad | undefined = undefined;
let windowSize: number = 512;
let pending: Float32Array = new Float32Array(0);
// 原版 CaptureTuning：前导 1s、尾静音 2s、最短人声 1s、单段最长 5 分钟。
// 鸿蒙版此前是 0.5s/0.5s/0.15s/60s，句子被切得太碎，云端 ASR 缺上下文，识别率明显低于原版。
const PREROLL_SAMPLES: number = SAMPLE_RATE;
const HISTORY_CAP: number = SAMPLE_RATE * 30;
/** 低于 -54dBFS 的帧直接当静音，别让空调/路噪被 VAD 当成人声。 */
const RMS_GATE: number = 0.002;
/**
 * #257 低电平 MIC 的 VAD 检测输入归一（第一性原理：Silero 训练分布是正常近讲电平，输入低 15–20dB 时语音概率整体偏低，
 * 于是「说话声小/隔得远」就整段不触发）。
 * 做法：慢速 AGC（瞬时起、约 8s 释放）把 512 帧的检测输入拉到目标 RMS；只作用于送 VAD 的副本与检测段音频，
 * 麦克风原始 PCM 不改。原版 TaoSheng 对低增益外接麦也走 detectionGain（0.02/rms，1..8 倍），同一思路。
 * 目标 0.04、上限 8 倍、阈值 0.35 由离线仿真（silero_vad.onnx 同一模型/576 窗口协议）标定：
 * 语音 p90 在 -38/-42/-46dBFS 时检出率 0.62/0.53/0.02 → 0.69/0.61/0.24（zh），en 0.54/0.29/0.06 → 0.68/0.52/0.31；
 * 纯白噪/粉噪在 -35..-45dBFS 下最高概率仅 0.08，阈值降到 0.35 不引入误报。
 */
const VAD_AGC_TARGET: number = 0.04;
const VAD_AGC_MAX_GAIN: number = 8;
const VAD_AGC_RELEASE: number = 0.996;   // 每 32ms 帧释放一档，τ≈8s
const VAD_THRESHOLD: number = 0.35;
/**
 * 语音频带能量占比门槛：二阶高通 300Hz 后的能量 / 总能量。
 * 背景：AGC 上限 8 倍会把 300Hz 以下为主的环境隆隆声（空调/风扇/风噪）拉到 0.04 RMS 电平，Silero 对其偶发误判，
 * 切出长段后转写全是胡话（2026-12-23 16:31 实测两段占比仅 0.179/0.214）。
 * 当日 132 段真人语音该占比最低 0.279（中位 0.545），门槛取 0.25：只丢低频隆隆声，不碰真人语音。
 */
const VAD_MIN_SPEECH_BAND: number = 0.25;
const VAD_BAND_FC: number = 300;

function speechBandRatio(x: Float32Array): number {
  const w0: number = 2 * Math.PI * VAD_BAND_FC / SAMPLE_RATE;
  const alpha: number = Math.sin(w0) / (2 * 0.7071);
  const c: number = Math.cos(w0);
  const b0: number = (1 + c) / 2;
  const b1: number = -(1 + c);
  const b2: number = (1 + c) / 2;
  const a0: number = 1 + alpha;
  const a1: number = -2 * c;
  const a2: number = 1 - alpha;
  let x1: number = 0;
  let x2: number = 0;
  let y1: number = 0;
  let y2: number = 0;
  let ey: number = 0;
  let ex: number = 0;
  for (let i = 0; i < x.length; i++) {
    const v: number = x[i];
    const o: number = (b0 * v + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2) / a0;
    x2 = x1;
    x1 = v;
    y2 = y1;
    y1 = o;
    ey += o * o;
    ex += v * v;
  }
  return ex > 0 ? ey / ex : 0;
}
let agcLevel: number = 0;
let vadGain: number = 1;
let agcLogFrames: number = 0;
let history: Float32Array = new Float32Array(HISTORY_CAP);
let historyWrite: number = 0;
let lastDet: boolean = false;
let segIndex: number = 0;
let audioSec: number = 0;
let decodeMsTotal: number = 0;
let vadOnlyMode: boolean = true;

function ensureOrtConfig(context: Context): string {
  const path: string = `${context.filesDir}/ort.config`;
  const content: string = 'EnableCpuMemArena=0;EnableMemPattern=0;';
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE);
  fileIo.truncateSync(f.fd, 0);
  fileIo.writeSync(f.fd, content);
  fileIo.closeSync(f);
  return path;
}

function buildRecognizer(context: Context, tier: number, numThreads: number, arenaOff: boolean): OfflineRecognizer {
  const config: OfflineRecognizerConfig = new OfflineRecognizerConfig();
  config.modelConfig = tierModelConfig(tier);
  config.modelConfig.debug = false;
  config.ruleFsts = '';
  config.modelConfig.numThreads = numThreads;
  config.modelConfig.provider = arenaOff ? `cpu:${ensureOrtConfig(context)}` : 'cpu';
  const modelFile: string = tierModelPath(config.modelConfig, tier);
  log('asr_tier', tier);
  log('asr_model_file', modelFile);
  log('asr_provider', config.modelConfig.provider);
  log('asr_num_threads', numThreads);
  const t0: number = Date.now();
  const r: OfflineRecognizer = new OfflineRecognizer(config, context.resourceManager);
  log('model_load_ms', Date.now() - t0);
  return r;
}

function buildVad(context: Context): Vad {
  // 原版同款：最短人声 1s、静音 2s 才断句、单段上限 5 分钟。
  // 之前 0.15s/0.5s 会把一句话拆成几个短段，SenseVoice 丢上下文后错字明显增多。
  const config: VadConfig = new VadConfig(
    new SileroVadConfig('silero_vad.onnx', VAD_THRESHOLD, 1.0, 2.0, 512),
    new TenVadConfig('', 0.5, 1.0, 2.0, 256),
    SAMPLE_RATE,
    false,
    1,
  );
  log('vad_cfg', `thr=${VAD_THRESHOLD} minSpeech=1.0 minSilence=2.0 win=512 max=300s agc=${VAD_AGC_TARGET}x${VAD_AGC_MAX_GAIN}`);
  return new Vad(config, 300, context.resourceManager);
}

function frameRms(frame: Float32Array): number {
  let sum: number = 0;
  for (let i = 0; i < frame.length; i++) {
    sum += frame[i] * frame[i];
  }
  return frame.length > 0 ? Math.sqrt(sum / frame.length) : 0;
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

/** 取 [fromAbs, toAbs) 的历史音频；超出保留范围的部分自动截断。 */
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

/** 段的起点回补前导静音/字头，起点早于 0 时截到 0。 */
function prerollStart(segmentStart: number): number {
  return Math.max(0, segmentStart - PREROLL_SAMPLES);
}

function decodeSegment(segment: SpeechSegment): void {
  const fromAbs: number = prerollStart(segment.start);
  const preRaw: Float32Array = historySlice(fromAbs, segment.start);
  // #257 历史里存的是麦克风原始 PCM，而 segment.samples 是 VAD 收到的 AGC 副本：前导按当前增益放大到同一电平，
  // 否则段首 1 秒比正文低 10–18dB，ASR 的段内响度统计和首字都会吃亏。
  const pre: Float32Array = new Float32Array(preRaw.length);
  const pg: number = vadGain;
  for (let i = 0; i < preRaw.length; i++) {
    const v: number = preRaw[i] * pg;
    pre[i] = v > 0.97 ? 0.97 : (v < -0.97 ? -0.97 : v);
  }
  // 必须拷贝到普通 ArrayBuffer：VAD 的 samples 是 NAPI 外部内存，直接 postMessage 会
  // “Serialize don't support clone arraybuffer has external allocated buffer”。
  const samples: Float32Array = new Float32Array(pre.length + segment.samples.length);
  samples.set(pre, 0);
  samples.set(segment.samples, pre.length);
  log('seg_pre_ms', (pre.length / SAMPLE_RATE * 1000).toFixed(0));
  log('seg_start_s', (segment.start / SAMPLE_RATE).toFixed(1));
  log('hist_s', (historyWrite / SAMPLE_RATE).toFixed(1));
  const startSec: number = fromAbs / SAMPLE_RATE;
  const endSec: number = startSec + samples.length / SAMPLE_RATE;
  if (endSec - startSec < 0.2) {
    return;
  }
  const bandRatio: number = speechBandRatio(samples);
  if (bandRatio < VAD_MIN_SPEECH_BAND) {
    log('seg_drop', `lowband=${bandRatio.toFixed(2)}:${(endSec - startSec).toFixed(2)}s`);
    return;
  }
  segIndex += 1;
  audioSec += endSec - startSec;
  if (vadOnlyMode) {
    const audio: SegmentAudioMsg = {
      msgType: 'segaudio',
      index: segIndex,
      startSec: startSec,
      endSec: endSec,
      samples: samples,
    };
    log('seg_audio_post', `${segIndex}:${(endSec - startSec).toFixed(2)}s`);
    workerPort.postMessage(audio);
    return;
  }
  if (!recognizer) {
    return;
  }
  const stream: OfflineStream = recognizer.createStream();
  stream.acceptWaveform({ samples: samples, sampleRate: SAMPLE_RATE });
  const t0: number = Date.now();
  recognizer.decode(stream);
  const result: OfflineRecognizerResult = recognizer.getResult(stream);
  const ms: number = Date.now() - t0;
  const text: string = result.text;
  const sec: number = endSec - startSec;
  const rtf: number = sec > 0 ? (ms / 1000.0) / sec : 0;

  decodeMsTotal += ms;
  log('seg_index', segIndex);
  log('seg_sec', sec.toFixed(3));
  log('seg_rtf', rtf.toFixed(4));
  // 不把转写原文写进系统日志，只记长度。
  log('seg_text', `chars=${text.length}`);

  const out: SegmentMsg = {
    msgType: 'segment',
    index: segIndex,
    text: text,
    startSec: startSec,
    endSec: endSec,
    decodeMs: ms,
    rtf: rtf,
    lang: result.lang,
  };
  workerPort.postMessage(out);
}

function drainVad(): void {
  if (!vad) {
    return;
  }
  while (!vad.isEmpty()) {
    const segment: SpeechSegment = vad.front();
    try {
      decodeSegment(segment);
    } catch (e) {
      log('seg_decode_error', `${e}`);
    } finally {
      vad.pop();
    }
  }
}

function feed(samples: Float32Array): void {
  if (!vad) {
    return;
  }
  // 只把本次新到的样本写进历史；pending 是上次剩下的，早已入过历史，重复写会让
  // historyWrite 越跑越快、与 VAD 的绝对起点错位，前导就永远取不到。
  appendHistory(samples);
  let buf: Float32Array;
  if (pending.length > 0) {
    buf = new Float32Array(pending.length + samples.length);
    buf.set(pending, 0);
    buf.set(samples, pending.length);
  } else {
    buf = samples;
  }
  let offset: number = 0;
  while (offset + windowSize <= buf.length) {
    const rawFrame: Float32Array = buf.subarray(offset, offset + windowSize);
    // 原版 CaptureTuning.RMS_GATE：极低电平帧按静音送 VAD，避免路噪/空调被切成“人声”。
    const rawRms: number = frameRms(rawFrame);
    let frame: Float32Array;
    if (rawRms < RMS_GATE) {
      frame = new Float32Array(windowSize);
    } else {
      // #257 慢速 AGC：包络追踪上限钳在目标电平，瞬时起、约 8s 释放；只放大不衰减，
      // 门限仍按麦克风原始电平判定；只改送 VAD 的副本，不碰麦克风原始 PCM。
      const capped: number = rawRms > VAD_AGC_TARGET ? VAD_AGC_TARGET : rawRms;
      if (capped > agcLevel) {
        agcLevel = capped;
      } else {
        agcLevel = agcLevel * VAD_AGC_RELEASE;
      }
      if (agcLevel < 1e-6) {
        agcLevel = 1e-6;
      }
      let g: number = VAD_AGC_TARGET / agcLevel;
      if (g < 1) {
        g = 1;
      }
      if (g > VAD_AGC_MAX_GAIN) {
        g = VAD_AGC_MAX_GAIN;
      }
      vadGain = g;
      if (g <= 1.001) {
        frame = rawFrame;
      } else {
        const boosted: Float32Array = new Float32Array(windowSize);
        for (let i = 0; i < windowSize; i++) {
          const v: number = rawFrame[i] * g;
          boosted[i] = v > 0.97 ? 0.97 : (v < -0.97 ? -0.97 : v);
        }
        frame = boosted;
      }
      agcLogFrames += 1;
      if (agcLogFrames >= 312) {
        agcLogFrames = 0;
        log('vad_agc', `gain=${vadGain.toFixed(2)}:lvl=${agcLevel.toFixed(4)}:raw=${rawRms.toFixed(4)}`);
      }
    }
    vad.acceptWaveform(frame);
    const det: boolean = vad.isDetected();
    if (det !== lastDet) {
      lastDet = det;
      log('vad_det', det ? 1 : 0);
      // 首页声波只在 VAD 确认有人声段时取真实电平；路噪/静音不驱动动画。
      workerPort.postMessage({ msgType: 'vadstate', active: det });
    }
    offset += windowSize;
    drainVad();
  }
  if (offset < buf.length) {
    pending = buf.slice(offset, buf.length);
  } else {
    pending = new Float32Array(0);
  }
}

function onInit(msg: InitMsg): void {
  let errText: string = '';
  let loadMs: number = 0;
  let modelFile: string = '';
  let provider: string = '';
  try {
    const t0: number = Date.now();
    historyWrite = 0;
    history = new Float32Array(HISTORY_CAP);
    lastDet = false;
    agcLevel = 0;
    vadGain = 1;
    agcLogFrames = 0;
    vad = buildVad(msg.context);
    windowSize = vad.config.sileroVad.windowSize;
    vadOnlyMode = msg.vadOnly;
    if (vadOnlyMode) {
      modelFile = 'vad-only';
      provider = 'n/a';
      log('worker_vad_only', 1);
    } else {
      const cfg: OfflineModelConfig = tierModelConfig(msg.tier);
      modelFile = tierModelPath(cfg, msg.tier);
      provider = msg.arenaOff ? 'cpu:ort.config' : 'cpu';
      recognizer = buildRecognizer(msg.context, msg.tier, msg.numThreads, msg.arenaOff);
    }
    loadMs = Date.now() - t0;
    log('worker_init_total_ms', loadMs);
    log('vad_window_size', windowSize);
    log('worker_pid', process.pid);
  } catch (e) {
    errText = `${e}`;
    log('worker_init_error', errText);
  }
  const out: ReadyMsg = {
    msgType: 'ready',
    ok: errText === '' && vad !== undefined && (vadOnlyMode || recognizer !== undefined),
    tier: msg.tier,
    loadMs: loadMs,
    modelFile: modelFile,
    provider: provider,
    windowSize: windowSize,
    err: errText,
  };
  workerPort.postMessage(out);
}

workerPort.onmessage = (e: MessageEvents) => {
  const type: string = (e.data as Record<string, string>).msgType;
  try {
    if (type === 'init') {
      onInit(e.data as InitMsg);
    } else if (type === 'audio') {
      const msg = e.data as AudioMsg;
      feed(msg.samples);
    } else if (type === 'stop') {
      if (vad) {
        vad.flush();
        drainVad();
      }
      pending = new Float32Array(0);
      historyWrite = 0;
      history = new Float32Array(HISTORY_CAP);
      if (lastDet) {
        workerPort.postMessage({ msgType: 'vadstate', active: false });
      }
      lastDet = false;
      const out: StoppedMsg = {
        msgType: 'stopped',
        segments: segIndex,
        audioSec: audioSec,
        decodeMs: decodeMsTotal,
      };
      workerPort.postMessage(out);
    } else if (type === 'shutdown') {
      recognizer = undefined;
      vad = undefined;
      workerPort.close();
    }
  } catch (err) {
    const out: ErrorMsg = {
      msgType: 'error',
      where: type,
      message: `${err}`,
    };
    workerPort.postMessage(out);
  }
};

workerPort.onerror = (err: ErrorEvent) => {
  const out: ErrorMsg = { msgType: 'error', where: 'worker', message: err.message };
  workerPort.postMessage(out);
};
