/**
 * 本机声纹：campplus 嵌入 + SpeakerEmbeddingManager 闭集检索（我/老婆）。
 * 模型：rawfile/campplus.onnx（28MB），16k 单声道。
 * 样本：files/voiceprint/speakers.json（每人多条 192 维向量）。
 */
import {
  SpeakerEmbeddingManager,
} from 'sherpa_onnx';
import { speakerEmbedInit, speakerEmbedSamples } from 'libtaoaac.so';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { PlaybackStore } from './PlaybackStore';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const SAMPLE_RATE: number = 16000;
/**
 * 声纹判人门槛（2026-12-11 用真机 53 条模板做留一法标定，脚本 tools/vp_eval3.py）：
 * 本人 top3-均值 分位数 p10=0.592 / p50=0.726；他人 top3-均值 最大 0.540。
 * 之前凭感觉收到 0.68，等于把 36% 的自己人判成 unknown（真机表现就是“完全不认人”）。
 * 0.56 落在这条空档里：本人通过率 94%，他人在本批数据上 0 误收。
 */
const TH_ACCEPT: number = 0.56;
const TH_WINDOW: number = 0.54;
const MARGIN_ACCEPT: number = 0.10;
/** 每人模板上限：标注越多越准，但要把 speakers.json 控制在几百 KB 内。 */
const MAX_TEMPLATES: number = 120;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 人物元数据：id=0 固定为「我」，其余自增。向量/时长仍存平行数组判人热路径，这里只挂身份与管理信息。 */
export interface PersonMeta {
  id: number;
  name: string;
  createdAt: number;
}

interface SpeakerFile {
  names: string[];
  vectors: number[][][];
  /** 每人的真实样本时长（秒），原版要求 ≥30s 才自动认人。旧文件没有该字段时按模板数估算。 */
  seconds?: number[];
  people?: PersonMeta[];
}

export interface VpBest {
  name: string;
  score: number;
  second: string;
  secondScore: number;
}

export interface PersonView {
  id: number;
  name: string;
  samples: number;
  seconds: number;
  ready: boolean;
  me: boolean;
}

export interface PersonOpResult {
  ok: boolean;
  err: string;
}

export class Voiceprint {
  static manager: SpeakerEmbeddingManager | undefined = undefined;
  static dim: number = 0;
  static names: string[] = [];
  static vectors: Float32Array[][] = [];
  static seconds: number[] = [];
  static people: PersonMeta[] = [];
  static ready: boolean = false;
  static threshold: number = 0.5;
  /** 「我」的固定 id；原版里 id=0 永远是本人，不可改名、不可删除。 */
  static readonly ME_ID: number = 0;

  static load(ctx: common.Context): boolean {
    if (Voiceprint.ready) {
      return true;
    }
    try {
      const t0: number = Date.now();
      // #253：上游 SpeakerEmbeddingExtractor.createStream() 无释放接口，每次 embed 泄漏一个
      // 原生 OnlineStream（数 MB），长时间运行被系统判 ResourceLeak:Pss Kill。改走 libtaoaac
      // 的 C API 封装：全局单 extractor + 每个 stream/embedding 用后立即销毁。
      const modelPath: string = Voiceprint.ensureModel(ctx);
      const dim: number = speakerEmbedInit(modelPath);
      if (dim <= 0) {
        log('voiceprint_error', 'speaker_embed_init_failed');
        return false;
      }
      Voiceprint.dim = dim;
      Voiceprint.manager = new SpeakerEmbeddingManager(Voiceprint.dim);
      Voiceprint.loadSamples(ctx);
      Voiceprint.ready = true;
      log('voiceprint_ready', `${Voiceprint.dim}:${Voiceprint.names.length}:${Date.now() - t0}ms`);
      return true;
    } catch (e) {
      const err = e as BusinessError;
      log('voiceprint_error', `${err.code}:${err.message}`);
      return false;
    }
  }

  /** #253：campplus.onnx 从 rawfile 一次复制到 files/speaker-model（C API 要真实文件路径；备份已排除该缓存目录）。 */
  static ensureModel(ctx: common.Context): string {
    const dir: string = `${ctx.filesDir}/speaker-model`;
    const dst: string = `${dir}/campplus.onnx`;
    const want: number = 28281138;
    try {
      if (fileIo.accessSync(dst)) {
        const st: fileIo.Stat = fileIo.statSync(dst);
        if (st.size === want) {
          return dst;
        }
      }
    } catch (e) {
    }
    try {
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir);
      }
    } catch (e) {
    }
    const t0: number = Date.now();
    const bytes: Uint8Array = ctx.resourceManager.getRawFileContentSync('campplus.onnx');
    const tmp: string = `${dst}.part`;
    const f: fileIo.File = fileIo.openSync(tmp, fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC |
      fileIo.OpenMode.READ_WRITE);
    try {
      fileIo.writeSync(f.fd, bytes.buffer);
    } finally {
      fileIo.closeSync(f);
    }
    fileIo.renameSync(tmp, dst);
    log('voiceprint_model_copy', `${bytes.byteLength}:${Date.now() - t0}ms`);
    return dst;
  }

  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/voiceprint/speakers.json`;
  }

  private static loadSamples(ctx: common.Context): void {
    Voiceprint.names = [];
    Voiceprint.vectors = [];
    Voiceprint.seconds = [];
    Voiceprint.people = [];
    if (Voiceprint.manager) {
      // 新建 manager 已为空，无需清空
    }
    const p: string = Voiceprint.path(ctx);
    if (!fileIo.accessSync(p)) {
      return;
    }
    try {
      const f: fileIo.File = fileIo.openSync(p, fileIo.OpenMode.READ_ONLY);
      const st = fileIo.statSync(p);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const sf: SpeakerFile = JSON.parse(text) as SpeakerFile;
      const tmpNames: string[] = [];
      const tmpVectors: Float32Array[][] = [];
      const tmpSeconds: number[] = [];
      for (let i = 0; i < sf.names.length; i++) {
        const list: Float32Array[] = [];
        const rows: number[][] = sf.vectors[i];
        for (let j = 0; j < rows.length; j++) {
          list.push(new Float32Array(rows[j]));
        }
        tmpNames.push(sf.names[i]);
        tmpVectors.push(Voiceprint.pruneOutliers(sf.names[i], list));
        // 旧版本没有 seconds：按每条模板约 2s 估算，只用于显示与“样本够不够”的判断。
        const saved: number = sf.seconds !== undefined && i < sf.seconds.length ? Number(sf.seconds[i]) : 0;
        tmpSeconds.push(saved > 0 ? saved : Math.min(120, rows.length * 2));
      }
      for (let i = 0; i < tmpNames.length; i++) {
        Voiceprint.names.push(tmpNames[i]);
        Voiceprint.vectors.push(tmpVectors[i]);
        Voiceprint.seconds.push(tmpSeconds[i]);
      }
      Voiceprint.rebuildPeopleMeta(sf.people);
      // 先做跨人冲突剪枝，再灌进检索库：被污染成“更像另一个人”的模板留在库里，
      // 就会把那个人的声音持续吸过去（历史“老婆误判”就是这个链条）。
      Voiceprint.pruneCross();
      for (let i = 0; i < Voiceprint.names.length; i++) {
        if (Voiceprint.manager && Voiceprint.vectors[i].length > 0) {
          Voiceprint.manager.addMulti({ name: Voiceprint.names[i], v: Voiceprint.vectors[i] });
        }
      }
    } catch (e) {
      log('voiceprint_load_error', `${e}`);
    }
  }

  /**
   * 对齐现有 names 重建人物元数据：老文件没有 people 字段时，「我」固定 id=0，其余按顺序自增；
   * 有字段则以落盘为准，再补齐缺漏、去掉与 names 对不上的条目。
   */
  private static rebuildPeopleMeta(saved?: PersonMeta[]): void {
    const meta: PersonMeta[] = [];
    let nextId: number = Voiceprint.ME_ID + 1;
    for (let i = 0; i < Voiceprint.names.length; i++) {
      const nm: string = Voiceprint.names[i];
      let hit: PersonMeta | undefined = undefined;
      if (saved !== undefined) {
        hit = saved.find((x: PersonMeta) => x.name === nm);
      }
      if (nm === '我') {
        meta.push({ id: Voiceprint.ME_ID, name: nm, createdAt: hit !== undefined ? hit.createdAt : Date.now() });
      } else if (hit !== undefined) {
        meta.push({ id: hit.id, name: nm, createdAt: hit.createdAt });
      } else {
        meta.push({ id: nextId, name: nm, createdAt: Date.now() });
        nextId++;
      }
    }
    Voiceprint.people = meta;
  }

  /**
   * 同一个人的模板里如果混进了助手/别人/噪声，会在检索时“单条高分”把整段带偏。
   * 判据从“两两平均”改成“与本人质心的相似度”：质心由全部模板投票，正常模板远高于 0.35，
   * 混进来的外放/别人声音明显低于该值（真机 38 条里最低两两只有 0.029）。
   * 旧规则（两两均值<0.26 且 最高<0.45）在“一半模板是脏的”时完全失效。
   */
  private static pruneOutliers(name: string, list: Float32Array[]): Float32Array[] {
    if (list.length < 5) {
      return list;
    }
    const cen: Float32Array = Voiceprint.centroid(list);
    const keep: Float32Array[] = [];
    for (let i = 0; i < list.length; i++) {
      const s: number = Voiceprint.cosine(list[i], cen);
      if (s < 0.35) {
        log('voiceprint_prune', `${name}:${i}:${s.toFixed(2)}`);
        continue;
      }
      keep.push(list[i]);
    }
    if (keep.length < 3) {
      // 真样本太少时宁可全留，也不要把人删空。
      return list;
    }
    if (keep.length !== list.length) {
      log('voiceprint_pruned_count', `${name}:${list.length}->${keep.length}`);
    }
    return keep;
  }

  /** 一组（已归一化）向量的质心，再归一化。 */
  static centroid(list: Float32Array[]): Float32Array {
    if (list.length === 0) {
      return new Float32Array(0);
    }
    const dim: number = list[0].length;
    const acc: Float32Array = new Float32Array(dim);
    for (let j = 0; j < list.length; j++) {
      const v: Float32Array = list[j];
      const n: number = Math.min(dim, v.length);
      for (let i = 0; i < n; i++) {
        acc[i] += v[i];
      }
    }
    return Voiceprint.norm(acc);
  }

  /**
   * 跨人冲突剪枝：一条模板如果“在别人库里找到的相似度”比“在本人库里”还高，
   * 说明它本身就是错的（录进来的是别人/外放），必须丢掉。
   * 这是“老婆误判”的根：脏模板留在库里，会把下一个声音继续吸进去，越错越多。
   * 真机 53 条模板实测只丢掉老婆库里 2 条（0.394 vs 0.540、0.184 vs 0.524），
   * 我这边一条都没误删；丢掉后本人分 p10 由 0.562 升到 0.592。
   */
  private static pruneCross(): void {
    if (Voiceprint.names.length < 2) {
      return;
    }
    for (let i = 0; i < Voiceprint.names.length; i++) {
      const list: Float32Array[] = Voiceprint.vectors[i];
      if (list.length <= 3) {
        continue;
      }
      const keep: Float32Array[] = [];
      let dropped: number = 0;
      for (let k = 0; k < list.length; k++) {
        const own: number = Voiceprint.topKMean(list[k], list, k, 3);
        const oth: number = Voiceprint.bestOther(i, list[k]);
        if (oth > own) {
          dropped++;
          continue;
        }
        keep.push(list[k]);
      }
      if (dropped > 0 && keep.length >= 3) {
        Voiceprint.vectors[i] = keep;
        log('voiceprint_cross_prune', `${Voiceprint.names[i]}:${list.length}->${keep.length}`);
      }
    }
  }

  /** 与同一个人其余模板的 top-k 均值（skip 用于留一法）。 */
  private static topKMean(v: Float32Array, list: Float32Array[], skip: number, k: number): number {
    const sims: number[] = [];
    for (let j = 0; j < list.length; j++) {
      if (j === skip) {
        continue;
      }
      sims.push(Voiceprint.cosine(v, list[j]));
    }
    if (sims.length === 0) {
      return 0;
    }
    sims.sort((a: number, b: number) => b - a);
    const kk: number = Math.min(k, sims.length);
    let sum: number = 0;
    for (let j = 0; j < kk; j++) {
      sum += sims[j];
    }
    return sum / kk;
  }

  /** 与其它所有说话人库的最高 top-k 均值。 */
  private static bestOther(me: number, v: Float32Array): number {
    let best: number = 0;
    for (let i = 0; i < Voiceprint.names.length; i++) {
      if (i === me) {
        continue;
      }
      const s: number = Voiceprint.topKMean(v, Voiceprint.vectors[i], -1, 3);
      if (s > best) {
        best = s;
      }
    }
    return best;
  }

  static embed(samples: Float32Array): Float32Array {
    if (!Voiceprint.ready || samples.length === 0) {
      return new Float32Array(0);
    }
    // #253：由 libtaoaac 显式销毁 OnlineStream，避免每次嵌入泄漏原生内存。
    return speakerEmbedSamples(samples);
  }

  /**
   * 2026-12-12 声纹返工的根（第一性原理）：
   * 入库时用「3s 窗」提嵌入，判人时却把 20~25s 整段丢给 Cam++ 提一次。
   * Cam++ 是短时说话人模型，20s 混音会把它平均成一个谁也不像的向量——
   * 这就是“安静段 0.62，饭桌/车里一律 0.34”的来源，跟阈值无关。
   * 从此全链路只有一种嵌入单位：去静音后的 3s 语音窗，逐窗归一化。
   * 入库、分组建档、逐句判人全部走 unitVectors，分布不再错配。
   */
  static unitVectors(samples: Float32Array, maxWin: number = 6): Float32Array[] {
    const out: Float32Array[] = [];
    const trimmed: Float32Array = Voiceprint.trimSilence(samples);
    // 语音不足 1s：Cam++ 抖动大于信息量，一律不提（宁可 unknown，也不乱认人）。
    if (trimmed.length < SAMPLE_RATE) {
      return out;
    }
    const win: number = SAMPLE_RATE * 3;
    const step: number = Math.floor(SAMPLE_RATE * 1.5);
    if (trimmed.length <= win) {
      const v: Float32Array = Voiceprint.embed(trimmed);
      if (v.length > 0) {
        out.push(Voiceprint.norm(v));
      }
      return out;
    }
    let start: number = 0;
    while (start + win <= trimmed.length && out.length < maxWin) {
      const part: Float32Array = Voiceprint.trimSilence(trimmed.slice(start, start + win));
      if (part.length >= SAMPLE_RATE * 0.6) {
        const v: Float32Array = Voiceprint.embed(part);
        if (v.length > 0) {
          out.push(Voiceprint.norm(v));
        }
      }
      start += step;
    }
    return out;
  }

  /** 一条音频的说话人向量 = 各 3s 窗向量的归一化均值。语音不足 1s 返回空。 */
  static embedUnit(samples: Float32Array): Float32Array {
    const list: Float32Array[] = Voiceprint.unitVectors(samples, 6);
    return Voiceprint.centroid(list);
  }

  /** 把一组时间区间（同一说话人的多句）合成一条音频再提向量。 */
  static embedRanges(pcm: Float32Array, ranges: number[][]): Float32Array {
    if (ranges.length === 0) {
      return new Float32Array(0);
    }
    return Voiceprint.embedUnit(Voiceprint.groupAudio(pcm, ranges));
  }

  /** L2 归一化（campplus 输出近似单位长度，拼窗平均后必须再归一才能比余弦）。 */
  static norm(v: Float32Array): Float32Array {
    let s: number = 0;
    for (let i = 0; i < v.length; i++) {
      s += v[i] * v[i];
    }
    const out: Float32Array = new Float32Array(v.length);
    if (s <= 0) {
      return out;
    }
    const r: number = Math.sqrt(s);
    for (let i = 0; i < v.length; i++) {
      out[i] = v[i] / r;
    }
    return out;
  }

  static sim(a: Float32Array, b: Float32Array): number {
    return Voiceprint.cosine(a, b);
  }

  /** 原版门槛：至少 3 条有效模板、累计真实语音 ≥30 秒，才允许自动认人。 */
  static isReady(name: string): boolean {
    const i: number = Voiceprint.names.indexOf(name);
    if (i < 0) {
      return false;
    }
    return Voiceprint.vectors[i].length >= 3 && Voiceprint.seconds[i] >= 30;
  }

  static readyNames(): string[] {
    const out: string[] = [];
    for (let i = 0; i < Voiceprint.names.length; i++) {
      if (Voiceprint.vectors[i].length >= 3 && Voiceprint.seconds[i] >= 30) {
        out.push(Voiceprint.names[i]);
      }
    }
    return out;
  }

  static identify(samples: Float32Array): VpBest {
    if (!Voiceprint.ready || !Voiceprint.manager) {
      return { name: '', score: 0, second: '', secondScore: 0 };
    }
    const durSec: number = samples.length / SAMPLE_RATE;
    // 1s 以下嵌入抖动很大：助手短应答（“我在/在呢/有事叫我”）几乎都落在这里，
    // 宁可先不判人，也不要把外放/别人硬塞给老婆。
    if (durSec < 1.0) {
      log('voiceprint_too_short', durSec.toFixed(2));
      return { name: '', score: 0, second: '', secondScore: 0 };
    }
    if (Voiceprint.readyNames().length === 0) {
      log('voiceprint_not_ready', Voiceprint.names.length);
      return { name: '', score: 0, second: '', secondScore: 0 };
    }
    // 门槛见文件头的留一法标定：分数分布才是依据，不靠手调。
    const th: number = TH_ACCEPT;
    const minMargin: number = MARGIN_ACCEPT;
    try {
      const r: VpBest = Voiceprint.bestMatch(samples, true);
      const margin: number = r.score - r.secondScore;
      const accept: boolean = r.name !== '' && r.score >= th && margin >= minMargin;
      log('voiceprint_search',
        `${accept ? r.name : 'unknown'}:${r.score.toFixed(3)}:m${margin.toFixed(3)}:th${th.toFixed(2)}:${durSec.toFixed(2)}s`);
      return accept ? r : { name: '', score: r.score, second: r.second, secondScore: r.secondScore };
    } catch (e) {
      log('voiceprint_search_error', `${e}`);
      return { name: '', score: 0, second: '', secondScore: 0 };
    }
  }

  /**
   * 把同一人的多句音频按时间取出、合并相邻区间、逐段去静音后拼成一条，
   * 再提声纹。原版涛声同款：同一 speakerTag 的句子合成一组，不把句间静音混进来。
   */
  static groupAudio(pcm: Float32Array, ranges: number[][]): Float32Array {
    if (ranges.length === 0) {
      return new Float32Array(0);
    }
    const sorted: number[][] = ranges.slice();
    sorted.sort((x: number[], y: number[]) => x[0] - y[0]);
    const merged: number[][] = [];
    for (let i = 0; i < sorted.length; i++) {
      const a: number = Math.max(0, Math.round(sorted[i][0]));
      const b: number = Math.min(pcm.length, Math.round(sorted[i][1]));
      if (b <= a) {
        continue;
      }
      const last: number[] | undefined = merged.length > 0 ? merged[merged.length - 1] : undefined;
      if (last !== undefined && a <= last[1]) {
        last[1] = Math.max(last[1], b);
      } else {
        merged.push([a, b]);
      }
    }
    const parts: Float32Array[] = [];
    let total: number = 0;
    for (let i = 0; i < merged.length; i++) {
      const part: Float32Array = Voiceprint.trimSilence(
        pcm.slice(merged[i][0], merged[i][1]));
      if (part.length > 0) {
        parts.push(part);
        total += part.length;
      }
    }
    if (parts.length === 0) {
      return new Float32Array(0);
    }
    if (parts.length === 1) {
      return parts[0];
    }
    const out: Float32Array = new Float32Array(total);
    let off: number = 0;
    for (let i = 0; i < parts.length; i++) {
      out.set(parts[i], off);
      off += parts[i].length;
    }
    return out;
  }

  /** 20ms 帧、RMS 0.002 以下视为静音（只用于声纹取样，不改 VAD/转写）。 */
  private static trimSilence(samples: Float32Array): Float32Array {
    const frame: number = 320;
    const out: Float32Array = new Float32Array(samples.length);
    let size: number = 0;
    for (let start = 0; start < samples.length; start += frame) {
      const end: number = Math.min(start + frame, samples.length);
      let energy: number = 0;
      for (let i = start; i < end; i++) {
        energy += samples[i] * samples[i];
      }
      const rms: number = Math.sqrt(energy / (end - start));
      if (rms >= 0.002) {
        out.set(samples.subarray(start, end), size);
        size += end - start;
      }
    }
    return out.slice(0, size);
  }

  /**
   * 原版 WindowedVoiceprint 的做法：不把不相邻的句子拼成一条假音频，
   * 而是在每段连续语音内切 3s 窗，逐窗认人后按“时长投票”。
   * 整组拼接会把 7~10s 里不同距离/不同语气的声音平均掉，分数看着只有 0.5~0.6，
   * 但其中每个 3s 窗往往能稳定命中同一个人。
   */
  private static windowRanges(pcmLen: number, ranges: number[][]): number[][] {
    const out: number[][] = [];
    const win: number = SAMPLE_RATE * 3;
    const step: number = Math.round(SAMPLE_RATE * 1.5);
    for (let i = 0; i < ranges.length; i++) {
      const a: number = Math.max(0, Math.round(ranges[i][0]));
      const b: number = Math.min(pcmLen, Math.round(ranges[i][1]));
      if (b - a < Math.round(SAMPLE_RATE * 0.8)) {
        continue;
      }
      if (b - a <= win) {
        out.push([a, b]);
        continue;
      }
      let s: number = a;
      while (s + win <= b) {
        out.push([s, s + win]);
        s += step;
      }
      const last: number[] | undefined = out.length > 0 ? out[out.length - 1] : undefined;
      if (last === undefined || last[1] < b) {
        out.push([Math.max(a, b - win), b]);
      }
    }
    return out;
  }

  /** 按连续 3s 窗投票认人；同一人覆盖 ≥75% 才接受，避免短噪声窗带偏整句。 */
  static identifyRanges(pcm: Float32Array, ranges: number[][]): VpBest {
    const empty: VpBest = { name: '', score: 0, second: '', secondScore: 0 };
    if (!Voiceprint.ready || !Voiceprint.manager || pcm.length === 0 || ranges.length === 0) {
      return empty;
    }
    const windows: number[][] = Voiceprint.windowRanges(pcm.length, ranges);
    if (windows.length === 0) {
      return empty;
    }
    const voteNames: string[] = [];
    const voteMs: number[] = [];
    const voteScore: number[] = [];
    let measured: number = 0;
    let topName: string = '';
    let topScore: number = -1;
    let topSecond: string = '';
    let topSecondScore: number = 0;
    for (let i = 0; i < windows.length; i++) {
      const a: number = windows[i][0];
      const b: number = windows[i][1];
      const wlen: number = b - a;
      if (wlen <= 0) {
        continue;
      }
      measured += wlen;
      const sub: Float32Array = Voiceprint.trimSilence(pcm.slice(a, b));
      if (sub.length < SAMPLE_RATE) {
        continue;
      }
      const r: VpBest = Voiceprint.bestMatch(sub, true);
      if (r.score > topScore) {
        topSecond = topName;
        topSecondScore = topScore;
        topName = r.name;
        topScore = r.score;
      } else if (r.score > topSecondScore) {
        topSecond = r.name;
        topSecondScore = r.score;
      }
      const margin: number = r.score - r.secondScore;
      // 单窗入口门槛比整段低 0.02：整段靠多窗投票补偿，单窗没有投票兜底。
      if (r.name === '' || r.score < TH_WINDOW || margin < MARGIN_ACCEPT) {
        continue;
      }
      let idx: number = voteNames.indexOf(r.name);
      if (idx < 0) {
        voteNames.push(r.name);
        voteMs.push(0);
        voteScore.push(0);
        idx = voteNames.length - 1;
      }
      voteMs[idx] += wlen;
      voteScore[idx] += r.score * wlen;
    }
    let best: number = -1;
    for (let i = 0; i < voteMs.length; i++) {
      if (best < 0 || voteMs[i] > voteMs[best]) {
        best = i;
      }
    }
    if (best >= 0 && measured > 0 && voteMs[best] / measured >= 0.75) {
      const avg: number = voteScore[best] / voteMs[best];
      if (avg >= TH_ACCEPT) {
        const out: VpBest = {
          name: voteNames[best],
          score: avg,
          second: topName === voteNames[best] ? topSecond : topName,
          secondScore: topName === voteNames[best] ? topSecondScore : topScore,
        };
        log('voiceprint_windows',
          `${out.name}:${out.score.toFixed(3)}:vote${Math.round(voteMs[best] / measured * 100)}%:${windows.length}win`);
        return out;
      }
    }
    log('voiceprint_windows_unknown',
      `${topName === '' ? 'none' : topName}:${topScore.toFixed(3)}:${windows.length}win`);
    return { name: '', score: topScore > 0 ? topScore : 0, second: topSecond, secondScore: topSecondScore };
  }

  /** 与已注册样本逐条余弦，返回 top1/top2（用于阈值标定）。onlyReady 时跳过样本不足的人。 */
  static bestMatch(samples: Float32Array, onlyReady: boolean = false): VpBest {
    return Voiceprint.matchVec(Voiceprint.embedUnit(samples), onlyReady);
  }

  /** 用现成向量打分（3s 窗均值已在 unitVectors 里归一化，这里不再重复提嵌入）。 */
  static matchVec(v: Float32Array, onlyReady: boolean = false): VpBest {
    const out: VpBest = { name: '', score: 0, second: '', secondScore: 0 };
    if (!Voiceprint.ready || v.length === 0) {
      return out;
    }
    for (let i = 0; i < Voiceprint.names.length; i++) {
      if (onlyReady && !Voiceprint.isReady(Voiceprint.names[i])) {
        continue;
      }
      const list: Float32Array[] = Voiceprint.vectors[i];
      if (list.length === 0) {
        continue;
      }
      const sims: number[] = [];
      for (let j = 0; j < list.length; j++) {
        sims.push(Voiceprint.cosine(v, list[j]));
      }
      sims.sort((a: number, b: number) => b - a);
      // 单条模板最高分容易被一条坏模板带偏；用 top3 均值做稳定分。
      const k: number = Math.min(3, sims.length);
      let sum: number = 0;
      for (let j = 0; j < k; j++) {
        sum += sims[j];
      }
      const stable: number = sum / k;
      if (stable > out.score) {
        out.second = out.name;
        out.secondScore = out.score;
        out.name = Voiceprint.names[i];
        out.score = stable;
      } else if (stable > out.secondScore) {
        out.second = Voiceprint.names[i];
        out.secondScore = stable;
      }
    }
    return out;
  }

  private static cosine(a: Float32Array, b: Float32Array): number {
    const n: number = Math.min(a.length, b.length);
    let dot: number = 0;
    let na: number = 0;
    let nb: number = 0;
    for (let i = 0; i < n; i++) {
      dot += a[i] * b[i];
      na += a[i] * a[i];
      nb += b[i] * b[i];
    }
    if (na <= 0 || nb <= 0) {
      return 0;
    }
    return dot / Math.sqrt(na * nb);
  }

  /** 读 16k/mono/16bit WAV 为 Float32。 */
  static readWav(path: string): Float32Array {
    if (!fileIo.accessSync(path)) {
      return new Float32Array(0);
    }
    const st = fileIo.statSync(path);
    const buf: ArrayBuffer = new ArrayBuffer(st.size);
    const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    fileIo.readSync(f.fd, buf);
    fileIo.closeSync(f);
    const b: Uint8Array = new Uint8Array(buf);
    let off: number = 12;
    let dataOff: number = -1;
    let dataLen: number = 0;
    while (off + 8 <= b.length) {
      const id: string = String.fromCharCode(b[off], b[off + 1], b[off + 2], b[off + 3]);
      const size: number = b[off + 4] | (b[off + 5] << 8) | (b[off + 6] << 16) | (b[off + 7] << 24);
      if (id === 'data') {
        dataOff = off + 8;
        dataLen = Math.min(size, b.length - dataOff);
        break;
      }
      off += 8 + size + (size % 2);
    }
    if (dataOff < 0 || dataLen <= 0) {
      return new Float32Array(0);
    }
    const n: number = Math.floor(dataLen / 2);
    const out: Float32Array = new Float32Array(n);
    const dv: DataView = new DataView(buf, dataOff, dataLen);
    for (let i = 0; i < n; i++) {
      out[i] = dv.getInt16(i * 2, true) / 32768.0;
    }
    return out;
  }

  /** 批量自测：扫描某天已存人声段，逐段打 top1/top2 分数。 */
  static selfTest(ctx: common.Context, day: string, limit: number): void {
    const dir: string = `${ctx.filesDir}/segments/${day}`;
    if (!fileIo.accessSync(dir)) {
      log('vp_self_dir_missing', dir);
      return;
    }
    let files: string[] = fileIo.listFileSync(dir) as string[];
    files.sort();
    files.reverse(); // 从最新一段往前扫，便于复查刚录的样本
    let n: number = 0;
    for (let i = 0; i < files.length && n < limit; i++) {
      const name: string = files[i];
      if (!name.endsWith('.wav')) {
        continue;
      }
      const pcm: Float32Array = Voiceprint.readWav(`${dir}/${name}`);
      if (pcm.length < SAMPLE_RATE) {
        log('vp_self_short', `${name}:${pcm.length}`);
        continue;
      }
      const t0: number = Date.now();
      const r: VpBest = Voiceprint.bestMatch(pcm);
      const st: string = Voiceprint.multiStats(pcm);
      log('vp_self', `${name}|${r.name}:${r.score.toFixed(3)}|${r.second}:${r.secondScore.toFixed(3)}|${pcm.length / SAMPLE_RATE}s|multi=${st}|${Date.now() - t0}ms`);
      n++;
    }
    log('vp_self_done', n);
  }

  /**
   * 修正某天被误判成“老婆”的低置信度转写：先备份原文件，再把
   * 分数低于 0.66 或落在手机外放区间的行改成“外放”，避免继续污染整理。
   * 只改 spkName/spkScore/overlap，不动文字和时间。
   */
  static repairDay(ctx: common.Context, day: string): number {
    const path: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    if (!fileIo.accessSync(path)) {
      log('vp_repair_missing', day);
      return 0;
    }
    try {
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const st = fileIo.statSync(path);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const lines: string[] = text.split('\n');
      let fixed: number = 0;
      const out: string[] = [];
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        let o: Record<string, Object> = JSON.parse(s) as Record<string, Object>;
        const name: string = `${o.spkName}`;
        if (name === '老婆') {
          const score: number = Number(o.spkScore);
          const startMs: number = Number(o.startMs);
          const durMs: number = Number(o.durMs);
          if (score < 0.66 || PlaybackStore.isPlaybackAt(startMs, durMs)) {
            o.spkName = '外放';
            o.spkScore = 0;
            o.overlap = true;
            fixed++;
            log('vp_repair_row', `${o.id}:${score.toFixed(3)}`);
          }
        }
        out.push(JSON.stringify(o));
      }
      const bak: string = `${path}.vpfix.bak`;
      fileIo.copyFileSync(path, bak);
      const w: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(w.fd, out.length > 0 ? `${out.join('\n')}\n` : '');
      fileIo.closeSync(w);
      log('vp_repair_done', `${day}:${fixed}:${out.length}`);
      return fixed;
    } catch (e) {
      log('vp_repair_error', `${e}`);
      return 0;
    }
  }

  /** 单文件声纹自测：用于对比“真老婆”和语音助手 TTS 的分数。 */
  static testFile(path: string): void {
    const pcm: Float32Array = Voiceprint.readWav(path);
    if (pcm.length === 0) {
      log('vp_file_missing', path);
      return;
    }
    const r: VpBest = Voiceprint.bestMatch(pcm);
    const idr: VpBest = Voiceprint.identify(pcm);
    const st: string = Voiceprint.multiStats(pcm);
    log('vp_file', `${path}|${r.name}:${r.score.toFixed(3)}|${r.second}:${r.secondScore.toFixed(3)}` +
      `|accept=${idr.name === '' ? 'unknown' : idr.name}|${(pcm.length / SAMPLE_RATE).toFixed(2)}s|multi=${st}`);
  }

  static today(): string {
    const d: Date = new Date();
    const mm: string = `${d.getMonth() + 1}`.padStart(2, '0');
    const dd: string = `${d.getDate()}`.padStart(2, '0');
    return `${d.getFullYear()}-${mm}-${dd}`;
  }

  static enroll(ctx: common.Context, name: string, samples: Float32Array): boolean {
    if (!Voiceprint.ready || !Voiceprint.manager) {
      return false;
    }
    try {
      const list: Float32Array[] = Voiceprint.windows(samples);
      let idx: number = Voiceprint.names.indexOf(name);
      if (idx < 0) {
        Voiceprint.names.push(name);
        Voiceprint.vectors.push([]);
        Voiceprint.seconds.push(0);
        idx = Voiceprint.names.length - 1;
      }
      const all: Float32Array[] = Voiceprint.vectors[idx];
      const accepted: Float32Array[] = [];
      for (let i = 0; i < list.length; i++) {
        const v: Float32Array = list[i];
        if (v.length === 0) {
          continue;
        }
        let best: number = -1;
        for (let j = 0; j < all.length; j++) {
          const s: number = Voiceprint.cosine(v, all[j]);
          if (s > best) {
            best = s;
          }
        }
        // 已有模板时，新样本必须和本人模板对得上；明显不像的（助手/别人/噪声）拒收，
        // 避免 5 秒录音里混进一句“在呢”就把整个人的库带偏。
        if (all.length >= 3 && best < 0.20) {
          log('voiceprint_enroll_reject', `${name}:${i}:${best.toFixed(3)}`);
          continue;
        }
        accepted.push(v);
        all.push(v);
      }
      if (accepted.length === 0) {
        log('voiceprint_enroll_empty', name);
        return false;
      }
      Voiceprint.seconds[idx] += samples.length / SAMPLE_RATE;
      Voiceprint.manager.addMulti({ name: name, v: accepted });
      Voiceprint.save(ctx);
      log('voiceprint_enroll', `${name}:${accepted.length}:${all.length}:${Voiceprint.seconds[idx].toFixed(1)}s`);
      return true;
    } catch (e) {
      log('voiceprint_enroll_error', `${e}`);
      return false;
    }
  }

  /** 入库与判人共用 unitVectors：3s 窗、1.5s 步长、逐窗去静音并归一化。 */
  private static windows(samples: Float32Array): Float32Array[] {
    return Voiceprint.unitVectors(samples, 3);
  }

  /**
   * 标注即入库：把一段录音的声纹模板并入某人的库（多模板、去重、封顶）。
   * 返回 "added/total/top"，top 为新模板与已有模板的最高余弦（用于判断是否重复）。
   */
  static addTemplate(ctx: common.Context, name: string, samples: Float32Array,
    force: boolean = false): string {
    if (!Voiceprint.ready || !Voiceprint.manager || name === '') {
      return '0:0:0';
    }
    try {
      const list: Float32Array[] = Voiceprint.windows(samples);
      let idx: number = Voiceprint.names.indexOf(name);
      if (idx < 0) {
        Voiceprint.names.push(name);
        Voiceprint.vectors.push([]);
        Voiceprint.seconds.push(0);
        idx = Voiceprint.names.length - 1;
      }
      const all: Float32Array[] = Voiceprint.vectors[idx];
      let added: number = 0;
      let top: number = -1;
      let rejected: number = 0;
      for (let i = 0; i < list.length; i++) {
        const v: Float32Array = list[i];
        if (v.length === 0) {
          continue;
        }
        let best: number = -1;
        for (let j = 0; j < all.length; j++) {
          const s: number = Voiceprint.cosine(v, all[j]);
          if (s > best) {
            best = s;
          }
        }
        if (best > top) {
          top = best;
        }
        if (!force && all.length >= 3 && best < 0.20) {
          // 非人工强制时，低相似模板不入库；人工标注是 ground truth，允许 force 收下。
          rejected++;
          continue;
        }
        // 跨人冲突：这段声音在别人库里更像别人，就别往这个人库里塞，
        // 否则一条脏模板会把这个人的判定整体带偏（历史误判链条的起点）。
        if (!force) {
          const oth: number = Voiceprint.bestOther(idx, v);
          if (oth > best && oth >= 0.35) {
            log('voiceprint_cross_reject', `${name}:${i}:own${best.toFixed(3)}:oth${oth.toFixed(3)}`);
            rejected++;
            continue;
          }
        }
        if (best > 0.97 && !force) {
          continue; // 与已有模板几乎相同，不重复入库
        }
        if (all.length >= MAX_TEMPLATES) {
          log('voiceprint_cap', `${name}:${all.length}`);
          break;
        }
        all.push(v);
        Voiceprint.manager.addMulti({ name: name, v: [v] });
        added++;
      }
      if (added > 0) {
        Voiceprint.seconds[idx] += samples.length / SAMPLE_RATE;
        Voiceprint.save(ctx);
      }
      if (rejected > 0) {
        log('voiceprint_template_reject', `${name}:${rejected}:${top.toFixed(3)}`);
      }
      log('voiceprint_template',
        `${name}:${added}:${all.length}:${top.toFixed(3)}:${Voiceprint.seconds[idx].toFixed(1)}s`);
      return `${added}:${all.length}:${top.toFixed(3)}`;
    } catch (e) {
      log('voiceprint_template_error', `${e}`);
      return '0:0:0';
    }
  }

  /**
   * 回灌模板：把一个已经归一化的「同域质心」直接写进某人库。
   * 与 addTemplate 的区别：不再切窗、不再提嵌入（质心本身就是窗均值），
   * 只做去重（>0.95 视为重复）与单条低相似拒收，避免把新场景的脏东西塞进去。
   * 这条路径是“越用越准”的正循环：同麦克风、同场景的样本进库后，
   * 下次同一场景的绝对分会抬起来，不再被旧库的麦克风差异压住。
   */
  static addVectorTemplate(ctx: common.Context, name: string, v: Float32Array): boolean {
    if (!Voiceprint.ready || !Voiceprint.manager || name === '' || v.length === 0) {
      return false;
    }
    try {
      let idx: number = Voiceprint.names.indexOf(name);
      if (idx < 0) {
        Voiceprint.names.push(name);
        Voiceprint.vectors.push([]);
        Voiceprint.seconds.push(0);
        idx = Voiceprint.names.length - 1;
      }
      const all: Float32Array[] = Voiceprint.vectors[idx];
      let best: number = -1;
      for (let j = 0; j < all.length; j++) {
        const s: number = Voiceprint.cosine(v, all[j]);
        if (s > best) {
          best = s;
        }
      }
      if (best > 0.95) {
        log('voiceprint_vec_dup', `${name}:${best.toFixed(3)}`);
        return false;
      }
      if (all.length >= MAX_TEMPLATES) {
        return false;
      }
      all.push(v);
      Voiceprint.manager.addMulti({ name: name, v: [v] });
      Voiceprint.save(ctx);
      log('voiceprint_vec_add', `${name}:${all.length}:${best.toFixed(3)}`);
      return true;
    } catch (e) {
      log('voiceprint_vec_error', `${e}`);
      return false;
    }
  }

  private static findSegment(ctx: common.Context, day: string, id: string): string {
    const dir: string = `${ctx.filesDir}/segments/${day}`;
    if (!fileIo.accessSync(dir)) {
      return '';
    }
    const parts: string[] = id.split('_');
    const suffix: string = parts.length >= 3
      ? `_${parts[parts.length - 2]}_${parts[parts.length - 1]}.wav`
      : `${id}.wav`;
    const names: string[] = fileIo.listFileSync(dir);
    for (let i = 0; i < names.length; i++) {
      if (names[i].endsWith(suffix)) {
        return `${dir}/${names[i]}`;
      }
    }
    return '';
  }

  /**
   * 用某天所有“人工标注且非重叠”的句子重建某个人的模板库。
   * 之前增量入库时，坏模板会让真样本被 0.30 门槛挡掉；这里以人工标注为准整库重建，
   * 只保留清晰样本，避免旧模板继续稀释。
   */
  static rebuildManual(ctx: common.Context, name: string, day: string): string {
    if (!Voiceprint.ready || !Voiceprint.manager) {
      return '0:0';
    }
    const path: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    if (!fileIo.accessSync(path)) {
      log('vp_rebuild_missing', `${day}`);
      return '0:0';
    }
    const vectors: Float32Array[] = [];
    let seconds: number = 0;
    let rows: number = 0;
    try {
      const text: string = fileIo.readTextSync(path);
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        let o: Record<string, Object> = {};
        try {
          o = JSON.parse(s) as Record<string, Object>;
        } catch (e) {
          continue;
        }
        if (`${o.spkName}` !== name || o.spkManual !== true || o.overlap === true) {
          continue;
        }
        const id: string = `${o.id}`;
        const segPath: string = Voiceprint.findSegment(ctx, day, id);
        if (segPath === '') {
          continue;
        }
        let pcm: Float32Array = Voiceprint.readWav(segPath);
        if (pcm.length === 0) {
          continue;
        }
        try {
          const segs: Record<string, Object>[] = JSON.parse(`${o.segments}`) as Record<string, Object>[];
          if (segs.length > 0) {
            const a: number = Math.max(0, Math.round(Number(segs[0].start) * SAMPLE_RATE));
            const b: number = Math.min(pcm.length, Math.round(Number(segs[segs.length - 1].end) * SAMPLE_RATE));
            if (b - a >= SAMPLE_RATE) {
              pcm = pcm.slice(a, b);
            }
          }
        } catch (e) {
          // 没有 segments 就退回整段；不影响重建
        }
        const list: Float32Array[] = Voiceprint.windows(pcm);
        for (let k = 0; k < list.length; k++) {
          const v: Float32Array = list[k];
          if (v.length === 0) {
            continue;
          }
          let dup: boolean = false;
          for (let j = 0; j < vectors.length; j++) {
            if (Voiceprint.cosine(v, vectors[j]) > 0.98) {
              dup = true;
              break;
            }
          }
          if (!dup) {
            vectors.push(v);
          }
        }
        seconds += pcm.length / SAMPLE_RATE;
        rows++;
      }
    } catch (e) {
      log('vp_rebuild_error', `${e}`);
      return '0:0';
    }
    if (vectors.length < 3) {
      log('vp_rebuild_too_few', `${name}:${rows}:${vectors.length}`);
      return `${vectors.length}:${seconds.toFixed(1)}`;
    }
    let idx: number = Voiceprint.names.indexOf(name);
    if (idx < 0) {
      Voiceprint.names.push(name);
      Voiceprint.vectors.push([]);
      Voiceprint.seconds.push(0);
      idx = Voiceprint.names.length - 1;
    }
    Voiceprint.vectors[idx] = vectors;
    Voiceprint.seconds[idx] = seconds;
    // manager 没有 remove(name)，整库重建最干净。
    Voiceprint.rebuildManager();
    Voiceprint.save(ctx);
    log('vp_rebuild_done', `${name}:${rows}:${vectors.length}:${seconds.toFixed(1)}s`);
    return `${vectors.length}:${seconds.toFixed(1)}`;
  }

  static count(name: string): number {
    const i: number = Voiceprint.names.indexOf(name);
    return i < 0 ? 0 : Voiceprint.vectors[i].length;
  }

  /** 人物展示行：给声纹页列表 / 详情用，不暴露向量。 */
  static listPeople(): PersonView[] {
    const out: PersonView[] = [];
    for (let i = 0; i < Voiceprint.names.length; i++) {
      const nm: string = Voiceprint.names[i];
      const meta: PersonMeta | undefined = Voiceprint.people.find((x: PersonMeta) => x.name === nm);
      out.push({
        id: meta !== undefined ? meta.id : Voiceprint.ME_ID,
        name: nm,
        samples: Voiceprint.vectors[i].length,
        seconds: Math.round(Voiceprint.seconds[i]),
        ready: Voiceprint.isReady(nm),
        me: nm === '我',
      });
    }
    return out;
  }

  /**
   * 名字校验（对齐原版 validName）：返回空串表示合法，否则返回错误文案。
   * 规则：1–30 字、不可叫「我」、不可与其他人重名；excludeSelf 是改名时保留的旧名。
   */
  static validateName(raw: string, excludeSelf: string = ''): string {
    const v: string = raw.trim();
    if (v === '') {
      return '请填写人物名';
    }
    if (v.length > 30) {
      return '名字不能超过 30 个字';
    }
    if (v === '我') {
      return '「我」是本人，不能作为其他人的名字';
    }
    for (let i = 0; i < Voiceprint.names.length; i++) {
      if (Voiceprint.names[i] === v && Voiceprint.names[i] !== excludeSelf) {
        return '已经有叫这个名字的人了';
      }
    }
    return '';
  }

  /** 新建一个空人物（暂无样本，之后在详情里录入或从原话标注入库）。 */
  static addPerson(ctx: common.Context, rawName: string): PersonOpResult {
    const err: string = Voiceprint.validateName(rawName);
    if (err !== '') {
      return { ok: false, err: err };
    }
    const name: string = rawName.trim();
    if (Voiceprint.names.indexOf(name) >= 0) {
      return { ok: false, err: '已经有这个人了' };
    }
    let nextId: number = Voiceprint.ME_ID + 1;
    for (let i = 0; i < Voiceprint.people.length; i++) {
      if (Voiceprint.people[i].id >= nextId) {
        nextId = Voiceprint.people[i].id + 1;
      }
    }
    Voiceprint.names.push(name);
    Voiceprint.vectors.push([]);
    Voiceprint.seconds.push(0);
    Voiceprint.people.push({ id: nextId, name: name, createdAt: Date.now() });
    Voiceprint.save(ctx);
    log('vp_add_person', `${nextId}:${name}`);
    return { ok: true, err: '' };
  }

  /** 改名：同步原话上的 spkName；「我」不可改名。 */
  static renamePerson(ctx: common.Context, from: string, to: string): PersonOpResult {
    if (from === '我') {
      return { ok: false, err: '本人「我」不能改名' };
    }
    const err: string = Voiceprint.validateName(to, from);
    if (err !== '') {
      return { ok: false, err: err };
    }
    const idx: number = Voiceprint.names.indexOf(from);
    if (idx < 0) {
      return { ok: false, err: '找不到这个人' };
    }
    const name: string = to.trim();
    Voiceprint.names[idx] = name;
    const meta: PersonMeta | undefined = Voiceprint.people.find((x: PersonMeta) => x.name === from);
    if (meta !== undefined) {
      meta.name = name;
    }
    Voiceprint.rewriteSpeakerName(ctx, from, name);
    Voiceprint.rebuildManager();
    Voiceprint.save(ctx);
    log('vp_rename', `${from}->${name}`);
    return { ok: true, err: '' };
  }

  /** 删除人物：清空其模板库，原话名字改回未知；「我」不可删除。 */
  static deletePerson(ctx: common.Context, name: string): PersonOpResult {
    if (name === '我') {
      return { ok: false, err: '本人「我」不能删除；可在详情里清空声纹样本' };
    }
    const idx: number = Voiceprint.names.indexOf(name);
    if (idx < 0) {
      return { ok: false, err: '找不到这个人' };
    }
    Voiceprint.names.splice(idx, 1);
    Voiceprint.vectors.splice(idx, 1);
    Voiceprint.seconds.splice(idx, 1);
    Voiceprint.people = Voiceprint.people.filter((x: PersonMeta) => x.name !== name);
    Voiceprint.rewriteSpeakerName(ctx, name, '');
    Voiceprint.rebuildManager();
    Voiceprint.save(ctx);
    log('vp_delete_person', name);
    return { ok: true, err: '' };
  }

  /** 清空「我」的声纹样本与自动认人结果；原话文字记忆与人工标注保留。 */
  static resetMe(ctx: common.Context): PersonOpResult {
    const idx: number = Voiceprint.names.indexOf('我');
    if (idx >= 0) {
      Voiceprint.vectors[idx] = [];
      Voiceprint.seconds[idx] = 0;
    }
    Voiceprint.clearAutoMe(ctx);
    Voiceprint.rebuildManager();
    Voiceprint.save(ctx);
    log('vp_reset_me', 'cleared');
    return { ok: true, err: '' };
  }

  /** 按当前平行数组重建检索库：manager 不支持单条移除，整库重建最干净。 */
  private static rebuildManager(): void {
    if (!Voiceprint.manager || Voiceprint.dim === 0) {
      return;
    }
    Voiceprint.manager = new SpeakerEmbeddingManager(Voiceprint.dim);
    for (let i = 0; i < Voiceprint.names.length; i++) {
      if (Voiceprint.vectors[i].length > 0) {
        Voiceprint.manager.addMulti({ name: Voiceprint.names[i], v: Voiceprint.vectors[i] });
      }
    }
  }

  /** 遍历全部转写文件，把 spkName===from 的原话改成 to（to 为空即改回未知）。 */
  private static rewriteSpeakerName(ctx: common.Context, from: string, to: string): number {
    const dir: string = `${ctx.filesDir}/transcripts`;
    if (!fileIo.accessSync(dir)) {
      return 0;
    }
    let files: string[] = [];
    try {
      files = fileIo.listFileSync(dir);
    } catch (e) {
      return 0;
    }
    let changed: number = 0;
    for (let k = 0; k < files.length; k++) {
      const fn: string = files[k];
      if (!fn.endsWith('.jsonl')) {
        continue;
      }
      const p: string = `${dir}/${fn}`;
      const rows: Record<string, Object>[] = Voiceprint.readTranscriptRows(p);
      if (rows.length === 0) {
        continue;
      }
      let hit: boolean = false;
      for (let i = 0; i < rows.length; i++) {
        if (`${rows[i].spkName}` === from) {
          rows[i].spkName = to;
          if (to === '') {
            rows[i].spkScore = 0;
          }
          hit = true;
        }
      }
      if (!hit) {
        continue;
      }
      if (Voiceprint.writeTranscriptRows(p, rows)) {
        changed++;
      }
    }
    return changed;
  }

  /** 清空「我」的自动认人结果：人工标注（spkManual）的行保留原样，其余判成我的改回未知。 */
  private static clearAutoMe(ctx: common.Context): void {
    const dir: string = `${ctx.filesDir}/transcripts`;
    if (!fileIo.accessSync(dir)) {
      return;
    }
    let files: string[] = [];
    try {
      files = fileIo.listFileSync(dir);
    } catch (e) {
      return;
    }
    for (let k = 0; k < files.length; k++) {
      const fn: string = files[k];
      if (!fn.endsWith('.jsonl')) {
        continue;
      }
      const p: string = `${dir}/${fn}`;
      const rows: Record<string, Object>[] = Voiceprint.readTranscriptRows(p);
      if (rows.length === 0) {
        continue;
      }
      let hit: boolean = false;
      for (let i = 0; i < rows.length; i++) {
        if (`${rows[i].spkName}` === '我' && rows[i].spkManual !== true) {
          rows[i].spkName = '';
          rows[i].spkScore = 0;
          hit = true;
        }
      }
      if (hit) {
        Voiceprint.writeTranscriptRows(p, rows);
      }
    }
  }

  private static readTranscriptRows(p: string): Record<string, Object>[] {
    if (!fileIo.accessSync(p)) {
      return [];
    }
    try {
      const text: string = fileIo.readTextSync(p);
      const out: Record<string, Object>[] = [];
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        out.push(JSON.parse(s) as Record<string, Object>);
      }
      return out;
    } catch (e) {
      log('vp_read_rows_error', `${p}:${e}`);
      return [];
    }
  }

  private static writeTranscriptRows(p: string, rows: Record<string, Object>[]): boolean {
    try {
      const out: string[] = [];
      for (let i = 0; i < rows.length; i++) {
        out.push(JSON.stringify(rows[i]));
      }
      const w: fileIo.File = fileIo.openSync(p,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(w.fd, `${out.join('\n')}\n`);
      fileIo.closeSync(w);
      return true;
    } catch (e) {
      log('vp_write_rows_error', `${p}:${e}`);
      return false;
    }
  }

  /**
   * 段内是否多人/重叠：滑窗看「领先的人」是否反复换人。
   * 判据：领先者变化 ≥3 次，或两个人都高分（都≥0.40）的窗口占比 ≥30%。
   * 命中就不给这段硬判人，避免把重叠音频塞进某个人的声纹库。
   */
  static multiStats(samples: Float32Array): string {
    if (!Voiceprint.ready || Voiceprint.names.length < 2) {
      return '0:0.00:0:0';
    }
    const dur: number = samples.length / SAMPLE_RATE;
    if (dur < 1.5 || dur > 25) {
      return '0:0.00:0:0';
    }
    const win: number = dur < 3 ? 0.8 : 1.0;
    const winN: number = Math.round(win * SAMPLE_RATE);
    const hopN: number = Math.round(win / 2 * SAMPLE_RATE);
    let changes: number = 0;
    let both: number = 0;
    let n: number = 0;
    let last: string = '';
    try {
      for (let a = 0; a + winN <= samples.length; a += hopN) {
        const v: Float32Array = Voiceprint.embed(samples.slice(a, a + winN));
        if (v.length === 0) {
          continue;
        }
        let best: string = '';
        let s1: number = -1;
        let s2: number = -1;
        for (let i = 0; i < Voiceprint.names.length; i++) {
          const list: Float32Array[] = Voiceprint.vectors[i];
          let b: number = -1;
          for (let j = 0; j < list.length; j++) {
            const s: number = Voiceprint.cosine(v, list[j]);
            if (s > b) {
              b = s;
            }
          }
          if (b > s1) {
            s2 = s1;
            s1 = b;
            best = Voiceprint.names[i];
          } else if (b > s2) {
            s2 = b;
          }
        }
        n++;
        if (s1 >= 0.42 && s2 >= 0.40) {
          both++;
        }
        // 只在「领先得够清楚」的窗口才算一次换人
        if (s1 >= 0.42 && s1 - s2 >= 0.04) {
          if (last !== '' && best !== last) {
            changes++;
          }
          last = best;
        }
      }
      const ratio: number = n > 0 ? both / n : 0;
      const hit: boolean = changes >= 1 || ratio >= 0.3;
      return `${changes}:${ratio.toFixed(2)}:${n}:${hit ? 1 : 0}`;
    } catch (e) {
      log('voiceprint_multi_error', `${e}`);
      return '0:0.00:0:0';
    }
  }

  static multiSpeaker(samples: Float32Array): boolean {
    const st: string = Voiceprint.multiStats(samples);
    const parts: string[] = st.split(':');
    const hit: boolean = parts.length === 4 && parts[3] === '1';
    if (hit) {
      log('voiceprint_multi', `${st}:${(samples.length / SAMPLE_RATE).toFixed(2)}s`);
    }
    return hit;
  }

  private static save(ctx: common.Context): void {
    const dir: string = `${ctx.filesDir}/voiceprint`;
    if (!fileIo.accessSync(dir)) {
      fileIo.mkdirSync(dir, true);
    }
    const out: SpeakerFile = { names: Voiceprint.names, vectors: [], seconds: [] };
    const secs: number[] = [];
    for (let i = 0; i < Voiceprint.vectors.length; i++) {
      const rows: number[][] = [];
      for (let j = 0; j < Voiceprint.vectors[i].length; j++) {
        rows.push(Array.from(Voiceprint.vectors[i][j]));
      }
      out.vectors.push(rows);
      secs.push(Voiceprint.seconds[i] ? Voiceprint.seconds[i] : 0);
    }
    out.seconds = secs;
    out.people = Voiceprint.people;
    const f: fileIo.File = fileIo.openSync(Voiceprint.path(ctx),
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(f.fd, JSON.stringify(out));
    fileIo.closeSync(f);
    log('voiceprint_saved', Voiceprint.names.length);
  }
}

