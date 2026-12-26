/**
 * 会话级说话人档案（2026-12-12 声纹返工的核心机制）。
 *
 * 为什么不再逐句卡阈值：
 *  - 一句 2~4s 的音频在饭桌/车里混着另一个人与噪声，Cam++ 向量本身就抖，
 *    单句 0.34 是物理事实，把阈值从 0.56 降到 0.40 只会把别人认成本人（打补丁）。
 *  - 但同一个人在一场对话里说了几百个 3s 窗，噪声是零均值、身份是固定分量，
 *    把窗向量平均后信噪比按 √N 提升：饭桌上 0.34 的单窗，几十分钟后质心能到 0.6+。
 * 所以判人的单位不该是“句子”，而该是“这场对话里有几个声音”。流程：
 *   1) diar 分出的每个 turn 组 → 组内 3s 窗向量均值 → 一个候选向量；
 *   2) 和当天已有档案质心比：够像就并入（质心滚动更新），不够像就开新档案；
 *   3) 档案攒够 3 个窗才去和注册库比一次，达标就整档命名；
 *   4) 句子继承所属档案的名字，重叠句也给名字（重叠只标记，不再等于“无名”）。
 * 档案落盘 profiles.json，标注页按档案名回显，历史行不用重写转写文件。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Voiceprint, VpBest } from './Voiceprint';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export interface ProfileRow {
  id: string;
  day: string;
  /** 质心（192 维，已归一化）。 */
  cen: number[];
  /** 累计并入的窗向量个数。 */
  n: number;
  /** 累计语音毫秒。 */
  ms: number;
  name: string;
  score: number;
  second: string;
  secondScore: number;
  /** 质心是否已经回灌成注册模板（每个档案只做一次，避免自我强化失控）。 */
  seeded?: boolean;
  /** 档案内的紧致度累计（每并入一个窗，累加它与质心的相似度）。质心被杂音带跑时这里会掉下来。 */
  simSum?: number;
  /** 历史最高命名分。互斥裁决用它，避免“清空成 0 又被抢回来”的来回擦。 */
  peak?: number;
  /** 满额后新建的溢出档案：只做归类，永远不许命名（防止“垃圾桶”被叫成某个家人）。 */
  locked?: boolean;
  t0: number;
  t1: number;
}

interface ProfileFile {
  rows: ProfileRow[];
}

export interface ProfileAssign {
  id: string;
  /** 与最像档案质心的相似度（新开档案时为 -1）。 */
  sim: number;
  name: string;
  score: number;
  fresh: boolean;
}

export interface ProfileName {
  name: string;
  score: number;
}

export class SpeakerProfile {
  static rows: ProfileRow[] = [];
  static loaded: boolean = false;
  /** 回灌模板时写盘要用；只有 load 过才可能发生回灌。 */
  static ctx: common.Context | undefined = undefined;
  /**
   * 一天最多几个「可命名」档案。12-13 复盘：原来是 6，满了以后新音源被强制并入最像的档案，
   * 形成一条 198 窗/43.7 分钟的“垃圾桶”档案，被命名成老婆并回灌模板——电视声就是这样
   * 变成“老婆说的”。上限本身没错，错在“满了就硬塞”。
   */
  static readonly MAX_PER_DAY: number = 6;
  /** 档案样本少时合并门槛高（怕把两个人并成一个），攒够 4 个窗后放宽。 */
  static readonly MERGE_STRONG: number = 0.50;
  static readonly MERGE_SOFT: number = 0.40;
  /** 并入**已命名**档案的单独门槛：这里每多收一段外部声音，都会变成“老婆说”的记忆。 */
  static readonly MERGE_NAMED: number = 0.58;
  /** 弱合并必须「明显最像」：领先第二名 0.08，否则宁可不并（误认比不认更伤人）。 */
  static readonly MERGE_MARGIN: number = 0.08;
  /** 回灌注册模板要求档案足够紧致：窗向量与质心平均相似度 ≥ 0.50，杂音堆起来的档案达不到。 */
  static readonly PURE_SIM: number = 0.50;
  /** 至少 3 个 3s 窗（≈9s 语音）才允许命名，避免两三秒噪声定人。 */
  static readonly NAME_MIN_N: number = 3;
  /** 强证据：绝对分 ≥0.55 且领先 ≥0.20。12-13 重算实测：真「我」0.573/m0.216、真「老婆」0.702/m0.393
   * 都能过；被电视带偏的那条 0.52–0.54/m0.23 过不去——错认比不认伤人，所以门槛按「宁可少认」定。 */
  static readonly NAME_STRONG: number = 0.55;
  static readonly NAME_MARGIN: number = 0.20;
  /** 档案攒够 6 个窗（≈18s 语音）才允许把质心回灌成模板。 */
  static readonly SEED_MIN_N: number = 6;
  /** 质心更新的权重上限：太老的样本不该永远压住新样本。 */
  static readonly WEIGHT_CAP: number = 30;
  static readonly KEEP_DAYS: number = 7;

  /**
   * 收尾裁决：一天算完之后，同名的档案只留 peak 最高的一条，返回「档案 id → 名字」。
   *
   * 为什么必须收尾而不能边算边定名：12-13 重算实测，P6 在处理早期被命名成「老婆」，
   * 后面它被更强的档案顶掉、名字清空，但已经写进转写行的「老婆」不会回滚——
   * 电视段 57 行就这么带着错名字进了整理。名字只能在全部结论出来后定一次。
   */
  static resolve(day: string): Map<string, ProfileName> {
    // 流式命名只是中间态：档案每并入一个窗，质心都在变，早期不成熟的质心会给出错误的结论。
    // 结算时把当天的名字全部清空，用「最终质心」一次性重评，再走互斥。
    for (let i = 0; i < SpeakerProfile.rows.length; i++) {
      const r: ProfileRow = SpeakerProfile.rows[i];
      if (r.day === day) {
        r.name = '';
        r.score = 0;
        r.second = '';
        r.secondScore = 0;
      }
    }
    for (let i = 0; i < SpeakerProfile.rows.length; i++) {
      const r: ProfileRow = SpeakerProfile.rows[i];
      if (r.day === day) {
        SpeakerProfile.tryName(r);
      }
    }
    const byName: Map<string, ProfileRow[]> = new Map<string, ProfileRow[]>();
    for (let i = 0; i < SpeakerProfile.rows.length; i++) {
      const r: ProfileRow = SpeakerProfile.rows[i];
      if (r.day !== day || r.name === '') {
        continue;
      }
      let list: ProfileRow[] | undefined = byName.get(r.name);
      if (list === undefined) {
        list = [];
        byName.set(r.name, list);
      }
      list.push(r);
    }
    byName.forEach((list: ProfileRow[]) => {
      list.sort((a: ProfileRow, b: ProfileRow) => {
        const pa: number = a.peak === undefined ? a.score : a.peak;
        const pb: number = b.peak === undefined ? b.score : b.peak;
        return pb - pa;
      });
      for (let i = 1; i < list.length; i++) {
        log('spk_profile_resolve', `${day}:${list[i].id}:drop:${list[i].name}`);
        list[i].name = '';
        list[i].score = 0;
      }
    });
    const out: Map<string, ProfileName> = new Map<string, ProfileName>();
    for (let i = 0; i < SpeakerProfile.rows.length; i++) {
      const r: ProfileRow = SpeakerProfile.rows[i];
      if (r.day !== day) {
        continue;
      }
      out.set(r.id, { name: r.name, score: r.score });
    }
    return out;
  }

  static path(ctx: common.Context): string {
    return `${ctx.filesDir}/voiceprint/profiles.json`;
  }

  static load(ctx: common.Context): void {
    if (SpeakerProfile.loaded) {
      return;
    }
    SpeakerProfile.loaded = true;
    SpeakerProfile.ctx = ctx;
    const p: string = SpeakerProfile.path(ctx);
    if (!fileIo.accessSync(p)) {
      return;
    }
    try {
      const text: string = fileIo.readTextSync(p);
      const pf: ProfileFile = JSON.parse(text) as ProfileFile;
      const rows: ProfileRow[] = pf.rows === undefined ? [] : pf.rows;
      const keep: ProfileRow[] = [];
      const cutoff: number = Date.now() - SpeakerProfile.KEEP_DAYS * 86400000;
      for (let i = 0; i < rows.length; i++) {
        const r: ProfileRow = rows[i];
        if (r.t1 >= cutoff && r.cen !== undefined && r.cen.length > 0) {
          keep.push(r);
        }
      }
      SpeakerProfile.rows = keep;
      log('spk_profile_load', `${keep.length}`);
    } catch (e) {
      log('spk_profile_load_error', `${e}`);
    }
  }

  static profileName(day: string, id: string): string {
    if (id === '') {
      return '';
    }
    for (let i = 0; i < SpeakerProfile.rows.length; i++) {
      const r: ProfileRow = SpeakerProfile.rows[i];
      if (r.day === day && r.id === id) {
        return r.name;
      }
    }
    return '';
  }

  /**
   * 把一个候选向量并入当天档案；返回所属档案与当前名字。
   * v 必须是 Voiceprint 归一化过的 3s 窗均值，长度 0 表示这段没有可用语音。
   * avoid：同一段音频里已经被别的说话人组占用的档案 id——diar 已经说明它们是不同的人，
   * 声纹再像也不许并进去（这是 diar 提供的硬约束，比余弦阈值可靠）。
   */
  static assign(day: string, v: Float32Array, ms: number, avoid: string[] = []): ProfileAssign {
    const out: ProfileAssign = { id: '', sim: -1, name: '', score: 0, fresh: false };
    if (v.length === 0) {
      return out;
    }
    let best: ProfileRow | undefined = undefined;
    let bestSim: number = -1;
    let secondSim: number = -1;
    let count: number = 0;
    for (let i = 0; i < SpeakerProfile.rows.length; i++) {
      const r: ProfileRow = SpeakerProfile.rows[i];
      if (r.day !== day) {
        continue;
      }
      count++;
      if (avoid.indexOf(r.id) >= 0) {
        continue;
      }
      const s: number = Voiceprint.sim(v, new Float32Array(r.cen));
      if (s > bestSim) {
        secondSim = bestSim;
        bestSim = s;
        best = r;
      } else if (s > secondSim) {
        secondSim = s;
      }
    }
    // 同人窗相似度在这个声学域里中位只有 0.43（真机晚餐 144 窗实测），
    // 所以 0.50 算强命中，0.40 必须「明显最像」，否则开新档案。
    // 已命名的档案（我/老婆）另外加严：并进去的每一段都会被记成“他说的话”。
    const namedBest: boolean = best !== undefined && best.name !== '' && best.locked !== true;
    let merge: boolean = false;
    if (best !== undefined) {
      if (namedBest) {
        merge = bestSim >= SpeakerProfile.MERGE_NAMED;
      } else {
        // 未命名/冻结档案：普通门槛并入，只是它永远不会有名字。
        merge = bestSim >= SpeakerProfile.MERGE_STRONG ||
          (bestSim >= SpeakerProfile.MERGE_SOFT && (bestSim - secondSim) >= SpeakerProfile.MERGE_MARGIN);
      }
    }
    let row: ProfileRow;
    if (best !== undefined && merge) {
      SpeakerProfile.merge(best, v, ms, bestSim);
      row = best;
    } else {
      // 满额也不再硬塞进已命名档案：改塞进「冻结档案」（只归类、永不命名）。
      // 冻结档案之间的归并不设门槛——它们叫不出名字，收敛错也不会污染记忆。
      let frozen: ProfileRow | undefined = undefined;
      let frozenSim: number = -1;
      for (let i = 0; i < SpeakerProfile.rows.length; i++) {
        const f: ProfileRow = SpeakerProfile.rows[i];
        if (f.day !== day || f.locked !== true || avoid.indexOf(f.id) >= 0) {
          continue;
        }
        const s: number = Voiceprint.sim(v, new Float32Array(f.cen));
        if (s > frozenSim) {
          frozenSim = s;
          frozen = f;
        }
      }
      if (frozen !== undefined) {
        SpeakerProfile.merge(frozen, v, ms, frozenSim);
        row = frozen;
      } else {
        row = SpeakerProfile.create(day, v, ms, count);
        out.fresh = true;
      }
    }
    out.id = row.id;
    out.sim = bestSim;
    out.name = row.name;
    out.score = row.score;
    log('spk_profile',
      `${day}:${row.id}:n${row.n}:${(row.ms / 1000).toFixed(1)}s:` +
      `${row.name === '' ? '未知' : row.name}:${row.score.toFixed(3)}:sim${bestSim.toFixed(3)}:${out.fresh ? 1 : 0}`);
    return out;
  }

  private static create(day: string, v: Float32Array, ms: number, count: number): ProfileRow {
    const now: number = Date.now();
    // 超过可命名额的新档案一律冻结命名：它是“未知音源堆”，绝不能变成某个家人的名字。
    const locked: boolean = count >= SpeakerProfile.MAX_PER_DAY;
    const row: ProfileRow = {
      id: locked ? `U${count + 1}` : `P${count + 1}`,
      day: day, cen: Array.from(Voiceprint.norm(v)),
      n: 1, ms: ms, name: '', score: 0, second: '', secondScore: 0,
      simSum: 1, locked: locked, t0: now, t1: now,
    };
    SpeakerProfile.rows.push(row);
    if (locked) {
      log('spk_profile_locked', `${day}:${row.id}:${count}`);
    }
    return row;
  }

  private static merge(row: ProfileRow, v: Float32Array, ms: number, sim: number): void {
    const w: number = Math.min(row.n, SpeakerProfile.WEIGHT_CAP);
    const cur: Float32Array = new Float32Array(row.cen);
    const acc: Float32Array = new Float32Array(cur.length);
    const n: number = Math.min(cur.length, v.length);
    for (let i = 0; i < cur.length; i++) {
      acc[i] = cur[i] * w;
    }
    for (let i = 0; i < n; i++) {
      acc[i] += v[i];
    }
    row.cen = Array.from(Voiceprint.norm(acc));
    row.n += 1;
    row.ms += ms;
    row.simSum = (row.simSum === undefined ? row.n - 1 : row.simSum) + (sim > 0 ? sim : 0);
    row.t1 = Date.now();
    SpeakerProfile.tryName(row);
  }

  /**
   * 档案命名。真机实测（tools/vp_profile_sim.py，30 段晚餐音频、144 个窗）：
   *  - 单窗直比库 top3 中位只有 0.306，整段一次提 0.356——绝对值被麦克风/饭桌噪声整体压低，
   *    拿 0.56 这种绝对门槛必然全灭；
   *  - 但同一个人累到 40 个窗后质心能到 0.523，且第二名只有 0.18。
   * 所以判据改成「绝对分 + 相对领先」双轨：绝对值到 0.45 且领先 0.12 算强证据；
   * 绝对值只有 0.34 但领先 0.15 且是第二名的 2 倍以上，也算（跨麦克风/嘈杂场景）。
   * 另外加两条硬约束：
   *  1) 互斥：同一天两个档案不能同时叫「我」——人的声音只有一个，高的那个留下；
   *  2) 回灌：高置信命名且攒够 6 个窗的质心，作为同域模板写回注册库，
   *     下次打分不再被旧库的麦克风差异压住（这是“越用越准”的正循环，不是自我强化）。
   */
  private static tryName(row: ProfileRow): void {
    if (row.n < SpeakerProfile.NAME_MIN_N || !Voiceprint.ready || row.locked === true) {
      return;
    }
    try {
      const r: VpBest = Voiceprint.matchVec(new Float32Array(row.cen));
      row.second = r.second;
      row.secondScore = r.secondScore;
      const margin: number = r.score - r.secondScore;
      // 每次都留诊断：判人要么命中要么说明为什么没命中，不能静默。
      log('spk_try',
        `${row.day}:${row.id}:n${row.n}:${r.name === '' ? '-' : r.name}:` +
        `${r.score.toFixed(3)}:m${margin.toFixed(3)}:t${SpeakerProfile.tight(row).toFixed(3)}`);
      // 只有强证据能命名。弱证据（绝对分低、只靠相对领先）在 12-13 把一个混了电视声的档案
      // 认成了老婆，代价是整个下午的记忆被污染——错认比不认伤人，这条路直接删掉。
      const hit: boolean = r.name !== '' && r.score >= SpeakerProfile.NAME_STRONG &&
        margin >= SpeakerProfile.NAME_MARGIN && SpeakerProfile.tight(row) >= SpeakerProfile.PURE_SIM;
      if (hit && (row.name === '' || r.score > row.score + 0.03 || row.name !== r.name)) {
        const isNew: boolean = row.name !== r.name;
        row.name = r.name;
        row.score = r.score;
        row.peak = r.score > (row.peak === undefined ? 0 : row.peak) ? r.score : row.peak;
        if (isNew) {
          log('spk_profile_name',
            `${row.day}:${row.id}:${row.name}:${r.score.toFixed(3)}:m${margin.toFixed(3)}:n${row.n}`);
        }
        SpeakerProfile.exclude(row);
        SpeakerProfile.bootstrap(row, margin);
      }
    } catch (e) {
      log('spk_profile_name_error', `${e}`);
    }
  }

  /** 档案紧致度：窗向量与质心的平均相似度。杂音堆（电视不同节目、不同人）会掉到 0.5 以下。 */
  static tight(row: ProfileRow): number {
    if (row.simSum === undefined || row.n <= 0) {
      return 1;
    }
    return row.simSum / row.n;
  }

  /**
   * 互斥：同一天同一个名字只留一条档案。
   * 比较用「历史最高命名分 peak」，不用当前 score——当前分会被清空成 0，
   * 12-13 就是靠这个来回擦：两条档案轮流把自己写回“老婆”，日志刷了几十次。
   */
  private static exclude(keep: ProfileRow): void {
    if (keep.name === '') {
      return;
    }
    const mine: number = keep.peak === undefined ? keep.score : keep.peak;
    for (let i = 0; i < SpeakerProfile.rows.length; i++) {
      const r: ProfileRow = SpeakerProfile.rows[i];
      if (r === keep || r.day !== keep.day || r.name !== keep.name) {
        continue;
      }
      const other: number = r.peak === undefined ? r.score : r.peak;
      if (other > mine) {
        // 别人比它更像：自己让位。peak 保留历史最高，避免下一窗又抢回来。
        keep.name = '';
        keep.score = 0;
        log('spk_profile_conflict', `${keep.day}:${keep.id}->${r.id}:yield`);
        return;
      }
      r.name = '';
      r.score = 0;
      log('spk_profile_conflict', `${r.day}:${r.id}->${keep.id}:drop`);
    }
  }

  /** 高置信档案的质心回灌成注册模板：同一麦克风/同一场景的样本，才能把绝对分拉起来。 */
  private static bootstrap(row: ProfileRow, margin: number): void {
    if (row.seeded === true || row.n < SpeakerProfile.SEED_MIN_N) {
      return;
    }
    if (row.score < SpeakerProfile.NAME_STRONG || margin < SpeakerProfile.NAME_MARGIN) {
      return;
    }
    // 紧致度门槛：档案是“一个人”才配回灌。12-13 那条 198 窗的档案把电视声和老婆混在一起，
    // 回灌后注册模板被带偏，第二天更容易把电视声认成老婆——正反馈污染就从这里开始。
    const tight: number = row.simSum === undefined ? 1 : row.simSum / row.n;
    if (tight < SpeakerProfile.PURE_SIM) {
      log('spk_profile_seed_impure', `${row.day}:${row.id}:${row.name}:${tight.toFixed(3)}`);
      return;
    }
    if (SpeakerProfile.ctx === undefined) {
      return;
    }
    row.seeded = true;
    const ok: boolean = Voiceprint.addVectorTemplate(SpeakerProfile.ctx, row.name,
      new Float32Array(row.cen));
    log('spk_profile_seed', `${row.day}:${row.id}:${row.name}:${ok ? 1 : 0}`);
  }

  static save(ctx: common.Context): void {
    try {
      const dir: string = `${ctx.filesDir}/voiceprint`;
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
      const pf: ProfileFile = { rows: SpeakerProfile.rows };
      const f: fileIo.File = fileIo.openSync(SpeakerProfile.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(pf));
      fileIo.closeSync(f);
    } catch (e) {
      log('spk_profile_save_error', `${e}`);
    }
  }
}
