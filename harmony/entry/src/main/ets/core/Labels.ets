/**
 * 标注即入库：把某条转写的说话人改成「我/老婆/新名字」时，
 * 同时从对应的分段 WAV 里提声纹模板并入该人库（多模板，越标越准）。
 * 数据：transcripts/<day>.jsonl 原位改写，加 spkManual=true 标记人工标注。
 */
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Voiceprint } from './Voiceprint';

const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export class Labels {
  /**
   * 一次性把当天的分段目录列成 后缀→路径 的索引。
   * 标注页原来对每一条转写都 listFileSync 一次目录，1297 条就是几百次目录枚举，
   * 这就是「点进标注页卡 1～2 秒」的真实原因。目录只列一次即可。
   */
  static segIndex(ctx: common.Context, day: string): Map<string, string> {
    const out: Map<string, string> = new Map<string, string>();
    const dir: string = `${ctx.filesDir}/segments/${day}`;
    if (!fileIo.accessSync(dir)) {
      return out;
    }
    try {
      const names: string[] = fileIo.listFileSync(dir);
      for (let i = 0; i < names.length; i++) {
        const n: string = names[i];
        if (!n.endsWith('.wav')) {
          continue;
        }
        // 文件名形如 18-30-12-345_1796991236375_622.wav，键用 epoch_idx。
        const base: string = n.substring(0, n.length - 4);
        const cut: number = base.lastIndexOf('_');
        const prev: number = cut > 0 ? base.lastIndexOf('_', cut - 1) : -1;
        if (prev > 0) {
          out.set(base.substring(prev + 1), `${dir}/${n}`);
        }
      }
    } catch (e) {
      log('seg_index_error', `${e}`);
    }
    log('seg_index', `${day}:${out.size}`);
    return out;
  }

  /**
   * 由转写 id + 段起点毫秒，直接算出分段 WAV 路径，不枚举目录。
   * 分段文件名规则是 <HH-MM-SS-mmm>_<epoch>_<idx>.wav，转写 id 是 <day>_<epoch>_<idx>，
   * 段起点的毫秒时间戳就是文件名里的 epoch，所以路径可推导。
   * 标注页一秒内要算上千条，任何一次目录枚举都会被放大成卡顿。
   */
  static segPathById(ctx: common.Context, day: string, id: string, startMs: number): string {
    const parts: string[] = id.split('_');
    if (parts.length < 3 || !(startMs > 0)) {
      return '';
    }
    const epoch: string = parts[parts.length - 2];
    const idx: string = parts[parts.length - 1];
    const d: Date = new Date(startMs);
    const p2 = (n: number): string => (n < 10 ? `0${n}` : `${n}`);
    const p3 = (n: number): string => (n < 10 ? `00${n}` : (n < 100 ? `0${n}` : `${n}`));
    const stamp: string = `${p2(d.getHours())}-${p2(d.getMinutes())}-${p2(d.getSeconds())}-${p3(d.getMilliseconds())}`;
    return `${ctx.filesDir}/segments/${day}/${stamp}_${epoch}_${idx}.wav`;
  }

  /** 由转写 id（day_startMs_index）找回分段 WAV 路径；找不到返回空串。 */
  static segPath(ctx: common.Context, day: string, id: string): string {
    const dir: string = `${ctx.filesDir}/segments/${day}`;
    if (!fileIo.accessSync(dir)) {
      return '';
    }
    const parts: string[] = id.split('_');
    if (parts.length < 3) {
      return '';
    }
    const suffix: string = `_${parts[parts.length - 2]}_${parts[parts.length - 1]}.wav`;
    const names: string[] = fileIo.listFileSync(dir);
    for (let i = 0; i < names.length; i++) {
      if (names[i].endsWith(suffix)) {
        return `${dir}/${names[i]}`;
      }
    }
    return '';
  }

  /** 标注 + 入声纹库。返回 "added/total/top"，失败返回空串。
   *  传 clipStart/clipEnd 时只取该时间范围入库（历史长段拆句标注用）。 */
  static mark(ctx: common.Context, day: string, id: string, name: string,
    clipStart: number = -1, clipEnd: number = -1, force: boolean = false): string {
    let stat: string = '0:0:0';
    const clipKey: string = force && clipStart >= 0 && clipEnd > clipStart
      ? `${id}@${clipStart.toFixed(2)}-${clipEnd.toFixed(2)}` : id;
    if (name !== '') {
      const hash: number = id.indexOf('#');
      const baseId: string = hash >= 0 ? id.substring(0, hash) : id;
      const p: string = Labels.segPath(ctx, day, baseId);
      if (p === '') {
        log('label_seg_missing', id);
        return '';
      }
      // 同一段重复标同一人不再重复入库（避免模板被同一段刷爆）
      if (!Labels.enrolled(ctx, clipKey, name)) {
        const rng: number[] = Labels.rangeOf(ctx, day, id);
        if (!force && rng.length === 3 && rng[2] === 1) {
          log('label_overlap_refuse', `${id}:${name}`);
          return '';
        }
        let pcm: Float32Array = Voiceprint.readWav(p);
        if (clipStart >= 0 && clipEnd > clipStart && pcm.length > 0) {
          const a: number = Math.max(0, Math.round(clipStart * 16000));
          const b: number = Math.min(pcm.length, Math.round(clipEnd * 16000));
          if (b - a >= 8000) {
            pcm = pcm.slice(a, b);
          }
        } else if (rng.length >= 2 && pcm.length > 0) {
          const a: number = Math.max(0, Math.round(rng[0] * 16000));
          const b: number = Math.min(pcm.length, Math.round(rng[1] * 16000));
          if (b - a >= 8000) {
            pcm = pcm.slice(a, b);
          }
        }
        if (pcm.length < 8000) {
          log('label_seg_short', `${id}:${pcm.length}`);
          return '';
        }
        // 人工标注是 ground truth：即使与现有模板相似度偏低也收下，避免坏模板把真样本挡在门外。
        stat = Voiceprint.addTemplate(ctx, name, pcm, true);
        if (stat !== '0:0:0') {
          Labels.addEnrolled(ctx, clipKey, name);
        }
      } else {
        log('label_already', `${id}:${name}`);
        stat = `0:${Voiceprint.count(name)}:1.000`;
      }
    }
    const ok: boolean = Labels.setSpeaker(ctx, day, id, name);
    log('label_mark', `${id}:${name === '' ? 'unknown' : name}:${stat}:${ok}`);
    return ok ? stat : '';
  }

  /** 取这条转写对应音频的时间范围（秒，[start,end]）与重叠标记：[start,end,overlap]。 */
  private static rangeOf(ctx: common.Context, day: string, id: string): number[] {
    const path: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    if (!fileIo.accessSync(path)) {
      return [];
    }
    try {
      const text: string = fileIo.readTextSync(path);
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        const obj: Record<string, Object> = JSON.parse(s) as Record<string, Object>;
        if (`${obj.id}` !== id) {
          continue;
        }
        const overlap: number = obj.overlap === true ? 1 : 0;
        const segs: Object[] = JSON.parse(`${obj.segments}`) as Object[];
        if (segs.length === 0) {
          return [];
        }
        const first: Record<string, Object> = segs[0] as Record<string, Object>;
        return [Number(first.start), Number(first.end), overlap];
      }
    } catch (e) {
      log('label_range_error', `${e}`);
    }
    return [];
  }

  private static enrollPath(ctx: common.Context): string {
    return `${ctx.filesDir}/voiceprint/enrolled.json`;
  }

  private static enrolled(ctx: common.Context, id: string, name: string): boolean {
    const p: string = Labels.enrollPath(ctx);
    if (!fileIo.accessSync(p)) {
      return false;
    }
    try {
      const text: string = fileIo.readTextSync(p);
      const list: string[] = JSON.parse(text) as string[];
      return list.indexOf(`${id}|${name}`) >= 0;
    } catch (e) {
      return false;
    }
  }

  private static addEnrolled(ctx: common.Context, id: string, name: string): void {
    try {
      const p: string = Labels.enrollPath(ctx);
      let list: string[] = [];
      if (fileIo.accessSync(p)) {
        list = JSON.parse(fileIo.readTextSync(p)) as string[];
      }
      list.push(`${id}|${name}`);
      const f: fileIo.File = fileIo.openSync(p,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(list));
      fileIo.closeSync(f);
    } catch (e) {
      log('label_enrolled_error', `${e}`);
    }
  }

  private static setSpeaker(ctx: common.Context, day: string, id: string, name: string): boolean {
    const path: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    if (!fileIo.accessSync(path)) {
      return false;
    }
    try {
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const st = fileIo.statSync(path);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const lines: string[] = text.split('\n');
      const hash: number = id.indexOf('#');
      const baseId: string = hash >= 0 ? id.substring(0, hash) : id;
      let groupTag: string = '';
      const rows: Record<string, Object>[] = [];
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        const obj: Record<string, Object> = JSON.parse(s) as Record<string, Object>;
        rows.push(obj);
        if (`${obj.id}` === id && obj.spkTag !== undefined) {
          groupTag = `${obj.spkTag}`;
        }
      }
      // 同一段里同一个人（同 spkTag）的多句一起改，和原版「整组标人」一致
      let hit: boolean = false;
      const out: string[] = [];
      for (let i = 0; i < rows.length; i++) {
        const obj: Record<string, Object> = rows[i];
        const rid: string = `${obj.id}`;
        const rhash: number = rid.indexOf('#');
        const rbase: string = rhash >= 0 ? rid.substring(0, rhash) : rid;
        const sameGroup: boolean = groupTag !== '' && rbase === baseId && obj.spkTag !== undefined &&
          `${obj.spkTag}` === groupTag;
        if (rid === id || sameGroup) {
          obj.spkName = name;
          // 清空（name 为空）要顺手把「人工」标记撤掉，否则界面上留着人工徽章却没名字。
          obj.spkManual = name !== '';
          hit = true;
        }
        out.push(JSON.stringify(obj));
      }
      if (!hit) {
        return false;
      }
      const w: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(w.fd, `${out.join('\n')}\n`);
      fileIo.closeSync(w);
      return true;
    } catch (e) {
      log('label_write_error', `${e}`);
      return false;
    }
  }

  /** 今日/指定日的转写条数，用于页面提示。 */
  static dayDir(ctx: common.Context, day: string): string {
    return `${ctx.filesDir}/transcripts/${day}.jsonl`;
  }
}
