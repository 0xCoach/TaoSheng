/**
 * N1 夜间趋势：把睡眠会话按“夜”归档后做多夜对比。
 *
 * 为什么先归夜再画：一夜可能被切成多个会话（中断后重新开始、早上再补一段），
 * 直接按 session 画会出现同一晚两根柱；原版 NightSummary 也是以“起床日”为键，
 * 一夜一行。这里同样以起床日归夜：18:00 之后到次日 12:00 之间开始的会话算同一夜。
 *
 * 指标只取真实算得出来的：上床/起床取会话起止，睡眠=时长-夜醒；鼾声取事件时长；
 * 咳嗽/人声/媒体/待确认取事件计数。原版还有“鼾声中断次数”，我们尚未做中断判定，
 * 这里不伪造，改用鼾声段数。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SleepEvent, SleepSession, SleepStore } from './SleepStore';
import { OnsetResult, SleepOnset } from './SleepOnset';
import { BreakResult, NightEvents } from './NightEvents';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function hhmm(ms: number): string {
  // 0 不是“凌晨 0 点”，是“这一夜没有结算出时间”：日历纪元 0 在东八区会印成 8:00，
  // 必须显式印成 --，否则日志和报告都会拿一个假时间去对账。
  if (ms <= 0) {
    return '--';
  }
  const d: Date = new Date(ms);
  const p = (n: number): string => n < 10 ? `0${n}` : `${n}`;
  return `${d.getHours()}:${p(d.getMinutes())}`;
}

export interface NightPoint {
  /** 起床日 yyyy-MM-dd，作为这一夜的键与横轴标签。 */
  day: string;
  /** 横轴用的本地日序号（当天 0 点毫秒），便于按天对齐。 */
  dayMs: number;
  /** 记录起点（熄屏安静后进夜），不是“真正睡着”的时刻。 */
  bedMs: number;
  /** 估计入睡：原版口径，记录起点之后第一段 ≥15 分钟安静的起点。 */
  onsetMs: number;
  /** 估计起床：最后一段醒来动作的起点。 */
  wakeMs: number;
  /** 这一夜真正被记录的时长（各会话时长相加，会话之间的空档不算睡觉）。 */
  recordedMs: number;
  /** 一夜里最长的一段连续记录；测试式的短会话拼不出整夜。 */
  maxSessionMs: number;
  /** 睡眠 = 起床 − 入睡 − 中间醒着的时间（对齐原版 asleepMillis），不是记录时长。 */
  sleepMs: number;
  /** 入睡时刻是推断的（既没有鼾声也没有醒来证据可定位）。 */
  onsetEstimated: boolean;
  /** 起床时刻没能靠醒来动作定位。 */
  wakeEstimated: boolean;
  snoreMs: number;
  snoreSeg: number;
  cough: number;
  talk: number;
  media: number;
  pending: number;
  awakeCount: number;
  awakeMs: number;
  /** 这一夜由几个会话拼成。 */
  sessions: number;
  /** 疑似鼾声中断次数：安静 10–60 秒被爆响打断、30 秒内回到鼾声（原版 summary.snoreBreaks）。 */
  breaks: number;
  /** 翻身次数：加速度计在内存累计，随 tick 落盘；只计数不存事件。 */
  turns: number;
  /** 巨响次数（≥25dB、非说话/鼾声/电视）。 */
  louds: number;
  /** 记录缺口总时长：同夜两段录音之间 >5 分钟的空档。 */
  gapMs: number;
  /** 记录缺口次数。 */
  gapCount: number;
  /** 各段真实录音的 [起, 止, 起, 止…]（毫秒）。段与段之间的空档不能画成“一直在睡”。 */
  segs: number[];
  /** 夜里的醒来区间 [起, 止, …]，画“在床但醒着”用。 */
  awakeSegs: number[];
  /** 有效鼾声事件区间 [起, 止, …]，供首页按小时计算强度；用户否决/噪声标签不计。 */
  snoreSegs: number[];
  /** 有效梦话/夜间人声事件起点，供首页在对应睡眠小时画点。 */
  talkAts: number[];
  /** 可信：录音链路是 pcm 事件、睡眠 ≥ 1 小时、不是异常结束。 */
  valid: boolean;
  /** 有中断（state=interrupted）需要在图上标一下。 */
  interrupted: boolean;
}

/** 用户手动改过的入睡/起床（原版 NightTimes.editedOnset/editedWake）。 */
export interface NightOverride {
  onsetMs: number;
  wakeMs: number;
}

/** 首页节奏卡色带片段：awake=false 是睡着区间，true 是夜间醒来区间。 */
export interface NightHomeSpan {
  startMs: number;
  endMs: number;
  awake: boolean;
}

/** 首页 24 小时柱的夜间口径，对齐原版 NightDay.Hour。 */
export interface NightHomeHour {
  /** 该小时内睡着（含鼾声、扣除夜醒）的整分钟数。 */
  sleepMin: number;
  /** 该小时内有效鼾声的整分钟数。 */
  snoreMin: number;
  /** 该小时是否出现梦话/有效夜间人声。 */
  talk: boolean;
}

/** 展示用的合并点：90 天按周合并，避免一根 1 像素。 */
export interface NightBucket {
  label: string;
  sleepMs: number;
  snoreMs: number;
  cough: number;
  talk: number;
  nights: number;
  /** 最早/最晚睡眠，90 天视图画淡色范围。 */
  minSleepMs: number;
  maxSleepMs: number;
  valid: boolean;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

export function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

export function dayStartMs(ms: number): number {
  const d: Date = new Date(ms);
  d.setHours(0, 0, 0, 0);
  return d.getTime();
}

/**
 * 这一夜算哪一天：以“早上醒来那天”为键，和原版 NightSummary.date 一致。
 * 关键是分界：结束时刻已过 15:00 的，是“今晚刚开始、还没过完”，归次日；
 * 否则按结束当天。只按 dayOf(end) 取键会把 12-11 晚上 21:42 的试录段
 * 算进“12-11 起床的那一夜”，起床时间被拉到晚上，整夜的条也画歪。
 */
export function nightDayStart(ms: number): number {
  const d: Date = new Date(ms);
  const day: number = dayStartMs(ms);
  return d.getHours() >= 15 ? day + 86400000 : day;
}

/**
 * 段和“深夜窗”（23:00–06:00）有没有 ≥30 分钟的交集。
 *
 * 用来判断“人到底睡下没有”：傍晚 20:13 录的 34 分钟、21:26 录的 32 分钟，
 * 时长都过了计数门槛、也都在 18:00 之后，以前的拼夜规则会把它们并进整夜，
 * 于是 12-15 这晚的入睡被拉到 20:13、睡着虚报成 10h11m、还凭空多出 174 分钟“记录缺口”。
 * 事实是那两段人还醒着（20:47 和 21:58 就停了），中间隔了近两小时才真上床。
 */
function overlapsDeepNight(startMs: number, endMs: number): boolean {
  const d: Date = new Date(startMs);
  for (let k: number = -1; k <= 1; k++) {
    const from: number = new Date(d.getFullYear(), d.getMonth(), d.getDate() + k, 23, 0, 0, 0).getTime();
    const to: number = new Date(d.getFullYear(), d.getMonth(), d.getDate() + k + 1, 6, 0, 0, 0).getTime();
    if (Math.min(endMs, to) - Math.max(startMs, from) >= 1800000) {
      return true;
    }
  }
  return false;
}

function eventsOf(s: SleepSession): SleepEvent[] {
  return s.events ?? [];
}

function countTalk(list: SleepEvent[]): number[] {
  // [有效人声, 疑似媒体, 待确认]
  let talk: number = 0;
  let media: number = 0;
  let pending: number = 0;
  for (let i = 0; i < list.length; i++) {
    const e: SleepEvent = list[i];
    if (e.kind !== 'talk') {
      continue;
    }
    if (e.label === 'media' || e.speaker === '疑似媒体' || e.speaker === '疑似外放') {
      media++;
    } else if (e.label === 'talk' || e.mine || e.speaker === '老婆') {
      talk++;
    } else if (e.label === 'ignored' || e.label === 'other') {
      // 用户确认是噪声，或“认不出是谁”的段：都不算待确认，待确认只留给真正在问人的那几条。
    } else {
      pending++;
    }
  }
  return [talk, media, pending];
}

/** 用户明确否决或后处理归为噪声/媒体的鼾声，不参与首页强度柱（对齐原版 feedback != No 的反向排除）。 */
function validSnoreEvent(e: SleepEvent): boolean {
  if (e.kind !== 'snore') {
    return false;
  }
  if (e.feedback === 'no' || e.feedback === 'media') {
    return false;
  }
  return e.label !== 'ignored' && e.label !== 'other' && e.label !== 'media';
}

/** 梦话点只保留真人/待确认人声；媒体、明确忽略和用户否决的段不画。 */
function validTalkDotEvent(e: SleepEvent): boolean {
  if (e.kind !== 'talk') {
    return false;
  }
  if (e.label === 'media' || e.label === 'ignored' || e.label === 'other') {
    return false;
  }
  return e.feedback !== 'no' && e.feedback !== 'media';
}

export class NightTrend {
  /**
   * 归夜：一段连续记录算一夜（相邻会话的空档 ≤ 4 小时才并）。
   *
   * 不按日历日做 Map 键——那样 12-11 白天 21:42 的试录段会被塞进“12-11 起床的那一夜”，
   * 整夜的起床时间被改成 21:42、条状图变成一根竖线，医生版 PDF 直接失真。
   * 夜的本质是“一段连续睡眠”，边界只能由记录之间的空档决定。
   */
  static build(all: SleepSession[]): NightPoint[] {
    const list: SleepSession[] = all.slice();
    list.sort((a: SleepSession, b: SleepSession) => a.startMs - b.startMs);
    const out: NightPoint[] = [];
    const GAP: number = 4 * 3600000;
    /** 还没进入深夜时，两段之间只能隔这么点空档，否则是“人还没睡”，不能算同一夜的断录。 */
    const EARLY_GAP: number = 30 * 60000;
    /** 一段录音短于这个时长就不作为睡眠证据。 */
    const COUNT_MIN: number = 20 * 60000;
    let cur: NightPoint | undefined = undefined;
    /** 切簇用的“上一段记录的结束”，不能用结算后的 wakeMs——那可能早于真实停录时刻。 */
    let lastEnd: number = 0;
    /** 当前这一夜是否已经有“可计数的段”定过入睡/起床。 */
    let curHasCounted: boolean = false;
    /** 当前这一夜是否已经碰到深夜窗——只有睡下了，4 小时的空档才可能是断录而不是起身活动。 */
    let curHasCore: boolean = false;
    /**
     * 已经收尾的夜间起床时刻（本地分钟），给 WakeRules 的“偏早”判断用。
     * 原版按历史中位数：不足 3 晚不猜，避免第一晚就被自己的估算带偏。
     */
    const hist: number[] = [];
    for (let i = 0; i < list.length; i++) {
      const s: SleepSession = list[i];
      const start: number = s.startMs;
      const end: number = s.endMs >= s.startMs ? s.endMs : s.startMs;
      const dur: number = Math.max(0, end - start);
      const list2: SleepEvent[] = eventsOf(s);
      const cnt: number[] = countTalk(list2);
      const snoreMs: number = s.summary !== undefined ? s.summary.snoreMs : NightTrend.snoreOf(list2);
      let snoreSeg: number = 0;
      for (let k = 0; k < list2.length; k++) {
        if (list2[k].kind === 'snore') {
          snoreSeg++;
        }
      }
      const cough: number = s.summary !== undefined ? s.summary.coughCount : NightTrend.coughOf(list2);
      const gapFromLast: number = cur === undefined ? 0 : start - lastEnd;
      // 还没睡下时，只有“接着录”才算同一夜；深夜之后 4 小时内的空档才是断录（记成记录缺口）。
      const joinable: boolean = cur !== undefined &&
        gapFromLast <= GAP && (curHasCore || gapFromLast <= EARLY_GAP);
      // 先把上一夜的起床时刻记进历史，再算这一段，这样“偏早”判断拿到的是真正的过往
      const newNight: boolean = !joinable;
      if (newNight && cur !== undefined && curHasCounted && cur.wakeMs > 0) {
        hist.push(SleepOnset.minuteOfMs(cur.wakeMs));
      }
      const usual: number = NightTrend.medianMinute(hist);
      // 入睡/起床/真正睡着：对齐原版 SleepEstimate + WakeRules，按“醒来证据 + 鼾声”定位，不拿记录时长充数。
      const on: OnsetResult = SleepOnset.compute(s, usual);
      // 只有够长的录音段才当成“睡眠证据”：几分钟的调试、试录、早上补录
      // 既不能证明在睡，也不能证明醒；计进来会把上床时间拉到傍晚、咳嗽人声翻几倍。
      // 用户自己标了“没睡/只是躺着”的夜同样不计。
      const counted: boolean = dur >= COUNT_MIN && s.feedback !== 'awake';
      if (newNight) {
        curHasCounted = counted;
        curHasCore = overlapsDeepNight(start, end);
        cur = {
          day: '',
          dayMs: 0,
          bedMs: start,
          onsetMs: counted ? on.onsetMs : 0,
          wakeMs: counted ? on.wakeMs : 0,
          recordedMs: counted ? dur : 0,
          maxSessionMs: counted ? dur : 0,
          sleepMs: counted ? on.asleepMs : 0,
          onsetEstimated: on.onsetEstimated,
          wakeEstimated: on.wakeEstimated,
          snoreMs: counted ? snoreMs : 0,
          snoreSeg: counted ? snoreSeg : 0,
          cough: counted ? cough : 0,
          talk: counted ? cnt[0] : 0,
          media: counted ? cnt[1] : 0,
          pending: counted ? cnt[2] : 0,
          awakeCount: counted ? on.awakeCount : 0,
          awakeMs: counted ? on.awakeMs : 0,
          sessions: 1,
          breaks: counted ? (s.summary?.snoreBreaks ?? 0) : 0,
          turns: counted ? NightEvents.turnsOf(s.summary?.turnCount ?? 0) : 0,
          louds: counted ? (s.summary?.loudCount ?? 0) : 0,
          gapMs: 0,
          gapCount: 0,
          segs: counted ? [start, end] : [],
          awakeSegs: counted ? NightTrend.flatSpans(on) : [],
          snoreSegs: counted ? NightTrend.snoreRanges(list2) : [],
          talkAts: counted ? NightTrend.talkStarts(list2) : [],
          valid: false,
          interrupted: s.state === 'interrupted',
        };
        out.push(cur);
      } else if (cur !== undefined) {
        curHasCore = curHasCore || overlapsDeepNight(start, end);
        // 段列表只放作为睡眠证据的段：图上不能出现傍晚调试段的小条
        if (counted) {
          const lastSegEnd: number = cur.segs.length > 0 ? cur.segs[cur.segs.length - 1] : 0;
          if (cur.segs.length === 0 || start > lastSegEnd) {
            cur.segs.push(start);
            cur.segs.push(end);
          } else {
            // 会话重叠（并发录音）就延长最后一段，不重复累加时长
            cur.segs[cur.segs.length - 1] = Math.max(lastSegEnd, end);
          }
        }
        if (counted) {
          // 多段拼一夜：入睡取最早、起床取最晚。
          // 注意“第一段计数”必须直接赋值而不是取 min/max——否则前面那些不算睡眠证据的
          // 碎片段留下的占位值（0 或段尾）会把整夜的入睡时间拉到傍晚。
          if (!curHasCounted) {
            cur.onsetMs = on.onsetMs;
            cur.wakeMs = on.wakeMs;
            cur.onsetEstimated = on.onsetEstimated;
            cur.wakeEstimated = on.wakeEstimated;
            cur.bedMs = start;
            curHasCounted = true;
          } else {
            cur.onsetMs = Math.min(cur.onsetMs, on.onsetMs);
            cur.wakeMs = Math.max(cur.wakeMs, on.wakeMs);
            cur.onsetEstimated = cur.onsetEstimated && on.onsetEstimated;
            cur.wakeEstimated = cur.wakeEstimated && on.wakeEstimated;
            // 多段拼一夜时上床取最早计数段起点，保证 上床 ≤ 入睡（不能被更晚的长段覆盖）。
            cur.bedMs = Math.min(cur.bedMs, start);
          }
          cur.recordedMs += dur;
          if (dur > cur.maxSessionMs) {
            cur.maxSessionMs = dur;
          }
          cur.sleepMs += on.asleepMs;
          cur.snoreMs += snoreMs;
          cur.snoreSeg += snoreSeg;
          cur.cough += cough;
          cur.talk += cnt[0];
          cur.media += cnt[1];
          cur.pending += cnt[2];
          cur.awakeCount += on.awakeCount;
          cur.awakeMs += on.awakeMs;
          cur.breaks += s.summary?.snoreBreaks ?? 0;
          cur.turns += NightEvents.turnsOf(s.summary?.turnCount ?? 0);
          cur.louds += s.summary?.loudCount ?? 0;
          const flat: number[] = NightTrend.flatSpans(on);
          for (let q = 0; q < flat.length; q++) {
            cur.awakeSegs.push(flat[q]);
          }
          const snores: number[] = NightTrend.snoreRanges(list2);
          for (let q = 0; q < snores.length; q++) {
            cur.snoreSegs.push(snores[q]);
          }
          const talks: number[] = NightTrend.talkStarts(list2);
          for (let q = 0; q < talks.length; q++) {
            cur.talkAts.push(talks[q]);
          }
        }
        cur.sessions++;
        cur.interrupted = cur.interrupted || s.state === 'interrupted';
      }
      lastEnd = Math.max(lastEnd, end);
      if (s.source === 'pcm-events' && cur !== undefined) {
        cur.valid = true;
      }
    }
    for (let i = 0; i < out.length; i++) {
      const v: NightPoint = out[i];
      v.dayMs = nightDayStart(v.wakeMs > 0 ? v.wakeMs : v.bedMs);
      v.day = dayOf(v.dayMs);
      // 记录缺口只能在段都确定后算：段与段之间既没声音也没动作，不能当“在睡”。
      const gap: BreakResult = NightEvents.gaps(v.segs);
      v.gapMs = gap.totalMs;
      v.gapCount = gap.count;
      // “中断”要按记录连续性判断，不是按进程状态：会话被上滑退出、worker 没走完，
      // state 会留 interrupted，可录音其实一秒没断（12-14 早上就是这样，断 32 秒还
      // 是同一个 PCM 流）。只有真出现 ≥5 分钟缺口才在图上标“中断”。
      v.interrupted = v.interrupted && v.gapMs >= 300000;
      // 一晚上必须有一段连续 ≥1 小时的记录；一串几分钟的测试会话拼不出整夜
      v.valid = v.valid && v.maxSessionMs >= 3600000 && v.sleepMs >= 3600000;
      // 入睡/起床/睡着时长是算出来的，出错时只能靠这行日志定位，别省
      hilog.info(DOMAIN, TAG, '[TAOSHENG] night_onset=%{public}s:%{public}s>%{public}s>%{public}s:%{public}dmin:%{public}dmin:%{public}s%{public}s',
        v.day, hhmm(v.bedMs), hhmm(v.onsetMs), hhmm(v.wakeMs),
        Math.round(v.recordedMs / 60000), Math.round(v.sleepMs / 60000),
        v.onsetEstimated ? '~onset' : '', v.wakeEstimated ? '~wake' : '');
    }
    // 同一个“起床日”只留一夜。傍晚的试录段拆开之后各自成夜（valid=false），
    // 不择优的话“最近几晚”会一次列出三条 12-15，数字互相打架，比合并更让人糊涂。
    const best: Map<string, NightPoint> = new Map<string, NightPoint>();
    for (let i = 0; i < out.length; i++) {
      const v: NightPoint = out[i];
      // 0 分钟的空会话（例如只是一次点按测试）不占“一晚”：列表本来就按
      // maxSessionMs>0 过滤，图上却把它当 0 小时的点画在基线上，两边口径必须一致。
      if (v.maxSessionMs <= 0) {
        continue;
      }
      const old: NightPoint | undefined = best.get(v.day);
      if (old === undefined || NightTrend.rankOf(v) > NightTrend.rankOf(old)) {
        best.set(v.day, v);
      }
    }
    const kept: NightPoint[] = [];
    best.forEach((v: NightPoint) => {
      kept.push(v);
    });
    kept.sort((a: NightPoint, b: NightPoint) => a.dayMs - b.dayMs);
    return kept;
  }

  /** 同一天里哪一夜更该露出来：先看能不能算一夜，再看真正睡了多久，最后看记录多长。 */
  private static rankOf(v: NightPoint): number {
    return (v.valid ? 1000000000000 : 0) + v.sleepMs * 1000 + Math.min(v.recordedMs, 999999);
  }

  /**
   * 最近几晚起床时刻的中位数（本地分钟），给 WakeRules 判“偏早”。
   * 不足 3 晚返回 -1：不猜，否则第一晚用了自己的估算值，越算越偏。
   */
  private static medianMinute(minutes: number[]): number {
    if (minutes.length < 3) {
      return -1;
    }
    const a: number[] = minutes.slice();
    a.sort((x: number, y: number) => x - y);
    const mid: number = Math.floor(a.length / 2);
    return a.length % 2 === 0 ? Math.round((a[mid - 1] + a[mid]) / 2) : a[mid];
  }

  /** 醒来区间压成扁平数组，给图用。 */
  private static flatSpans(on: OnsetResult): number[] {
    const out: number[] = [];
    for (let i = 0; i < on.awake.length; i++) {
      out.push(on.awake[i].start);
      out.push(on.awake[i].end);
    }
    return out;
  }

  private static snoreOf(list: SleepEvent[]): number {
    let ms: number = 0;
    for (let i = 0; i < list.length; i++) {
      if (list[i].kind === 'snore') {
        ms += Math.max(0, list[i].endMs - list[i].startMs);
      }
    }
    return ms;
  }

  /** 首页小时柱使用的有效鼾声区间；与总时长统计分离，避免改动历史报告口径。 */
  private static snoreRanges(list: SleepEvent[]): number[] {
    const out: number[] = [];
    for (let i = 0; i < list.length; i++) {
      const e: SleepEvent = list[i];
      if (validSnoreEvent(e) && e.endMs > e.startMs) {
        out.push(e.startMs, e.endMs);
      }
    }
    return out;
  }

  private static talkStarts(list: SleepEvent[]): number[] {
    const out: number[] = [];
    for (let i = 0; i < list.length; i++) {
      if (validTalkDotEvent(list[i])) {
        out.push(list[i].startMs);
      }
    }
    return out;
  }

  private static coughOf(list: SleepEvent[]): number {
    let n: number = 0;
    for (let i = 0; i < list.length; i++) {
      if (list[i].kind === 'cough') {
        n++;
      }
    }
    return n;
  }

  /** 从 ctx 直接读，页面用；按天升序。 */
  static load(ctx: common.Context): NightPoint[] {
    const points: NightPoint[] = NightTrend.build(SleepStore.list(ctx));
    NightTrend.applyOverrides(points, NightTrend.loadOverrides(ctx));
    return points;
  }

  /**
   * 首页“今日节奏”要展示的那一夜：必须归到当前查看的起床日，且已经有完整起床边界。
   * 白天几分钟的试录/补录不允许在首页变成“昨晚”；同一晚多段时沿用 rankOf 择优。
   */
  static homePoint(points: NightPoint[], day: string): NightPoint | undefined {
    let best: NightPoint | undefined = undefined;
    for (let i = 0; i < points.length; i++) {
      const p: NightPoint = points[i];
      if (p.day !== day || p.wakeMs <= 0 || p.onsetMs <= 0) {
        continue;
      }
      if (!(p.valid || p.sleepMs >= 3600000)) {
        continue;
      }
      if (best === undefined || NightTrend.rankOf(p) > NightTrend.rankOf(best)) {
        best = p;
      }
    }
    return best;
  }

  /**
   * 把一夜裁到首页这一个自然日，并按醒来区间切成“睡/醒”色带。
   * 口径对齐原版 NightDays：鼾声仍算睡着，只有 awakeSegs 才从睡眠带里挖空；
   * 跨天的夜只画落在当天 0–24 点的部分。
   */
  static homeSpans(p: NightPoint): NightHomeSpan[] {
    const dayEnd: number = p.dayMs + 86400000;
    const a: number = Math.max(p.onsetMs, p.dayMs);
    const b: number = Math.min(p.wakeMs, dayEnd);
    if (b <= a) {
      return [];
    }

    const awake: number[][] = [];
    for (let i = 0; i + 1 < p.awakeSegs.length; i += 2) {
      const s: number = Math.max(p.awakeSegs[i], a);
      const e: number = Math.min(p.awakeSegs[i + 1], b);
      if (e > s) {
        awake.push([s, e]);
      }
    }
    awake.sort((x: number[], y: number[]): number => x[0] - y[0]);

    const merged: number[][] = [];
    for (let i = 0; i < awake.length; i++) {
      const last: number[] | undefined = merged.length > 0 ? merged[merged.length - 1] : undefined;
      if (last !== undefined && awake[i][0] <= last[1]) {
        last[1] = Math.max(last[1], awake[i][1]);
      } else {
        merged.push([awake[i][0], awake[i][1]]);
      }
    }

    const out: NightHomeSpan[] = [];
    let cursor: number = a;
    for (let i = 0; i < merged.length; i++) {
      const s: number = merged[i][0];
      const e: number = merged[i][1];
      if (s > cursor) {
        out.push({ startMs: cursor, endMs: s, awake: false });
      }
      out.push({ startMs: s, endMs: e, awake: true });
      cursor = Math.max(cursor, e);
    }
    if (cursor < b) {
      out.push({ startMs: cursor, endMs: b, awake: false });
    }
    return out;
  }

  /**
   * 按自然小时聚合首页睡眠柱。
   * 睡眠区间来自 homeSpans（已扣夜醒、已套手动入睡/起床）；鼾声只在睡眠区间内求交，
   * 与原版 NightDay.build 先切 awake、再切 snore 的顺序一致。分钟向下取整。
   */
  static homeHours(p: NightPoint): NightHomeHour[] {
    const spans: NightHomeSpan[] = NightTrend.homeSpans(p);
    const sleepSpans: NightHomeSpan[] = [];
    for (let i = 0; i < spans.length; i++) {
      if (!spans[i].awake) {
        sleepSpans.push(spans[i]);
      }
    }
    const out: NightHomeHour[] = [];
    for (let h = 0; h < 24; h++) {
      const hs: number = p.dayMs + h * 3600000;
      const he: number = hs + 3600000;
      let sleepMs: number = 0;
      for (let i = 0; i < sleepSpans.length; i++) {
        sleepMs += Math.max(0, Math.min(sleepSpans[i].endMs, he) - Math.max(sleepSpans[i].startMs, hs));
      }
      let snoreMs: number = 0;
      for (let i = 0; i + 1 < p.snoreSegs.length; i += 2) {
        const rs: number = p.snoreSegs[i];
        const re: number = p.snoreSegs[i + 1];
        for (let j = 0; j < sleepSpans.length; j++) {
          const ss: number = Math.max(rs, sleepSpans[j].startMs, hs);
          const ee: number = Math.min(re, sleepSpans[j].endMs, he);
          if (ee > ss) {
            snoreMs += ee - ss;
          }
        }
      }
      let talk: boolean = false;
      for (let i = 0; i < p.talkAts.length; i++) {
        if (p.talkAts[i] >= hs && p.talkAts[i] < he) {
          talk = true;
          break;
        }
      }
      out.push({
        sleepMin: Math.floor(sleepMs / 60000),
        snoreMin: Math.floor(snoreMs / 60000),
        talk
      });
    }
    return out;
  }

  /** 手动修正的入睡/起床存在这里，key 是“起床日”。 */
  private static overridesPath(ctx: common.Context): string {
    return `${ctx.filesDir}/sleep/night_times.json`;
  }

  static loadOverrides(ctx: common.Context): Record<string, NightOverride> {
    const out: Record<string, NightOverride> = {};
    try {
      const p: string = NightTrend.overridesPath(ctx);
      if (!fileIo.accessSync(p)) {
        return out;
      }
      const txt: string = fileIo.readTextSync(p);
      if (txt.length === 0) {
        return out;
      }
      const obj: Record<string, NightOverride> = JSON.parse(txt) as Record<string, NightOverride>;
      const keys: string[] = Object.keys(obj);
      for (let i = 0; i < keys.length; i++) {
        const k: string = keys[i];
        const v: NightOverride = obj[k];
        if (v !== undefined && v.onsetMs > 0 && v.wakeMs > 0) {
          out[k] = v;
        }
      }
    } catch (e) {
      hilog.error(DOMAIN, TAG, '[TAOSHENG] night_times_read_error=%{public}s', `${e}`);
    }
    return out;
  }

  /** 存一条修正；传 0 表示清掉这一夜的手改（回到自动值）。 */
  static saveOverride(ctx: common.Context, day: string, onsetMs: number, wakeMs: number): void {
    const all: Record<string, NightOverride> = NightTrend.loadOverrides(ctx);
    const next: Record<string, NightOverride> = {};
    const keys: string[] = Object.keys(all);
    for (let i = 0; i < keys.length; i++) {
      const k: string = keys[i];
      if (k !== day) {
        next[k] = all[k];
      }
    }
    if (onsetMs > 0 && wakeMs > 0) {
      next[day] = { onsetMs: onsetMs, wakeMs: wakeMs };
    }
    try {
      const f: fileIo.File = fileIo.openSync(NightTrend.overridesPath(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(next));
      fileIo.closeSync(f);
      hilog.info(DOMAIN, TAG, '[TAOSHENG] night_times_save=%{public}s:%{public}d:%{public}d', day, onsetMs, wakeMs);
    } catch (e) {
      hilog.error(DOMAIN, TAG, '[TAOSHENG] night_times_write_error=%{public}s', `${e}`);
    }
  }

  /**
   * 把用户改过的入睡/起床套到统计上。
   * 改了时间要立刻重算睡着时长和“可用”判定，不能只改显示——
   * 否则 PDF、周报、平均睡眠会各用各的口径。
   */
  static applyOverrides(points: NightPoint[], all: Record<string, NightOverride>): void {
    const keys: string[] = Object.keys(all);
    if (keys.length === 0) {
      return;
    }
    for (let i = 0; i < points.length; i++) {
      const p: NightPoint = points[i];
      const o: NightOverride = all[p.day];
      if (o === undefined) {
        continue;
      }
      // 对齐原版 NightStore.editTimes：只保顺序约束 bedtime ≤ onset ≤ wake，不按“录到的最长会话”
      // 截断 wake。已确认会话被窗口误切、后段没录到时，用户手动补真实起床时间不该被压回截断点。
      // 睡眠时长仍按 wake − onset − awakeMs 重算（见下一行）。
      p.onsetMs = Math.max(p.bedMs, Math.min(o.onsetMs, o.wakeMs));
      p.wakeMs = Math.max(p.onsetMs, o.wakeMs);
      p.sleepMs = Math.max(0, (p.wakeMs - p.onsetMs) - p.awakeMs);
      p.onsetEstimated = false;
      p.wakeEstimated = false;
      p.valid = p.maxSessionMs >= 3600000 && p.sleepMs >= 3600000;
    }
  }

  /** 取最近 days 天（含今天）的点，日期按 dayMs 过滤，缺失的夜不补零。 */
  static window(points: NightPoint[], days: number, now: number = Date.now()): NightPoint[] {
    const from: number = dayStartMs(now) - (days - 1) * 86400000;
    const out: NightPoint[] = [];
    for (let i = 0; i < points.length; i++) {
      if (points[i].dayMs >= from && points[i].dayMs <= dayStartMs(now)) {
        out.push(points[i]);
      }
    }
    return out;
  }

  /** 90 天视图按周（周一起）合并。 */
  static weekly(points: NightPoint[]): NightBucket[] {
    const map: Map<number, NightBucket> = new Map<number, NightBucket>();
    for (let i = 0; i < points.length; i++) {
      const p: NightPoint = points[i];
      const d: Date = new Date(p.dayMs);
      const dow: number = (d.getDay() + 6) % 7; // 周一=0
      const monday: number = p.dayMs - dow * 86400000;
      let b: NightBucket | undefined = map.get(monday);
      if (b === undefined) {
        b = {
          label: `${new Date(monday).getMonth() + 1}-${pad2(new Date(monday).getDate())}`,
          sleepMs: 0, snoreMs: 0, cough: 0, talk: 0, nights: 0,
          minSleepMs: Number.MAX_SAFE_INTEGER, maxSleepMs: 0, valid: false,
        };
        map.set(monday, b);
      }
      b.nights++;
      b.sleepMs += p.sleepMs;
      b.snoreMs += p.snoreMs;
      b.cough += p.cough;
      b.talk += p.talk;
      b.minSleepMs = Math.min(b.minSleepMs, p.sleepMs);
      b.maxSleepMs = Math.max(b.maxSleepMs, p.sleepMs);
      b.valid = b.valid || p.valid;
    }
    const keys: number[] = [];
    map.forEach((_v: NightBucket, k: number) => {
      keys.push(k);
    });
    keys.sort((a: number, b: number) => a - b);
    const out: NightBucket[] = [];
    for (let i = 0; i < keys.length; i++) {
      out.push(map.get(keys[i]) as NightBucket);
    }
    return out;
  }

  /** 平均睡眠（只算可信夜）；无可信夜返回 0。 */
  static avgSleep(points: NightPoint[]): number {
    let sum: number = 0;
    let n: number = 0;
    for (let i = 0; i < points.length; i++) {
      if (points[i].valid) {
        sum += points[i].sleepMs;
        n++;
      }
    }
    return n === 0 ? 0 : Math.round(sum / n);
  }

  static avgSnore(points: NightPoint[]): number {
    let sum: number = 0;
    let n: number = 0;
    for (let i = 0; i < points.length; i++) {
      if (points[i].valid) {
        sum += points[i].snoreMs;
        n++;
      }
    }
    return n === 0 ? 0 : Math.round(sum / n);
  }

  static total(points: NightPoint[], pick: (p: NightPoint) => number): number {
    let sum: number = 0;
    for (let i = 0; i < points.length; i++) {
      sum += pick(points[i]);
    }
    return sum;
  }

  static validCount(points: NightPoint[]): number {
    let n: number = 0;
    for (let i = 0; i < points.length; i++) {
      if (points[i].valid) {
        n++;
      }
    }
    return n;
  }

  /** “上床/起床”时间轴归一：18:00 起算的分钟数，超出 24 点继续累加。 */
  static eveningMinutes(ms: number): number {
    const d: Date = new Date(ms);
    let m: number = d.getHours() * 60 + d.getMinutes();
    if (m < 12 * 60) {
      m += 24 * 60;
    }
    return m - 18 * 60;
  }
}
