/**
 * A 层：逐句归属（2026-12-13 新增，T10 / R1 依赖它）。
 *
 * 为什么单独一层：
 *  - 原来只有 MediaGuard 一种判定：整段 15 分钟窗口“像不像连播”，命中就整段不进记忆。
 *    代价是“电视开着、屋里人在聊”这种最常见的家庭场景被整段牺牲——用户 12-13 就撞上了：
 *    15:56–16:11 那 55 行整段被判媒体，里面既有电视节目也有他们自己的对话。
 *  - 反过来，综艺/广播剧里的人声是短句往来，形状跟真人对话一模一样，
 *    只看句长和间隔根本判不出来（11:30 那批“战后天罗国玉魔山”就是这么混进整理的）。
 *
 * 所以归属不能靠“像不像电视”，只能靠“有没有身份”：
 *  1. 本机正在外放（PlaybackStore）→ 一定是机器；
 *  2. 声纹命中屋里注册的人 → 一定是人；
 *  3. 无身份的行，看它有没有“对话链”证据：前后 30 秒内有人在说话（被声纹认出来的），
 *     说明这句是在应答、是被夹在对话里的，算人说的；
 *  4. 媒体段里只有一个档案、几乎不交替、句子还长（中位 ≥8 秒）→ 这是单一音源连播，
 *     哪怕声纹把它贴成了某个人（电视女声被贴成老婆就是这么来的），也不算屋里对话。
 *
 * 判定结果只有两种用途：喂不喂给整理（filed），以及给 T10 提供出处。
 * 不删转写、不删音频——原文里永远能回看，只是不让它进记忆。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { TranscriptRow, SegmentStore } from './SegmentStore';
import { MediaGuard, MediaRange } from './MediaGuard';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 一句的归属结论。 */
export interface AttrLine {
  rowId: string;
  startMs: number;
  durMs: number;
  /** people=屋里人说的；broadcast=机器/外放/连播，不进记忆。 */
  label: string;
  /** 判定理由，便于真机核对（voiceprint / chain / single_profile / local / media）。 */
  why: string;
}

/** 一天的归属结果 + 统计。 */
export interface AttrDay {
  lines: AttrLine[];
  /** 准入的行（按原顺序）。 */
  filed: TranscriptRow[];
  people: number;
  broadcast: number;
  /** 媒体段里靠声纹/对话链救回来的行数——这个数最能说明“混合场景有没有被判死”。 */
  rescued: number;
  ranges: MediaRange[];
}

/** 出处：T10「听原声、看原话」靠这个定位到具体音频段。 */
export interface AttrRef {
  rowId: string;
  startMs: number;
  durMs: number;
  text: string;
  speaker: string;
  /** 该行的 wav 段文件绝对路径；找不到时为空。 */
  audioPath: string;
}

interface RangeStat {
  named: number;
  alt: number;
  medDur: number;
  profiles: string[];
}

export class Attribution {
  /** 对话链半径：前后 30 秒里有人在说话，就认为这句在对话里。 */
  static readonly CHAIN_MS: number = 30000;
  /** 单一音源连播的判据：段内中位句长 ≥8 秒。 */
  static readonly SINGLE_MED_DUR: number = 8000;
  /** 段内至少这么多命名行才谈“交替”，少于此不据此判连播。 */
  static readonly ALT_MIN_NAMED: number = 6;
  /**
   * 外部音箱/闹钟播报的电平特征：手机贴脸说话峰值多在 -20～-8 dBFS，
   * 走到音箱的大音量播报常在 -5 以上。配合“短句 + 没有身份”，判成机器声。
   * 12-13 早 7 点「闹钟时间到了」就是这么一条：本机没在播（助手在另一台手机上），
   * PlaybackStore 抓不到，只能靠电平。
   */
  static readonly LOUD_DB: number = -5;
  static readonly LOUD_MAX_MS: number = 6000;
  /**
   * 未知音源连播块：整块都没声纹身份、跨度 ≥3 分钟、≥10 句、中位句长 ≥8 秒。
   * 12-13 实测：电视综艺那段 15:56–16:13 中位 11 秒、43 分钟没有一次身份交替；
   * 真人说话中位 3–5 秒，且一定会被声纹认出来（或夹在被认出来的句子中间）。
   * 这条判据不依赖 MediaGuard 的 15 分钟窗口，所以窗口判不出来时也能兜住。
   */
  static readonly BLOCK_MIN_MS: number = 180000;
  static readonly BLOCK_MIN_ROWS: number = 10;

  /**
   * 「语音占空比」判媒体块——这是 2026-12-13 用真机数据定下来的主判据。
   *
   * 第一性：电视/音箱是**单向连续输出**，人说话是**有来有回、天然停顿**。
   * 于是「一段时间里有多大比例的时间有人在说话」就是这两者的物理差别，
   * 跟音量、音色、句子长短都无关（那些实测全重叠，见 logs/feat.js）。
   *
   * 12-13 全天 5 分钟桶实测：
   *   电视 11:40–12:10、15:25–16:10 → 覆盖率 46%～90%，平均句长 6～17 秒；
   *   真人 12:20–14:20、18:45–19:00 → 覆盖率 1%～26%，平均句长 2～8 秒。
   * 用 15 分钟滑窗（3 个桶）取平均，40% 与 6 秒两条线把两者干净分开。
   */
  static readonly DUTY_BUCKET_MS: number = 300000;
  static readonly DUTY_WIN: number = 3;
  static readonly DUTY_COV: number = 0.40;
  static readonly DUTY_MED_DUR: number = 6000;
  static readonly DUTY_EDGE_COV: number = 0.25;
  /**
   * 第二条线：占空比稍低但「每句都很长」也算机器。
   * 11:40–11:50 那段直播只有 38% 占空比（主持人在讲解、有停顿），
   * 但平均句长 9.4 秒——真人对话做不到这么长的连续输出。
   * 真人最长的那档（14:00、13:15）句长 8–10 秒但占空比只有 16–18%，到不了 25%。
   */
  static readonly DUTY_LOOSE_COV: number = 0.25;
  static readonly DUTY_LONG_DUR: number = 8000;
  /** 机器播报的重复特征：同一句台词反复出现 ≥3 次（闹钟/提醒/语音助手固定话术）。 */
  static readonly REPEAT_MIN: number = 3;
  static readonly REPEAT_MAX_MS: number = 8000;

  private static median(v: number[]): number {
    if (v.length === 0) {
      return 0;
    }
    const a: number[] = v.slice(0, v.length);
    a.sort((x: number, y: number) => x - y);
    const m: number = Math.floor(a.length / 2);
    return a.length % 2 === 1 ? a[m] : (a[m - 1] + a[m]) / 2;
  }

  /** 有身份：声纹认出了屋里的人；“外放”不算，空也不算。 */
  static named(r: TranscriptRow): boolean {
    return r.spkName !== undefined && r.spkName !== '' && r.spkName !== '外放';
  }

  static inRanges(ms: number, ranges: MediaRange[]): boolean {
    return MediaGuard.isMedia(ms, ranges);
  }

  private static rangeOf(ms: number, ranges: MediaRange[]): MediaRange | undefined {
    for (let i = 0; i < ranges.length; i++) {
      if (ms >= ranges[i].from && ms <= ranges[i].to) {
        return ranges[i];
      }
    }
    return undefined;
  }

  /** 段内统计：命名行数、档案交替次数、中位句长。 */
  private static statOf(rows: TranscriptRow[], rg: MediaRange): RangeStat {
    const named: TranscriptRow[] = [];
    const durs: number[] = [];
    const profiles: string[] = [];
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      if (r.startMs < rg.from || r.startMs > rg.to) {
        continue;
      }
      durs.push(r.durMs > 0 ? r.durMs : 1000);
      if (Attribution.named(r)) {
        named.push(r);
        const key: string = r.spkName;
        if (!profiles.includes(key)) {
          profiles.push(key);
        }
      }
    }
    let alt: number = 0;
    for (let i = 1; i < named.length; i++) {
      if (named[i].spkName !== named[i - 1].spkName) {
        alt++;
      }
    }
    return { named: named.length, alt: alt, medDur: Attribution.median(durs), profiles: profiles };
  }

  /**
   * 找出「未知音源连播块」：一段连续的无身份说话，长、密、句子还长。
   * 这是电视/广播最典型的形状——它不会跟屋里的人交替，也不会被声纹认出来。
   */
  private static unknownBlocks(rows: TranscriptRow[]): Set<string> {
    const ids: Set<string> = new Set<string>();
    let i: number = 0;
    while (i < rows.length) {
      const head: TranscriptRow = rows[i];
      if (Attribution.named(head) || head.spkName === '外放') {
        i++;
        continue;
      }
      const start: number = i;
      const key0: string = head.spkProfile === undefined ? '' : head.spkProfile;
      const durs: number[] = [];
      let j: number = i;
      while (j < rows.length) {
        const x: TranscriptRow = rows[j];
        if (Attribution.named(x) || x.spkName === '外放') {
          break;
        }
        if (j > start) {
          const prev: TranscriptRow = rows[j - 1];
          if (x.startMs - (prev.startMs + prev.durMs) > Attribution.CHAIN_MS) {
            break;
          }
          const kx: string = x.spkProfile === undefined ? '' : x.spkProfile;
          if (key0 !== '' && kx !== '' && kx !== key0) {
            break;
          }
        }
        durs.push(x.durMs > 0 ? x.durMs : 1000);
        j++;
      }
      const last: TranscriptRow = rows[j - 1];
      const span: number = last.startMs + last.durMs - head.startMs;
      if (durs.length >= Attribution.BLOCK_MIN_ROWS && span >= Attribution.BLOCK_MIN_MS &&
        Attribution.median(durs) >= Attribution.SINGLE_MED_DUR) {
        for (let k = start; k < j; k++) {
          ids.add(rows[k].id);
        }
        log('attr_block', `${head.startMs}:${Math.round(span / 60000)}min:${durs.length}:` +
          `${Math.round(Attribution.median(durs) / 1000)}s`);
      }
      i = j;
    }
    return ids;
  }

  /**
   * 语音占空比媒体块：15 分钟滑窗里「有人在说话的时间占比」够高、且句子够长，
   * 就是机器在连播（电视/音箱/有声书）。真人对话停顿多，达不到这个占空比。
   */
  static dutyBlocks(rows: TranscriptRow[]): MediaRange[] {
    const out: MediaRange[] = [];
    if (rows.length === 0) {
      return out;
    }
    const b: number = Attribution.DUTY_BUCKET_MS;
    const secs: Map<number, number> = new Map<number, number>();
    const cnts: Map<number, number> = new Map<number, number>();
    let min: number = rows[0].startMs;
    let max: number = rows[0].startMs;
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      const k: number = Math.floor(r.startMs / b) * b;
      const add: number = (r.durMs > 0 ? r.durMs : 1000) / 1000;
      const s: number | undefined = secs.get(k);
      secs.set(k, (s === undefined ? 0 : s) + add);
      const c: number | undefined = cnts.get(k);
      cnts.set(k, (c === undefined ? 0 : c) + 1);
      if (r.startMs < min) {
        min = r.startMs;
      }
      if (r.startMs + r.durMs > max) {
        max = r.startMs + r.durMs;
      }
    }
    const first: number = Math.floor(min / b) * b;
    const last: number = Math.floor(max / b) * b;
    const n: number = Math.floor((last - first) / b) + 1;
    const marks: boolean[] = [];
    for (let i = 0; i < n; i++) {
      marks.push(false);
    }
    for (let i = 0; i + Attribution.DUTY_WIN <= n; i++) {
      let sec: number = 0;
      let cnt: number = 0;
      for (let j = i; j < i + Attribution.DUTY_WIN; j++) {
        const t: number = first + j * b;
        const s: number | undefined = secs.get(t);
        const c: number | undefined = cnts.get(t);
        sec += s === undefined ? 0 : s;
        cnt += c === undefined ? 0 : c;
      }
      if (cnt === 0) {
        continue;
      }
      const cov: number = sec / (Attribution.DUTY_WIN * b / 1000);
      const avgDur: number = (sec * 1000) / cnt;
      const hit: boolean =
        (cov >= Attribution.DUTY_COV && avgDur >= Attribution.DUTY_MED_DUR) ||
          (cov >= Attribution.DUTY_LOOSE_COV && avgDur >= Attribution.DUTY_LONG_DUR);
      if (hit) {
        for (let j = i; j < i + Attribution.DUTY_WIN; j++) {
          marks[j] = true;
        }
      }
    }
    // 边缘回填：电视刚开、刚要关的那两个桶占空比会掉下来，但它仍然是节目。
    let changed: boolean = true;
    let guard: number = 0;
    while (changed && guard < 3) {
      changed = false;
      guard++;
      for (let i = 0; i < n; i++) {
        if (marks[i]) {
          continue;
        }
        const near: boolean = (i > 0 && marks[i - 1]) || (i + 1 < n && marks[i + 1]);
        if (!near) {
          continue;
        }
        const t: number = first + i * b;
        const s: number | undefined = secs.get(t);
        const c: number | undefined = cnts.get(t);
        const cov: number = (s === undefined ? 0 : s) / (b / 1000);
        const cnt: number = c === undefined ? 0 : c;
        const avgDur: number = cnt === 0 ? 0 : (s === undefined ? 0 : s) * 1000 / cnt;
        if (cov >= Attribution.DUTY_EDGE_COV && avgDur >= Attribution.DUTY_MED_DUR) {
          marks[i] = true;
          changed = true;
        }
      }
    }
    // 连续标记合并成区间。
    let i: number = 0;
    while (i < n) {
      if (!marks[i]) {
        i++;
        continue;
      }
      let j: number = i;
      while (j + 1 < n && marks[j + 1]) {
        j++;
      }
      let insideRows: number = 0;
      for (let k = i; k <= j; k++) {
        const c: number | undefined = cnts.get(first + k * b);
        insideRows += c === undefined ? 0 : c;
      }
      out.push({ from: first + i * b, to: first + (j + 1) * b, rows: insideRows, why: 'duty' });
      log('attr_duty', `${first + i * b}:${Math.round((j + 1 - i) * b / 60000)}min`);
      i = j + 1;
    }
    return out;
  }

  /** 两组媒体区间求并，重叠的合并，按时间排序。 */
  static unionRanges(a: MediaRange[], b: MediaRange[]): MediaRange[] {
    const all: MediaRange[] = a.concat(b);
    if (all.length === 0) {
      return all;
    }
    all.sort((x: MediaRange, y: MediaRange) => x.from - y.from);
    const out: MediaRange[] = [];
    let cur: MediaRange = { from: all[0].from, to: all[0].to, rows: all[0].rows, why: all[0].why };
    for (let i = 1; i < all.length; i++) {
      if (all[i].from <= cur.to) {
        cur.to = all[i].to > cur.to ? all[i].to : cur.to;
        cur.rows += all[i].rows;
      } else {
        out.push(cur);
        cur = { from: all[i].from, to: all[i].to, rows: all[i].rows, why: all[i].why };
      }
    }
    out.push(cur);
    return out;
  }

  /** 只留汉字/字母/数字，用来比较两句话是不是同一句台词。 */
  private static plain(s: string): string {
    let out: string = '';
    for (let i = 0; i < s.length; i++) {
      const c: string = s.charAt(i);
      if ((c >= '\u4e00' && c <= '\u9fa5') ||
        (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')) {
        out += c;
      }
    }
    return out;
  }

  /** 两句话是不是同一句台词：长度接近，且逐位相同字占比够高。 */
  private static sameScript(a: string, b: string): boolean {
    const la: number = a.length;
    const lb: number = b.length;
    if (la < 4 || lb < 4 || Math.abs(la - lb) > 3) {
      return false;
    }
    const n: number = Math.min(la, lb);
    let hit: number = 0;
    for (let i = 0; i < n; i++) {
      if (a.charAt(i) === b.charAt(i)) {
        hit++;
      }
    }
    return hit / n >= 0.75;
  }

  /**
   * 机器播报的重复话术。
   * 语音助手、闹钟、定时提醒从音箱里说的是固定文案：12-13 那天
   * 「这边好了，你随时说下一件事」在 16:30、16:42、17:11 一字不差地出现三次，
   * 它们既没有声纹身份、峰值电平也记录不到（来自另一台手机的音响），
   * 唯一稳定的特征就是「同一句话反复说」——真人不会这样说话。
   */
  private static repeatLines(rows: TranscriptRow[]): Set<string> {
    const ids: Set<string> = new Set<string>();
    const keys: string[] = [];
    const lists: TranscriptRow[][] = [];
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      if (Attribution.named(r) || r.spkName === '外放') {
        continue;
      }
      if (r.durMs <= 0 || r.durMs > Attribution.REPEAT_MAX_MS) {
        continue;
      }
      const k: string = Attribution.plain(r.text === undefined ? '' : r.text);
      if (k.length < 4) {
        continue;
      }
      let at: number = -1;
      for (let j = 0; j < keys.length; j++) {
        if (Attribution.sameScript(keys[j], k)) {
          at = j;
          break;
        }
      }
      if (at < 0) {
        keys.push(k);
        lists.push([r]);
      } else {
        lists[at].push(r);
      }
    }
    for (let j = 0; j < lists.length; j++) {
      if (lists[j].length < Attribution.REPEAT_MIN) {
        continue;
      }
      for (let k = 0; k < lists[j].length; k++) {
        ids.add(lists[j][k].id);
      }
      log('attr_repeat', `${lists[j].length}:${keys[j].substring(0, 12)}`);
    }
    return ids;
  }

  /** 该行前后 CHAIN_MS 内是否有被声纹认出来的人在说话。namedStarts 已按时间升序。 */
  private static chainedAt(namedStarts: number[], t: number): boolean {
    if (namedStarts.length === 0) {
      return false;
    }
    let lo: number = 0;
    let hi: number = namedStarts.length;
    while (lo < hi) {
      const mid: number = Math.floor((lo + hi) / 2);
      if (namedStarts[mid] < t) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    if (lo < namedStarts.length && namedStarts[lo] - t <= Attribution.CHAIN_MS) {
      return true;
    }
    if (lo > 0 && t - namedStarts[lo - 1] <= Attribution.CHAIN_MS) {
      return true;
    }
    return false;
  }

  /** 扫一天，给每行定归属。纯函数，不改数据。 */
  static ofDay(rows: TranscriptRow[]): AttrDay {
    const ranges: MediaRange[] = Attribution.unionRanges(MediaGuard.ranges(rows), Attribution.dutyBlocks(rows));
    const lines: AttrLine[] = [];
    const filed: TranscriptRow[] = [];
    let people: number = 0;
    let broadcast: number = 0;
    let rescued: number = 0;
    const statCache: Map<string, RangeStat> = new Map<string, RangeStat>();
    const blocks: Set<string> = Attribution.unknownBlocks(rows);
    const repeats: Set<string> = Attribution.repeatLines(rows);
    // #286 性能：chained 原来每行回扫全表找人名，长日 O(n²)；先收集有序名单再二分。
    const namedStarts: number[] = [];
    for (let i = 0; i < rows.length; i++) {
      if (Attribution.named(rows[i])) {
        namedStarts.push(rows[i].startMs);
      }
    }
    namedStarts.sort((a: number, b: number) => a - b);
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      const rg: MediaRange | undefined = Attribution.rangeOf(r.startMs, ranges);
      let label: string = 'people';
      let why: string = '';
      if (r.spkName === '外放') {
        label = 'broadcast';
        why = 'external';
      } else if (blocks.has(r.id)) {
        // 连续未知音源连播：电视/广播/有声书，不是屋里对话。
        label = 'broadcast';
        why = 'single_unknown';
      } else if (repeats.has(r.id)) {
        // 同一句台词反复播：语音助手/闹钟/定时提醒的固定文案。
        label = 'broadcast';
        why = 'tts_repeat';
      } else if (!Attribution.named(r) && (r.peakDb !== undefined) && r.peakDb >= Attribution.LOUD_DB &&
        r.durMs > 0 && r.durMs <= Attribution.LOUD_MAX_MS) {
        // 不是屋里任何一个人，而且响到像是从音箱里出来的：闹钟/助手播报/电视突然变大。
        label = 'broadcast';
        why = `loud_speaker:${r.peakDb}dB`;
      } else if (rg === undefined) {
        // 不在媒体段：保持原有信任，谁说的都先当屋里的人（含未识别声纹的独白）。
        label = 'people';
        why = Attribution.named(r) ? 'voiceprint' : 'plain';
      } else {
        const key: string = `${rg.from}-${rg.to}`;
        let st: RangeStat | undefined = statCache.get(key);
        if (st === undefined) {
          st = Attribution.statOf(rows, rg);
          statCache.set(key, st);
        }
        const single: boolean = st.profiles.length <= 1 && st.named >= Attribution.ALT_MIN_NAMED &&
          st.alt === 0 && st.medDur >= Attribution.SINGLE_MED_DUR;
        if (single) {
          // 单一音源连播：哪怕声纹贴了名字，也不是屋里对话（电视女声被贴成老婆就是这样）。
          label = 'broadcast';
          why = `single_profile:${st.medDur / 1000}s`;
        } else if (Attribution.named(r)) {
          label = 'people';
          why = 'voiceprint_in_media';
          rescued++;
        } else if (Attribution.chainedAt(namedStarts, r.startMs)) {
          label = 'people';
          why = 'chain_in_media';
          rescued++;
        } else {
          label = 'broadcast';
          why = 'media';
        }
      }
      lines.push({ rowId: r.id, startMs: r.startMs, durMs: r.durMs, label: label, why: why });
      if (label === 'people') {
        people++;
        filed.push(r);
      } else {
        broadcast++;
      }
    }
    return {
      lines: lines, filed: filed, people: people, broadcast: broadcast, rescued: rescued, ranges: ranges,
    };
  }

  /** 只取准入的行，并把统计打成一行日志。整理链路的入口。 */
  static admit(rows: TranscriptRow[]): AttrDay {
    const d: AttrDay = Attribution.ofDay(rows);
    log('attr_day', `keep${d.people}/all${rows.length}:broadcast${d.broadcast}:rescued${d.rescued}` +
      `:media${MediaGuard.describe(d.ranges)}`);
    return d;
  }

  /** 这句是不是“电视在放、但屋里人在说”——整理时给模型一句环境说明，避免它把背景当场景。 */
  static inBackground(r: TranscriptRow, ranges: MediaRange[]): boolean {
    return Attribution.inRanges(r.startMs, ranges);
  }

  /** T10 用：某行的出处（原话 + 原声）。 */
  static ref(ctx: common.Context, r: TranscriptRow): AttrRef {
    let path: string = '';
    try {
      path = SegmentStore.findSegment(ctx, r);
    } catch (e) {
      path = '';
    }
    return {
      rowId: r.id, startMs: r.startMs, durMs: r.durMs, text: r.text,
      speaker: r.spkName !== '' ? r.spkName : (r.speaker > 0 ? `说话人${r.speaker}` : '某人'),
      audioPath: path,
    };
  }

  /** 一行摘要，给首页/记忆页显示用。 */
  static summary(d: AttrDay): string {
    return `人 ${d.people} 句 · 外放 ${d.broadcast} 句`;
  }
}
