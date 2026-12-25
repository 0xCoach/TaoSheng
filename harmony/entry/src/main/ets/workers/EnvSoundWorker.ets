/**
 * 环境声音识别 worker（对齐原版 EnvSoundAnalysis / EnvSoundGaps / EnvSoundModel）：
 *  - prepare：把随包 env-tagging 模型注入沙箱，校验大小与 SHA-256，写会话配置；
 *  - analyze：读 WAV → 整段 AudioTagging（>30s 头/中/尾 10s 窗逐标签取最大）→
 *    仅当最严格设置下判定非 Keep 时核对本人声纹 → VAD 取说话间隙 → 间隙推理；
 *  - 全程本地，不上传；间隙失败不猜标签、不改变原判断。
 *
 * 协议（主线程 → worker）：prepare / analyze / noop
 * 协议（worker → 主线程）：prepare-progress / prepare-done / analyze-done
 */
import { ErrorEvent, MessageEvents, ThreadWorkerGlobalScope, worker } from '@kit.ArkTS';
import {
  readWaveFromBinary,
} from 'sherpa_onnx';
import { VadNative, VadSegmentView } from '../core/VadNative';
import {
  audioTaggingAcceptWaveform,
  audioTaggingCompute,
  audioTaggingCreateOfflineStream,
  audioTaggingDestroyOfflineStream,
  audioTaggingDestroyTagger,
  createAudioTagging,
  speakerEmbedInit,
  speakerEmbedSamples,
} from 'libtaoaac.so';
import { Voiceprint } from '../core/Voiceprint';
import { Context } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { cryptoFramework } from '@kit.CryptoArchitectureKit';
import {
  ENV_MEDIA_KEEP, ENV_RATE, ENV_VERDICT_KEEP, EnvDecision, EnvGapResult, EnvSoundRules,
  EnvSoundSettings, EnvWindow,
} from '../core/EnvSoundRules';

const workerPort: ThreadWorkerGlobalScope = worker.workerPort;
const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

const MODEL_FILE: string = 'model.int8.onnx';
const LABELS_FILE: string = 'class_labels_indices.csv';
const SESSION_FILE: string = 'session.conf';
const MODEL_SIZE: number = 27038066;
const LABELS_SIZE: number = 14675;
const MODEL_SHA: string = '69304b8a1b96bbe6b7d16c24079f0732c65faf3568a14cb82a8238c709afe76c';
const LABELS_SHA: string = 'cdd1049833c4b86127c2773ac0d14a2754b6a6d0d1798002ed5c66e699708429';

const ME_SURE: number = 0.65;

interface TagEvent {
  name: string;
  prob: number;
}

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

interface Wave {
  samples: Float32Array;
  sampleRate: number;
}

interface PrepareMsg {
  msgType: string;
  context: Context;
  modelDir: string;
}

interface AnalyzeMsg {
  msgType: string;
  id: string;
  context: Context;
  path: string;
  modelDir: string;
  meRef: number[];
}

interface Evidence {
  whole: Record<string, number>;
  gaps: Record<string, number>;
  availableGapSamples: number;
  usedGapSamples: number;
  gapFailed: boolean;
}

let tagger: object | undefined = undefined;
let taggerDir: string = '';
let embedderReady: boolean = false;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function ensureDir(path: string): void {
  if (!fileIo.accessSync(path)) {
    fileIo.mkdirSync(path, true);
  }
}

function bytesToHex(data: Uint8Array): string {
  let s: string = '';
  for (let i = 0; i < data.length; i++) {
    const h: string = data[i].toString(16);
    s += h.length === 1 ? `0${h}` : h;
  }
  return s;
}

function sha256OfBytes(data: Uint8Array): string {
  const md = cryptoFramework.createMd('SHA256');
  // 1MB 分块，避免复制整份 27MB 再进摘要。
  const chunk: number = 1024 * 1024;
  let off: number = 0;
  while (off < data.length) {
    const end: number = Math.min(data.length, off + chunk);
    const part: Uint8Array = data.subarray(off, end);
    md.updateSync({ data: part });
    off = end;
  }
  const out: cryptoFramework.DataBlob = md.digestSync();
  return bytesToHex(new Uint8Array(out.data));
}

function writeBytes(path: string, data: Uint8Array): void {
  let fp: fileIo.File | undefined = undefined;
  try {
    fp = fileIo.openSync(path, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    const ab: ArrayBuffer = new ArrayBuffer(data.length);
    new Uint8Array(ab).set(data);
    fileIo.writeSync(fp.fd, ab);
    fileIo.fsyncSync(fp.fd);
    fileIo.closeSync(fp);
  } catch (e) {
    try {
      if (fp !== undefined) {
        fileIo.closeSync(fp);
      }
    } catch (e2) {
    }
    throw new Error(`写模型失败:${e}`);
  }
}

function writeSmallText(path: string, text: string): void {
  const f = fileIo.openSync(path, fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  try {
    fileIo.writeSync(f.fd, text);
    fileIo.fsyncSync(f.fd);
  } finally {
    fileIo.closeSync(f);
  }
}

function progress(p: number): void {
  workerPort.postMessage({ msgType: 'prepare-progress', progress: p });
}

async function onPrepare(msg: PrepareMsg): Promise<void> {
  try {
    const dir: string = msg.modelDir;
    ensureDir(dir);
    const mp: string = `${dir}/${MODEL_FILE}`;
    const lp: string = `${dir}/${LABELS_FILE}`;
    const cp: string = `${dir}/${SESSION_FILE}`;

    progress(0.02);
    const modelData: Uint8Array = await msg.context.resourceManager.getRawFileContent(`env-tagging/${MODEL_FILE}`);
    progress(0.35);
    if (modelData.length !== MODEL_SIZE) {
      throw new Error(`模型大小不符:${modelData.length}`);
    }
    let needModel: boolean = true;
    try {
      if (fileIo.accessSync(mp) && fileIo.statSync(mp).size === MODEL_SIZE) {
        needModel = false;
      }
    } catch (e) {
      needModel = true;
    }
    if (needModel) {
      writeBytes(mp, modelData);
    }
    progress(0.62);
    const modelSha: string = sha256OfBytes(modelData);
    log('env_model_sha_check', `${needModel ? 'write' : 'reuse'}:${modelSha === MODEL_SHA ? 'ok' : 'bad'}`);
    if (modelSha !== MODEL_SHA) {
      try {
        if (fileIo.accessSync(mp)) {
          fileIo.unlinkSync(mp);
        }
      } catch (e) {
      }
      throw new Error('模型校验失败');
    }

    progress(0.7);
    const labelsData: Uint8Array = await msg.context.resourceManager.getRawFileContent(`env-tagging/${LABELS_FILE}`);
    if (labelsData.length !== LABELS_SIZE) {
      throw new Error(`标签大小不符:${labelsData.length}`);
    }
    let needLabels: boolean = true;
    try {
      if (fileIo.accessSync(lp) && fileIo.statSync(lp).size === LABELS_SIZE) {
        needLabels = false;
      }
    } catch (e) {
      needLabels = true;
    }
    if (needLabels) {
      writeBytes(lp, labelsData);
    }
    progress(0.86);
    const labelsSha: string = sha256OfBytes(labelsData);
    log('env_labels_sha_check', `${needLabels ? 'write' : 'reuse'}:${labelsSha === LABELS_SHA ? 'ok' : 'bad'}`);
    if (labelsSha !== LABELS_SHA) {
      try {
        if (fileIo.accessSync(lp)) {
          fileIo.unlinkSync(lp);
        }
      } catch (e) {
      }
      throw new Error('标签校验失败');
    }
    // 对齐原版会话配置：关闭内存池复用，推理后尽快归还内存。
    writeSmallText(cp, 'EnableMemPattern=0\n');
    taggerDir = '';
    progress(1);
    log('env_prepare_done', `ok:model=${MODEL_SIZE}:labels=${LABELS_SIZE}`);
    workerPort.postMessage({ msgType: 'prepare-done', ok: true, err: '' });
  } catch (e) {
    const err: string = `${e}`;
    log('env_prepare_error', err);
    workerPort.postMessage({ msgType: 'prepare-done', ok: false, err: err });
  }
}

function ensureTagger(modelDir: string): boolean {
  if (tagger !== undefined && taggerDir === modelDir) {
    return true;
  }
  try {
    if (tagger !== undefined) {
      try {
        audioTaggingDestroyTagger(tagger);
      } catch (e0) {
        log('env_tagger_free_error', `${e0}`);
      }
      tagger = undefined;
    }
    const mp: string = `${modelDir}/${MODEL_FILE}`;
    const lp: string = `${modelDir}/${LABELS_FILE}`;
    const zm: ZipModel = { model: mp };
    const cm: CedModel = { model: '' };
    // SleepDetectWorker 实测 provider 仅支持 cpu 字样；会话 conf 文件不直接传路径。
    const mc: TagModelConfig = { zipformer: zm, ced: cm, numThreads: 2, debug: false, provider: 'cpu' };
    const cfg: TagConfig = { model: mc, labels: lp, topK: 527 };
    const t0: number = Date.now();
    tagger = createAudioTagging(cfg);
    taggerDir = modelDir;
    log('env_tagger_ready', `${Date.now() - t0}ms`);
    return true;
  } catch (e) {
    log('env_tagger_error', `${e}`);
    tagger = undefined;
    return false;
  }
}

function inferOnce(samples: Float32Array): Record<string, number> {
  const out: Record<string, number> = {};
  if (tagger === undefined) {
    return out;
  }
  let stream: object | undefined = undefined;
  try {
    stream = audioTaggingCreateOfflineStream(tagger);
    audioTaggingAcceptWaveform(stream, { samples: samples, sampleRate: ENV_RATE });
    const arr: TagEvent[] = audioTaggingCompute(tagger, stream, 527) as TagEvent[];
    if (arr === undefined || arr === null) {
      return out;
    }
    for (let i = 0; i < arr.length; i++) {
      const name: string = arr[i].name;
      const prob: number = arr[i].prob;
      if (typeof name !== 'string' || typeof prob !== 'number' || !isFinite(prob) || prob < 0 || prob > 1) {
        // 非法输出不写入：完整性校验会让 decide 拒绝据此过滤（原版 EnvSoundRules 的 valid 门槛）。
        continue;
      }
      out[name] = prob;
    }
    return out;
  } finally {
    if (stream !== undefined) {
      try {
        audioTaggingDestroyOfflineStream(stream);
      } catch (e2) {
        log('env_stream_free_error', `${e2}`);
      }
    }
  }
}

/** 对齐原版 infer(pcm)：≤30s 一窗，更长头/中/尾三段 10s 窗逐标签取最大概率。 */
function inferPcm(samples: Float32Array): Record<string, number> {
  const out: Record<string, number> = {};
  if (samples.length === 0 || tagger === undefined) {
    return out;
  }
  const ws: EnvWindow[] = EnvSoundRules.windows(samples.length);
  for (let w = 0; w < ws.length; w++) {
    const win: EnvWindow = ws[w];
    if (win.start < 0 || win.end > samples.length || win.end <= win.start) {
      continue;
    }
    const part: Float32Array = samples.subarray(win.start, win.end);
    const sc: Record<string, number> = inferOnce(part);
    const keys: string[] = Object.keys(sc);
    for (let i = 0; i < keys.length; i++) {
      const k: string = keys[i];
      const v: number = sc[k];
      if (out[k] === undefined || v > out[k]) {
        out[k] = v;
      }
    }
  }
  return out;
}

function readFileBytes(path: string): Uint8Array {
  const fp: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  try {
    const st = fileIo.statSync(fp.fd);
    const ab: ArrayBuffer = new ArrayBuffer(st.size);
    fileIo.readSync(fp.fd, ab);
    return new Uint8Array(ab);
  } finally {
    fileIo.closeSync(fp);
  }
}

function ensureEmbedder(ctx: Context): boolean {
  if (embedderReady) {
    return true;
  }
  try {
    const t0: number = Date.now();
    // #253：改用 libtaoaac 的 C API 封装（每次嵌入显式销毁 OnlineStream），
    // 修复上游 SpeakerEmbeddingExtractor.createStream() 无释放接口导致的 native heap 泄漏。
    const modelPath: string = Voiceprint.ensureModel(ctx);
    const dim: number = speakerEmbedInit(modelPath);
    if (dim <= 0) {
      log('env_embedder_error', 'init_failed');
      return false;
    }
    embedderReady = true;
    log('env_embedder_ready', `${Date.now() - t0}ms`);
    return true;
  } catch (e) {
    log('env_embedder_error', `${e}`);
    embedderReady = false;
    return false;
  }
}

function cosine(a: Float32Array, b: number[]): number {
  const dim: number = Math.min(a.length, b.length);
  if (dim <= 0) {
    return 0;
  }
  let dot: number = 0;
  let na: number = 0;
  let nb: number = 0;
  for (let i = 0; i < dim; i++) {
    dot += a[i] * b[i];
    na += a[i] * a[i];
    nb += b[i] * b[i];
  }
  if (na <= 1e-9 || nb <= 1e-9) {
    return 0;
  }
  return dot / Math.sqrt(na * nb);
}

/** 去静音：20ms 帧 RMS < 0.002 的帧剔除（对齐原版 LocalVoiceprintRepository.trimSilence）。 */
function trimSilence(pcm: Float32Array): Float32Array {
  const frame: number = ENV_RATE / 50; // 320
  const frames: Float32Array[] = [];
  let total: number = 0;
  for (let off = 0; off < pcm.length; off += frame) {
    const end: number = Math.min(pcm.length, off + frame);
    let e: number = 0;
    for (let i = off; i < end; i++) {
      e += pcm[i] * pcm[i];
    }
    const rms: number = Math.sqrt(e / Math.max(1, end - off));
    if (rms >= 0.002) {
      frames.push(pcm.slice(off, end));
      total += end - off;
    }
  }
  const out: Float32Array = new Float32Array(total);
  let at: number = 0;
  for (let i = 0; i < frames.length; i++) {
    out.set(frames[i], at);
    at += frames[i].length;
  }
  return out;
}

/** 分 10s 块、5s 步长，任一窗与「我」质心余弦 ≥0.65 即认定疑似本人声音。 */
function recognizesMe(pcm: Float32Array, meRef: number[], ctx: Context): boolean {
  if (meRef.length === 0) {
    return false;
  }
  if (!ensureEmbedder(ctx)) {
    return false;
  }
  const block: number = ENV_RATE * 10;
  const step: number = ENV_RATE * 5;
  let any: boolean = false;
  if (pcm.length <= block) {
    const blocks: Float32Array[] = [pcm];
    for (let i = 0; i < blocks.length; i++) {
      const trimmed: Float32Array = trimSilence(blocks[i]);
      if (trimmed.length < ENV_RATE) {
        continue;
      }
      const v: Float32Array = embedOne(trimmed);
      if (v.length > 0 && cosine(v, meRef) >= ME_SURE) {
        any = true;
      }
    }
    return any;
  }
  for (let off = 0; off + ENV_RATE * 2 <= pcm.length; off += step) {
    const end: number = Math.min(pcm.length, off + block);
    const part: Float32Array = pcm.subarray(off, end);
    const trimmed: Float32Array = trimSilence(part);
    if (trimmed.length < ENV_RATE) {
      if (end >= pcm.length) {
        break;
      }
      continue;
    }
    const v: Float32Array = embedOne(trimmed);
    if (v.length > 0 && cosine(v, meRef) >= ME_SURE) {
      any = true;
      break;
    }
    if (end >= pcm.length) {
      break;
    }
  }
  return any;
}

function embedOne(samples: Float32Array): Float32Array {
  try {
    return speakerEmbedSamples(samples);
  } catch (e) {
    log('env_embed_error', `${e}`);
    return new Float32Array(0);
  }
}

function nonSpeechByVad(ctx: Context, samples: Float32Array): number[][] {
  // #253：每次环境分析都会新建 VAD，上游 new Vad 无 destroy，60s 环形缓冲约 3.84MB 会逐次泄漏；
  // 改用 libtaoaac 的显式封装，并在 finally 里 release。
  const vad: VadNative = new VadNative(ctx, 0.5, 0.25, 0.5, 512, 60);
  try {
    const windowSize: number = vad.windowSize;
    const speech: number[][] = [];
    let off: number = 0;
    while (off + windowSize <= samples.length) {
      const frame: Float32Array = samples.slice(off, off + windowSize);
      vad.acceptWaveform(frame);
      off += windowSize;
      while (!vad.isEmpty()) {
        const seg: VadSegmentView = vad.front();
        try {
          const a: number = Math.max(0, Math.round(seg.start));
          const b: number = Math.min(samples.length, a + seg.samples.length);
          if (b > a) {
            speech.push([a, b]);
          }
        } finally {
          vad.pop();
        }
      }
    }
    if (off < samples.length) {
      const tail: Float32Array = new Float32Array(windowSize);
      tail.set(samples.subarray(off, samples.length), 0);
      vad.acceptWaveform(tail);
    }
    try {
      vad.flush();
    } catch (e) {
      log('env_vad_flush_error', `${e}`);
    }
    while (!vad.isEmpty()) {
      const seg: VadSegmentView = vad.front();
      try {
        const a: number = Math.max(0, Math.round(seg.start));
        const b: number = Math.min(samples.length, a + seg.samples.length);
        if (b > a) {
          speech.push([a, b]);
        }
      } finally {
        vad.pop();
      }
    }
    // 排序、合并重叠
    speech.sort((x: number[], y: number[]) => x[0] - y[0]);
    const merged: number[][] = [];
    for (let i = 0; i < speech.length; i++) {
      const r: number[] = speech[i];
      if (merged.length > 0 && r[0] <= merged[merged.length - 1][1]) {
        merged[merged.length - 1][1] = Math.max(merged[merged.length - 1][1], r[1]);
      } else {
        merged.push([r[0], r[1]]);
      }
    }
    return EnvSoundRules.nonSpeechRanges(samples.length, merged);
  } finally {
    vad.release();
  }
}

function emptyEvidence(): Evidence {
  return {
    whole: {}, gaps: {}, availableGapSamples: 0, usedGapSamples: 0, gapFailed: true,
  };
}

function onAnalyze(msg: AnalyzeMsg): void {
  const t0: number = Date.now();
  let decodeMs: number = 0;
  let wholeMs: number = 0;
  let meMs: number = 0;
  let gapExtractMs: number = 0;
  let gapInferMs: number = 0;
  try {
    const bytes: Uint8Array = readFileBytes(msg.path);
    const wave: Wave = readWaveFromBinary(bytes);
    decodeMs = Date.now() - t0;
    if (wave === undefined || wave.samples === undefined || wave.samples.length === 0) {
      throw new Error('空音频');
    }
    if (wave.sampleRate !== ENV_RATE) {
      throw new Error(`采样率不符:${wave.sampleRate}`);
    }
    if (!ensureTagger(msg.modelDir)) {
      throw new Error('模型未就绪');
    }
    const pcm: Float32Array = wave.samples;
    const tWhole: number = Date.now();
    const whole: Record<string, number> = inferPcm(pcm);
    wholeMs = Date.now() - tWhole;

    // 最严格保护设置：即使当前只标记也保护疑似环境/影视里的本人声音。
    const protect: EnvSoundSettings = {
      enabled: true,
      enabledAt: 0,
      media: ENV_MEDIA_KEEP,
      tags: true,
      specialSounds: true,
      showInSummaries: true,
    };
    const pre: EnvDecision = EnvSoundRules.decide(whole, protect, false, {} as Record<string, number>);
    let me: boolean = false;
    if (pre.verdict !== ENV_VERDICT_KEEP) {
      const tMe: number = Date.now();
      try {
        me = recognizesMe(pcm, msg.meRef, msg.context);
      } catch (e) {
        log('env_me_error', `${e}`);
        me = false;
      }
      meMs = Date.now() - tMe;
    }

    let gapScores: Record<string, number> = {};
    let available: number = 0;
    let used: number = 0;
    let gapFailed: boolean = false;
    try {
      const tGap: number = Date.now();
      const nonSpeech: number[][] = nonSpeechByVad(msg.context, pcm);
      const gaps: EnvGapResult = EnvSoundRules.extractGapPcm(pcm, nonSpeech);
      gapExtractMs = Date.now() - tGap;
      available = gaps.availableSamples;
      used = gaps.pcm.length;
      if (used >= 2 * ENV_RATE) {
        const tInfer: number = Date.now();
        gapScores = inferPcm(gaps.pcm);
        gapInferMs = Date.now() - tInfer;
      }
    } catch (e) {
      gapFailed = true;
      log('env_gap_error', `${e}`);
    }

    const totalMs: number = Date.now() - t0;
    log('env_analyze_steps', `decode=${decodeMs}:whole=${wholeMs}:me=${meMs}:gapExtract=${gapExtractMs}:` +
      `gapInfer=${gapInferMs}:avail=${available}:used=${used}:gapFail=${gapFailed ? 1 : 0}:meHit=${me ? 1 : 0}:` +
      `samples=${pcm.length}:total=${totalMs}`);
    workerPort.postMessage({
      msgType: 'analyze-done',
      id: msg.id,
      result: {
        ok: true,
        err: '',
        evidence: {
          whole: whole,
          gaps: gapScores,
          availableGapSamples: available,
          usedGapSamples: used,
          gapFailed: gapFailed,
        } as Evidence,
        me: me,
        ms: totalMs,
        decodeMs: decodeMs,
        wholeMs: wholeMs,
        meMs: meMs,
        gapMs: gapExtractMs,
        gapInferMs: gapInferMs,
      },
    });
  } catch (e) {
    const err: string = `${e}`;
    log('env_analyze_error', `${msg.id}:${err}`);
    workerPort.postMessage({
      msgType: 'analyze-done',
      id: msg.id,
      result: {
        ok: false,
        err: err,
        evidence: emptyEvidence(),
        me: false,
        ms: Date.now() - t0,
        decodeMs: decodeMs,
        wholeMs: wholeMs,
        meMs: meMs,
        gapMs: gapExtractMs,
        gapInferMs: gapInferMs,
      },
    });
  }
}

workerPort.onmessage = (e: MessageEvents) => {
  const msg: PrepareMsg = e.data as PrepareMsg;
  if (msg === undefined || msg === null || msg.msgType === undefined) {
    return;
  }
  if (msg.msgType === 'prepare') {
    onPrepare(msg as PrepareMsg).catch((err: Error) => {
      log('env_prepare_unhandled', err.message);
      workerPort.postMessage({ msgType: 'prepare-done', ok: false, err: err.message });
    });
  } else if (msg.msgType === 'analyze') {
    onAnalyze(msg as AnalyzeMsg);
  }
};

workerPort.onerror = (err: ErrorEvent) => {
  log('env_worker_uncaught', `${err.message}`);
};
