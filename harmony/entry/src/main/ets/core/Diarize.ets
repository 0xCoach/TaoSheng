/**
 * 本机说话人分段：原版涛声同款方案（sherpa-onnx pyannote segmentation + CAM++ 聚类）。
 * 模型：rawfile/speakers-v2/model.onnx（6MB）+ campplus.onnx（28MB）。
 * 作用：拿到「谁在什么时间段说话」的 turn，再把云端 ASR 的句子按时间落到 turn 上。
 * 不做二次转写、不改文字，只给句子加说话人标签。
 */
import { diarizeInit, diarizeProcess } from 'libtaoaac.so';
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Voiceprint, VpBest } from './Voiceprint';
import { AsrSegment } from './CloudAsr';

const TAG: string = 'TAOSHENG';
const RATE: number = 16000;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface DiarTurn {
  start: number; // samples
  end: number;   // samples
  speaker: number;
}

export interface DiarGroup {
  tag: string;         // S0/S1，段内编号
  ranges: number[][];  // 该组句子的 [start,end] 样本下标
  samples: number;
}

export interface SentenceTag {
  tag: string;     // 空串=判不出/重叠
  overlap: boolean;
}

export interface DiarLayout {
  tags: SentenceTag[];
  groups: DiarGroup[];
  speakers: number;   // 段内说话人数
  ms: number;
}

export class Diarize {
  static ready: boolean = false;
  static loadMs: number = 0;

  /** #253：把 rawfile/speakers-v2/model.onnx 复制到 files/speaker-model/speakers-v2（C API 要真实路径；备份已排除）。 */
  private static ensureSegModel(ctx: common.Context): string {
    const dir: string = `${ctx.filesDir}/speaker-model/speakers-v2`;
    const dst: string = `${dir}/model.onnx`;
    const want: number = 5992913;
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
        fileIo.mkdirSync(dir, true);
      }
    } catch (e) {
    }
    const t0: number = Date.now();
    const bytes: Uint8Array = ctx.resourceManager.getRawFileContentSync('speakers-v2/model.onnx');
    const tmp: string = `${dst}.part`;
    const f: fileIo.File = fileIo.openSync(tmp, fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC |
      fileIo.OpenMode.READ_WRITE);
    try {
      fileIo.writeSync(f.fd, bytes.buffer);
    } finally {
      fileIo.closeSync(f);
    }
    fileIo.renameSync(tmp, dst);
    log('diar_model_copy', `${bytes.byteLength}:${Date.now() - t0}ms`);
    return dst;
  }

  static load(ctx: common.Context): boolean {
    if (Diarize.ready) {
      return true;
    }
    try {
      const t0: number = Date.now();
      // #253：上游 OfflineSpeakerDiarization.processAsync 每次分人要等 GC finalizer 才释放原生结果/缓冲
      //（实测每段 20s 音频约累积 30~50MB native heap）。改走 libtaoaac 的 C API 封装：同步 process
      // 在 SpeakerWorker 线程跑（不占主线程），每次结果立即 DestroySegment + DestroyResult。
      const segPath: string = Diarize.ensureSegModel(ctx);
      const embPath: string = Voiceprint.ensureModel(ctx);
      const sr: number = diarizeInit(segPath, embPath, 2);
      if (sr <= 0) {
        log('diar_error', 'native_init_failed');
        return false;
      }
      Diarize.loadMs = Date.now() - t0;
      Diarize.ready = true;
      log('diar_ready', `${Diarize.loadMs}ms:${sr}`);
      return true;
    } catch (e) {
      const err = e as BusinessError;
      log('diar_error', `${err.code}:${err.message}`);
      return false;
    }
  }

  /** 原生同步分人（已用后即放）；把扁平三元组还原成 turns（样本下标）。 */
  private static runNative(samples: Float32Array): DiarTurn[] {
    const out: DiarTurn[] = [];
    const flat: Float32Array = diarizeProcess(samples);
    for (let i = 0; i + 2 < flat.length; i += 3) {
      const a: number = Math.max(0, Math.round(flat[i] * RATE));
      const b: number = Math.min(samples.length, Math.round(flat[i + 1] * RATE));
      if (b - a >= Math.round(RATE * 0.1)) {
        out.push({ start: a, end: b, speaker: Math.round(flat[i + 2]) });
      }
    }
    out.sort((x: DiarTurn, y: DiarTurn) => x.start - y.start);
    return out;
  }

  /**
   * 分人入口（供 SpeakerWorker 异步 job 调用）：现在由原生同步 process 完成，
   * 但运行在 SpeakerWorker 线程里，同样不阻塞 UI；保留 async 签名不改调用方。
   */
  static async turnsAsync(ctx: common.Context, samples: Float32Array): Promise<DiarTurn[]> {
    if (!Diarize.load(ctx)) {
      return [];
    }
    try {
      const t0: number = Date.now();
      const out: DiarTurn[] = Diarize.runNative(samples);
      log('diar_ok', `${(samples.length / RATE).toFixed(2)}s:${out.length}:${Date.now() - t0}ms:async`);
      return out;
    } catch (e) {
      const err = e as BusinessError;
      log('diar_run_error', `${err.code}:${err.message}`);
      return [];
    }
  }

  /** 同步版；仅自测脚本使用。 */
  static turns(ctx: common.Context, samples: Float32Array): DiarTurn[] {
    if (!Diarize.load(ctx)) {
      return [];
    }
    try {
      const t0: number = Date.now();
      const out: DiarTurn[] = Diarize.runNative(samples);
      log('diar_ok', `${(samples.length / RATE).toFixed(2)}s:${out.length}:${Date.now() - t0}ms`);
      return out;
    } catch (e) {
      const err = e as BusinessError;
      log('diar_run_error', `${err.code}:${err.message}`);
      return [];
    }
  }

  /**
   * 把云端句子按时间落到 turn 上：
   *  - 一句里某人的覆盖 ≥60% 且第二人 ≤25% → 判给该人；
   *  - 否则标重叠/判不出，绝不硬塞给一个人。
   * 同一人的多句合并成一组，供声纹整组提模板（原版同款）。
   */
  static layout(segs: AsrSegment[], turns: DiarTurn[], totalSamples: number): DiarLayout {
    const out: DiarLayout = { tags: [], groups: [], speakers: 0, ms: 0 };
    if (segs.length === 0) {
      return out;
    }
    // 每人先把 turn 合并成不重叠区间，避免同一人多个 turn 把覆盖算重
    const ids: number[] = [];
    for (let i = 0; i < turns.length; i++) {
      if (ids.indexOf(turns[i].speaker) < 0) {
        ids.push(turns[i].speaker);
      }
    }
    ids.sort((a: number, b: number) => a - b);
    out.speakers = ids.length;
    const spans: number[][][] = []; // [speakerIndex][k] = [a,b]
    for (let i = 0; i < ids.length; i++) {
      const list: number[][] = [];
      for (let j = 0; j < turns.length; j++) {
        if (turns[j].speaker !== ids[i]) {
          continue;
        }
        const last: number[] | undefined = list.length > 0 ? list[list.length - 1] : undefined;
        if (last !== undefined && turns[j].start <= last[1]) {
          last[1] = Math.max(last[1], turns[j].end);
        } else {
          list.push([turns[j].start, turns[j].end]);
        }
      }
      spans.push(list);
    }

    const t0: number = Date.now();
    for (let i = 0; i < segs.length; i++) {
      const s: AsrSegment = segs[i];
      const a: number = Math.max(0, Math.round(s.start * RATE));
      const b: number = Math.min(totalSamples, Math.round(s.end * RATE));
      const dur: number = b - a;
      if (dur <= 0 || ids.length === 0) {
        out.tags.push({ tag: '', overlap: false });
        continue;
      }
      let bestIdx: number = -1;
      let best: number = 0;
      let second: number = 0;
      for (let k = 0; k < spans.length; k++) {
        let cover: number = 0;
        for (let m = 0; m < spans[k].length; m++) {
          const r: number[] = spans[k][m];
          cover += Math.max(0, Math.min(b, r[1]) - Math.max(a, r[0]));
        }
        if (cover > best) {
          second = best;
          best = cover;
          bestIdx = k;
        } else if (cover > second) {
          second = cover;
        }
      }
      if (bestIdx >= 0 && best >= dur * 0.6 && second <= dur * 0.25) {
        out.tags.push({ tag: `S${ids[bestIdx]}`, overlap: false });
      } else {
        out.tags.push({ tag: '', overlap: ids.length > 1 });
      }
    }

    // 按 tag 归组（同段内同一个人的所有句子）
    const keys: string[] = [];
    for (let i = 0; i < out.tags.length; i++) {
      const t: string = out.tags[i].tag;
      if (t !== '' && keys.indexOf(t) < 0) {
        keys.push(t);
      }
    }
    for (let i = 0; i < keys.length; i++) {
      const ranges: number[][] = [];
      let n: number = 0;
      for (let j = 0; j < out.tags.length; j++) {
        if (out.tags[j].tag !== keys[i]) {
          continue;
        }
        const s: AsrSegment = segs[j];
        const a: number = Math.max(0, Math.round(s.start * RATE));
        const b: number = Math.min(totalSamples, Math.round(s.end * RATE));
        if (b > a) {
          ranges.push([a, b]);
          n += b - a;
        }
      }
      ranges.sort((x: number[], y: number[]) => x[0] - y[0]);
      out.groups.push({ tag: keys[i], ranges: ranges, samples: n });
    }
    out.ms = Date.now() - t0;
    return out;
  }

  /** 真机自测：扫当天最新若干段，打 turns 数与每个 turn 的认人结果。 */
  static selfTest(ctx: common.Context, day: string, limit: number): void {
    const dir: string = `${ctx.filesDir}/segments/${day}`;
    if (!fileIo.accessSync(dir)) {
      log('diar_self_dir_missing', dir);
      return;
    }
    const files: string[] = fileIo.listFileSync(dir) as string[];
    files.sort();
    files.reverse();
    let n: number = 0;
    for (let i = 0; i < files.length && n < limit; i++) {
      const name: string = files[i];
      if (!name.endsWith('.wav')) {
        continue;
      }
      const pcm: Float32Array = Voiceprint.readWav(`${dir}/${name}`);
      if (pcm.length < RATE) {
        continue;
      }
      const turns: DiarTurn[] = Diarize.turns(ctx, pcm);
      const ids: number[] = [];
      for (let j = 0; j < turns.length; j++) {
        if (ids.indexOf(turns[j].speaker) < 0) {
          ids.push(turns[j].speaker);
        }
      }
      let detail: string = '';
      for (let k = 0; k < ids.length; k++) {
        let ranges: number[][] = [];
        let total: number = 0;
        for (let j = 0; j < turns.length; j++) {
          if (turns[j].speaker === ids[k]) {
            ranges.push([turns[j].start, turns[j].end]);
            total += turns[j].end - turns[j].start;
          }
        }
        const r: VpBest = Voiceprint.identifyRanges(pcm, ranges);
        detail += `${k === 0 ? '' : ','}S${ids[k]}:${r.name === '' ? '未知' : r.name}:${r.score.toFixed(3)}:${(total / RATE).toFixed(1)}s`;
      }
      log('diar_self', `${name}|${(pcm.length / RATE).toFixed(2)}s|turns=${turns.length}|spk=${ids.length}|${detail}`);
      n++;
    }
    log('diar_self_done', n);
  }
}
