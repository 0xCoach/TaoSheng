/**
 * 判人重算（2026-12-13 新增）。
 *
 * 为什么需要它：说话人结论以前是“一次写入、永久沿用”。一旦某天的档案被带偏
 * （12-13 那条 198 窗 / 43.7 分钟的“垃圾桶”档案把电视声和老婆混在一起），
 * 转写文件里就全是错名字，改代码也救不回来——只能重算。
 *
 * 重算不重跑 diar（分人结论 spkTag 已经在行里），只按 spkTag 分组重提声纹向量，
 * 再走一遍新的档案逻辑（已命名档案 0.58 门槛、满额冻结命名）。
 * 判人会读 wav、做嵌入，必须放 worker；这里是给 worker 调的实现。
 */
import { Context } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Voiceprint } from './Voiceprint';
import { SpeakerProfile, ProfileAssign, ProfileName } from './SpeakerProfile';
import { TranscriptRow } from './SegmentStore';
import { Attribution } from './Attribution';
import { MediaRange } from './MediaGuard';
import { dumpChunked } from './HilogDump';

const RATE: number = 16000;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface RejudgeStat {
  ok: boolean;
  segs: number;
  rows: number;
  named: number;
  ms: number;
  err: string;
}

interface BaseGroup {
  base: string;
  startMs: number;
  rows: TranscriptRow[];
}

/**
 * 多日重算进度（#160）。重算在 worker 内同步跑，历史上遍历到某一天会整段占住、
 * 页面只看到“转圈不回包”，无法判断是真在算还是卡在某个坏 wav / 原生嵌入。
 * 每个关键阶段开始前把当前位置覆盖写到 files/rejudge_progress.json；
 * 一旦卡死被强停，最后一次落盘的 day/base/stage 就是元凶。进度 IO 全部吞异常，
 * 绝不能影响判人结果与写回。
 */
export interface RejudgeProgress {
  phase: string;
  updatedAt: number;
  span?: number;
  dayCount?: number;
  doneDays?: number;
  dayIndex?: number;
  day?: string;
  groupCount?: number;
  groupIndex?: number;
  base?: string;
  /** 当前切片时长（秒），readWav 成功后写入；异常巨大的 wav 会在这里暴露。 */
  pcmSec?: number;
  /** 当前说话人分组送进嵌入的有效语音毫秒数。 */
  rangeMs?: number;
  /** 当前切片内的说话人分组数。 */
  tags?: number;
  /** read=读 wav；split=按句切区间/拼接；embed=提声纹向量；resolve=收尾裁决；write=写回。 */
  stage?: string;
  rows?: number;
  named?: number;
  err?: string;
}

export class Rejudge {
  private static prog: RejudgeProgress = { phase: 'idle', updatedAt: 0 };

  private static progressPath(ctx: Context): string {
    return `${ctx.filesDir}/rejudge_progress.json`;
  }

  /** 覆盖落盘当前进度；任何 IO 异常都吞掉，进度只是诊断旁路。 */
  private static flushProgress(ctx: Context): void {
    try {
      Rejudge.prog.updatedAt = Date.now();
      const f: fileIo.File = fileIo.openSync(Rejudge.progressPath(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(Rejudge.prog));
      fileIo.closeSync(f);
    } catch (e) {
      // 进度写不进去不影响重算主流程。
    }
  }

  /**
   * 行 id 是 `2026-12-13_<startMs>_<index>`，切片文件名是 `HH-MM-SS-ms_<startMs>_<index>.wav`。
   * 两者只有「最后两段」一致，所以按 `<startMs>_<index>` 建索引。
   */
  private static suffixOf(id: string): string {
    // 按 turn 切出来的行带 `#n`（如 `2026-12-13_1797135024442_14#4`），文件名没有这一段。
    const hash: number = id.indexOf('#');
    const base: string = hash > 0 ? id.substring(0, hash) : id;
    const p: string[] = base.split('_');
    if (p.length < 2) {
      return '';
    }
    return `${p[p.length - 2]}_${p[p.length - 1]}`;
  }

  private static startOfSuffix(suffix: string): number {
    const i: number = suffix.indexOf('_');
    const v: number = i > 0 ? Number(suffix.substring(0, i)) : Number(suffix);
    return Number.isNaN(v) ? 0 : v;
  }

  static run(ctx: Context, days: number = 1): RejudgeStat {
    const t0: number = Date.now();
    const span: number = days >= 1 && days <= 30 ? days : 1;
    const out: RejudgeStat = { ok: false, segs: 0, rows: 0, named: 0, ms: 0, err: '' };
    const keys: string[] = Rejudge.dayKeys(span);
    let anyOk: boolean = false;
    Rejudge.prog = {
      phase: 'run', updatedAt: t0, span: span, dayCount: keys.length, doneDays: 0,
      rows: 0, named: 0, stage: 'scan',
    };
    Rejudge.flushProgress(ctx);
    for (let k = 0; k < keys.length; k++) {
      const day: string = keys[k];
      const p: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
      Rejudge.prog.phase = 'day';
      Rejudge.prog.dayIndex = k + 1;
      Rejudge.prog.day = day;
      Rejudge.prog.groupIndex = 0;
      Rejudge.prog.groupCount = 0;
      Rejudge.prog.stage = 'scan';
      Rejudge.prog.base = '';
      Rejudge.flushProgress(ctx);
      if (!fileIo.accessSync(p)) {
        continue;
      }
      const st: RejudgeStat = Rejudge.runDay(ctx, day);
      out.segs += st.segs;
      out.rows += st.rows;
      out.named += st.named;
      out.ms += st.ms;
      Rejudge.prog.doneDays = (Rejudge.prog.doneDays ?? 0) + 1;
      Rejudge.prog.rows = out.rows;
      Rejudge.prog.named = out.named;
      if (st.ok) {
        anyOk = true;
      } else if (out.err === '') {
        out.err = st.err;
      }
      Rejudge.flushProgress(ctx);
    }
    out.ok = anyOk;
    out.ms = Date.now() - t0;
    Rejudge.prog.phase = out.ok ? 'done' : 'error';
    Rejudge.prog.stage = 'done';
    Rejudge.prog.rows = out.rows;
    Rejudge.prog.named = out.named;
    Rejudge.prog.err = out.err;
    Rejudge.flushProgress(ctx);
    // 沙箱进度文件 hdc 直读被拒，终态进度分块回放 hilog；卡死时看最后一条 rejudge_g_start 定位在算哪一组。
    dumpChunked('rejudge_progress', JSON.stringify(Rejudge.prog));
    log('rejudge_run', `${span}days:${keys.length}:ok${anyOk ? 1 : 0}:row${out.rows}:named${out.named}`);
    return out;
  }

  private static dayKeys(span: number): string[] {
    const out: string[] = [];
    const p2: (n: number) => string = (n: number) => n < 10 ? `0${n}` : `${n}`;
    for (let off = 0; off < span; off++) {
      const d: Date = new Date(Date.now() - off * 86400000);
      out.push(`${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())}`);
    }
    return out;
  }

  /** 人工标注（spkManual=true）的行是 ground truth，重算时原样保留，不参与判人、不被清名。 */
  private static manualOf(r: TranscriptRow): boolean {
    return r.spkManual === true;
  }

  private static runDay(ctx: Context, day: string): RejudgeStat {
    const t0: number = Date.now();
    const out: RejudgeStat = { ok: false, segs: 0, rows: 0, named: 0, ms: 0, err: '' };
    const path: string = `${ctx.filesDir}/transcripts/${day}.jsonl`;
    if (!fileIo.accessSync(path)) {
      out.err = 'no_transcript';
      return out;
    }
    // 判人依赖声纹引擎与模板库。重算是独立入口，不能假设主流程已经初始化过它，
    // 否则 tryName 会因为 ready=false 静默放弃命名，整天名字被清空（2026-12-13 实测）。
    if (!Voiceprint.load(ctx)) {
      out.err = 'voiceprint_not_ready';
      return out;
    }
    let rows: TranscriptRow[] = [];
    try {
      const text: string = fileIo.readTextSync(path);
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s === '') {
          continue;
        }
        rows.push(JSON.parse(s) as TranscriptRow);
      }
    } catch (e) {
      out.err = `read:${e}`;
      return out;
    }
    if (rows.length === 0) {
      out.err = 'empty';
      return out;
    }
    // 从头算：清掉当天既有档案（含被污染的整条链），让新门槛重新决定谁能被命名。
    SpeakerProfile.load(ctx);
    SpeakerProfile.rows = SpeakerProfile.rows.filter((r) => r.day !== day);
    log('rejudge_reset', `${day}:${rows.length}`);

    // 按切片文件索引：suffix(<startMs>_<index>) → 文件名。
    const dir: string = `${ctx.filesDir}/segments/${day}`;
    const files: Map<string, string> = new Map<string, string>();
    try {
      if (fileIo.accessSync(dir)) {
        const names: string[] = fileIo.listFileSync(dir);
        for (let i = 0; i < names.length; i++) {
          const n: string = names[i];
          if (!n.endsWith('.wav')) {
            continue;
          }
          files.set(Rejudge.suffixOf(n.substring(0, n.length - 4)), n);
        }
      }
    } catch (e) {
      log('rejudge_list_error', `${e}`);
    }

    // 按切片分组，避免同一段音频反复读盘。
    const groups: BaseGroup[] = [];
    const byBase: Map<string, BaseGroup> = new Map<string, BaseGroup>();
    for (let i = 0; i < rows.length; i++) {
      const suffix: string = Rejudge.suffixOf(rows[i].id);
      const file: string | undefined = files.get(suffix);
      if (file === undefined) {
        continue;
      }
      const b: string = file.substring(0, file.length - 4);
      let g: BaseGroup | undefined = byBase.get(b);
      if (g === undefined) {
        g = { base: b, startMs: Rejudge.startOfSuffix(suffix), rows: [] };
        byBase.set(b, g);
        groups.push(g);
      }
      g.rows.push(rows[i]);
    }
    log('rejudge_groups', `${files.size}:${groups.length}`);

    // 判人的输入必须是「可能是屋里人说的话」。电视/音箱连播那段整段先剔掉：
    // 它会把档案质心带走（12-13 那条 116 窗的档案 27 分钟里大半是电视，
    // 结果与任何真人都匹配不到 0.55，全天一个名字都定不下来）。
    const media: MediaRange[] = Attribution.dutyBlocks(rows);
    let mediaRows: number = 0;
    for (let i = 0; i < rows.length; i++) {
      if (Attribution.inRanges(rows[i].startMs, media)) {
        mediaRows++;
      }
    }
    log('rejudge_media', `${media.length}blocks:${mediaRows}rows`);

    let named: number = 0;
    // 先只记「这一组属于哪个档案」，名字等全部算完再统一裁决定一次（见 SpeakerProfile.resolve）。
    const owner: Map<string, string> = new Map<string, string>();
    Rejudge.prog.groupCount = groups.length;
    for (let gi = 0; gi < groups.length; gi++) {
      const g: BaseGroup = groups[gi];
      const gt0: number = Date.now();
      Rejudge.prog.phase = 'group';
      Rejudge.prog.groupIndex = gi + 1;
      Rejudge.prog.base = g.base;
      Rejudge.prog.stage = 'read';
      Rejudge.prog.pcmSec = 0;
      Rejudge.prog.rangeMs = 0;
      Rejudge.prog.tags = 0;
      Rejudge.flushProgress(ctx);
      // 组起点：若卡在本组读 wav / 嵌入，hilog 最后一条 g_start 就是元凶，不用翻进度文件。
      log('rejudge_g_start', `${day}:${gi + 1}/${groups.length}:${g.base}`);
      const wav: string = `${ctx.filesDir}/segments/${day}/${g.base}.wav`;
      if (!fileIo.accessSync(wav)) {
        continue;
      }
      let pcm: Float32Array;
      try {
        pcm = Voiceprint.readWav(wav);
      } catch (e) {
        // 坏 wav 不再静默：进度停在 read，hilog 留下文件名与原因（#160）。
        log('rejudge_read_fail', `${g.base}:${e}`);
        continue;
      }
      if (pcm.length === 0) {
        continue;
      }
      const pcmSec: number = Math.round(pcm.length / RATE);
      Rejudge.prog.pcmSec = pcmSec;
      Rejudge.prog.stage = 'split';
      Rejudge.flushProgress(ctx);
      out.segs++;
      // 同一段里按 diar 标签分组：同组是一个人，组间必不同人（used 互斥）。
      const tags: string[] = [];
      const tagRows: TranscriptRow[][] = [];
      for (let i = 0; i < g.rows.length; i++) {
        const r: TranscriptRow = g.rows[i];
        if (Rejudge.manualOf(r)) {
          // 人工标注是 ground truth：不进判人档案，收尾也原样保留。
          continue;
        }
        if (Attribution.inRanges(r.startMs, media)) {
          // 媒体段不参与判人：它的音色会被并进某个家人的档案，把质心带走。
          continue;
        }
        const tag: string = (r.spkTag === undefined || r.spkTag === '') ? `s${i}` : `${r.spkTag}`;
        let ti: number = tags.indexOf(tag);
        if (ti < 0) {
          tags.push(tag);
          tagRows.push([]);
          ti = tags.length - 1;
        }
        tagRows[ti].push(r);
      }
      const used: string[] = [];
      Rejudge.prog.tags = tags.length;
      for (let ti = 0; ti < tags.length; ti++) {
        const list: TranscriptRow[] = tagRows[ti];
        const ranges: number[][] = [];
        let ms: number = 0;
        for (let i = 0; i < list.length; i++) {
          const r: TranscriptRow = list[i];
          const a: number = Math.max(0, Math.round((r.startMs - g.startMs) * RATE / 1000));
          const b: number = Math.min(pcm.length, a + Math.max(1, Math.round(r.durMs * RATE / 1000)));
          if (b - a < RATE * 0.5) {
            continue;
          }
          ranges.push([a, b]);
          ms += Math.round((b - a) * 1000 / RATE);
        }
        if (ranges.length === 0) {
          continue;
        }
        let vec: Float32Array = new Float32Array(0);
        try {
          // 卡在原生嵌入时，进度文件停在 embed 并带着该组有效语音时长（#160）。
          Rejudge.prog.stage = 'embed';
          Rejudge.prog.rangeMs = ms;
          Rejudge.flushProgress(ctx);
          vec = Voiceprint.embedRanges(pcm, ranges);
        } catch (e) {
          log('rejudge_embed_fail', `${g.base}:${ti}:${e}`);
          continue;
        }
        const as: ProfileAssign = SpeakerProfile.assign(day, vec, ms, used);
        if (as.id !== '') {
          used.push(as.id);
        }
        for (let i = 0; i < list.length; i++) {
          owner.set(list[i].id, as.id);
        }
      }
      log('rejudge_g', `${day}:${gi + 1}/${groups.length}:${g.base}:${pcmSec}s:${Date.now() - gt0}ms`);
    }

    // 收尾：同一天同名档案只留 peak 最高的一条，再把最终名字落到行上。
    Rejudge.prog.stage = 'resolve';
    Rejudge.flushProgress(ctx);
    const names: Map<string, ProfileName> = SpeakerProfile.resolve(day);
    let uncovered: number = 0;
    let cleared: number = 0;
    for (let i = 0; i < rows.length; i++) {
      if (Rejudge.manualOf(rows[i])) {
        // 人工标注原样保留：不参与收尾裁决，也不被清名。
        continue;
      }
      const id: string | undefined = owner.get(rows[i].id);
      if (id === undefined) {
        // 没覆盖到（音频缺失/过短）：档案已重建，旧行引用的结论一律作废，
        // 否则会留下“档案早就没名字了、行里还写着老婆”的脏数据。
        uncovered++;
        let pid: string = '';
        const rawPid: string | undefined = rows[i].spkProfile;
        if (rawPid !== undefined && rawPid !== null) {
          pid = rawPid;
        }
        const old: ProfileName | undefined = pid === '' ? undefined : names.get(pid);
        if (old === undefined || old.name === '') {
          if (rows[i].spkName !== '' || rows[i].spkScore !== 0) {
            cleared++;
          }
          rows[i].spkName = '';
          rows[i].spkScore = 0;
        }
        continue;
      }
      const pn: ProfileName | undefined = names.get(id);
      rows[i].spkProfile = id;
      rows[i].spkName = pn === undefined ? '' : pn.name;
      rows[i].spkScore = pn === undefined ? 0 : pn.score;
      if (rows[i].spkName !== '') {
        named++;
      }
    }
    log('rejudge_cover', `${rows.length}:${uncovered}:${cleared}`);

    // 写回（先备份）。只动 spkName/spkScore/spkProfile，文字与时间一律不碰。
    Rejudge.prog.stage = 'write';
    Rejudge.flushProgress(ctx);
    try {
      fileIo.copyFileSync(path, `${path}.rejudge.bak`);
      const w: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      const outLines: string[] = [];
      for (let i = 0; i < rows.length; i++) {
        outLines.push(JSON.stringify(rows[i]));
      }
      fileIo.writeSync(w.fd, `${outLines.join('\n')}\n`);
      fileIo.closeSync(w);
      SpeakerProfile.save(ctx);
      out.ok = true;
    } catch (e) {
      out.err = `write:${e}`;
      return out;
    }
    out.rows = rows.length;
    out.named = named;
    out.ms = Date.now() - t0;
    log('rejudge_done', `${day}:${out.segs}seg:${out.rows}row:named${named}:${out.ms}ms`);
    return out;
  }
}
