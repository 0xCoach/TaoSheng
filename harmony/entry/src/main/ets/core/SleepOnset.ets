/**
 * 入睡 / 起床 / 实际睡眠时长——对齐原版 TaoSheng SleepEstimate + WakeRules。
 *
 * 为什么不能拿“记录时长”当睡眠时长：
 * 记录从“熄屏且安静 10 分钟”开始（这个门槛已经对齐原版），到用户点停止或到早上
 * 被停为止。可人上床不等于马上睡着（刷完手机放下还要一段时间），早上醒来也不等于
 * 马上停录音（去了洗漱、手机还躺着），中间还会醒。原版的口径是：
 *
 *   入睡 onset = 从记录起点往后，第一段 ≥15 分钟没有“醒来证据”的安静窗口起点；
 *                若整夜最早有鼾声，而鼾声比它更早，取鼾声那一下（已睡着是更强证据）。
 *   起床 wake  = 一串“醒来动作”的第一下，但要过 WakeRules 的关卡：
 *                夜里（18:00–5:00）看手机只算醒了，不收尾；
 *                5:00–15:00 有两类证据且醒着不满 30 分钟也算起床；
 *                偏早（比平时起床早 1 小时、或闹钟还要 30 分钟才响）要连续醒着 45 分钟；
 *                醒过之后又安静满 15 分钟 = 回笼觉，那不算起床；
 *                起床时间再往前回看 45 分钟，把同一串早上的动作都算进这次起床。
 *   睡眠时长   = wake − onset − 这段区间里醒着的时间（不是记录时长）。
 */

import { SleepEvent, SleepSession } from './SleepStore';

/** 原版常量。 */
const QUIET_ONSET: number = 900000;      // 15 分钟安静才算睡着
const AWAKE_MERGE: number = 300000;      // 5 分钟内的醒来动作并成一次
const TALK_GUARD: number = 120000;       // 人声前后 2 分钟内有用机/拿起，才算“醒着说话”
const TALK_GAP: number = 120000;         // 相邻人声 ≤2 分钟算同一段对话
const TALK_CLUSTER_MIN: number = 3;      // 簇内 ≥3 段就是有人在说话，不是梦话
const TALK_CLUSTER_MS: number = 60000;   // 或者累计人声 ≥60 秒
const AWAKE_MIN: number = 120000;        // 醒来 ≥2 分钟才计入“醒了 N 次”
const SCREEN_MIN: number = 30000;        // 亮屏 ≥30 秒才算醒来证据（WakeRules.SCREEN）

/** WakeRules 的收尾规则。 */
const CLUSTER: number = 600000;          // 10 分钟内的动作算一串
const SETTLE: number = 1800000;          // 醒着满 30 分钟算起床
const RESLEEP: number = 900000;          // 又安静满 15 分钟算回笼觉
const EARLY_MARGIN: number = 60;         // 比平时起床早 60 分钟算“偏早”
const EARLY_HOLD: number = 2700000;      // 偏早时醒着满 45 分钟才算起床
const LOOKBACK: number = 2700000;        // 起床往前回看 45 分钟
const MORNING_MINUTE: number = 5 * 60;   // 5:00
const EVENING_MINUTE: number = 18 * 60;  // 18:00
const MORNING_END: number = 15 * 60;     // 15:00 之后不再按“早上的动作”定位
const PICKUPS: number = 3;               // 10 分钟内拿起 3 次算一类证据
const SCREEN_EVIDENCE: number = 120000;  // 10 分钟内亮屏累计 2 分钟算一类证据

export interface AwakeSpan {
  start: number;
  end: number;
}

/** 一条醒来证据（比区间多一个类型，收尾判定要分类计数）。 */
interface Evidence {
  start: number;
  end: number;
  kind: string;
}

export interface WakeDecision {
  wakeMs: number;
  estimated: boolean;
}

export interface OnsetResult {
  /** 记录起点（熄屏安静后进夜），也是原版的 bedtime。 */
  bedMs: number;
  /** 估计入睡时刻。 */
  onsetMs: number;
  /** 估计起床时刻。 */
  wakeMs: number;
  /** 真正睡着的时间 = wake − onset − 区间内醒着。 */
  asleepMs: number;
  /** 区间内醒着的总时长。 */
  awakeMs: number;
  /** 醒来次数（≥2 分钟的才算）。 */
  awakeCount: number;
  /** 入睡靠推断（没有鼾声也没有醒来证据可定位）时为 true。 */
  onsetEstimated: boolean;
  /** 起床没能定位到最后一次醒来动作时为 true。 */
  wakeEstimated: boolean;
  /** 醒来区间，画节律图用。 */
  awake: AwakeSpan[];
  /** 这一夜有没有任何可用于定位的醒来证据。 */
  hasEvidence: boolean;
}

function spanOf(e: SleepEvent): AwakeSpan {
  return { start: e.startMs, end: Math.max(e.endMs, e.startMs) };
}

function overlaps(a: AwakeSpan, b: AwakeSpan): boolean {
  return a.start < b.end && b.start < a.end;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

export class SleepOnset {
  /** 本地分钟（0–1439）。收尾规则全按当地时间判断“夜里/早上”。 */
  private static minuteOf(ms: number): number {
    const d: Date = new Date(ms);
    return d.getHours() * 60 + d.getMinutes();
  }

  /** 18:00–次日 5:00：这时看手机只算“醒了”，不结束这一夜（原版卡 225）。 */
  private static deepNight(minute: number): boolean {
    return minute < MORNING_MINUTE || minute >= EVENING_MINUTE;
  }

  /** 早上 5:00–15:00：早上醒来的动作只在这段里找。 */
  private static morning(minute: number): boolean {
    return minute >= MORNING_MINUTE && minute < MORNING_END;
  }

  /**
   * 醒来证据，带着类型。
   * 亮屏 ≥30 秒、拿起手机、拔线、醒着说话（人声前后 2 分钟有用机/拿起）；
   * 夜间“亮屏用机 ≥2 分钟”的 awake 事件同样算一类。
   */
  private static evidenceOf(events: SleepEvent[]): Evidence[] {
    const out: Evidence[] = [];
    const screen: AwakeSpan[] = [];
    const pickups: AwakeSpan[] = [];
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind === 'awake') {
        const sp: AwakeSpan = spanOf(e);
        screen.push(sp);
        out.push({ start: sp.start, end: sp.end, kind: 'screen' });
      } else if (e.kind === 'screen') {
        if (e.endMs - e.startMs >= SCREEN_MIN) {
          const sp: AwakeSpan = spanOf(e);
          screen.push(sp);
          out.push({ start: sp.start, end: sp.end, kind: 'screen' });
        }
      } else if (e.kind === 'pickup' || e.kind === 'unplug') {
        const sp: AwakeSpan = spanOf(e);
        pickups.push(sp);
        out.push({ start: sp.start, end: sp.end, kind: e.kind });
      }
    }
    // 醒着说话：原版 SleepEstimate.awakeVoice——人声前后 2 分钟内有亮屏/拿起才算醒着，
    // 否则那是梦话，不能当起床证据（否则一晚上说梦话就被判“早醒”）。
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind !== 'talk') {
        continue;
      }
      if (e.label !== 'talk' && !e.mine) {
        continue;
      }
      const self: AwakeSpan = spanOf(e);
      const near: AwakeSpan = { start: self.start - TALK_GUARD, end: self.end + TALK_GUARD };
      let awakeTalk: boolean = false;
      for (let k = 0; k < screen.length; k++) {
        if (overlaps(near, screen[k])) {
          awakeTalk = true;
          break;
        }
      }
      if (!awakeTalk) {
        for (let k = 0; k < pickups.length; k++) {
          if (overlaps(near, pickups[k])) {
            awakeTalk = true;
            break;
          }
        }
      }
      if (awakeTalk) {
        out.push({ start: self.start, end: self.end, kind: 'talk' });
      }
    }
    out.sort((a: Evidence, b: Evidence) => a.start - b.start);
    return out;
  }

  /**
   * 熄屏后躺床上聊天：人声密集成簇，那是醒着说话，不是梦话。
   *
   * 原版 sleepTalk 只看“人声前后 2 分钟有没有亮屏/拿起”，手机放枕边、屏幕黑着聊天
   * 就会被判成梦话，于是入睡点停在熄屏那一刻，睡眠时长虚高一两个小时（12-13 夜就多算了
   * 2 小时 15 分）。梦话的特征是孤立、短、稀疏；连续对话不会 2 分钟内反复出现。
   * 这里按密度判定：相邻人声 ≤2 分钟归为一簇，簇内 ≥3 段或累计 ≥60 秒算“醒着说话”。
   */
  private static talkClusters(events: SleepEvent[]): AwakeSpan[] {
    const talks: AwakeSpan[] = [];
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind !== 'talk') {
        continue;
      }
      // 已被改判鼾声的不算人声。但“疑似外放”必须继续算“屋里还醒着”：
      // 有人在屋里放抖音/电视，说明人没睡（12-14 那晚刷到将近三点）。
      // 第 27 组把外放从“未识别”单独定性后，这里如果顺手剔掉，入睡点会从 02:26
      // 被推回 00:42，睡眠时长凭空多出一个多小时 —— 归类可以变，睡眠结论不能变。
      if (e.label === 'snore' || e.feedback === 'snore') {
        continue;
      }
      talks.push(spanOf(e));
    }
    talks.sort((a: AwakeSpan, b: AwakeSpan) => a.start - b.start);
    const out: AwakeSpan[] = [];
    let cStart: number = -1;
    let cEnd: number = -1;
    let count: number = 0;
    let talkMs: number = 0;
    for (let i = 0; i < talks.length; i++) {
      const t: AwakeSpan = talks[i];
      if (cStart >= 0 && t.start - cEnd <= TALK_GAP) {
        cEnd = Math.max(cEnd, t.end);
        count++;
        talkMs += Math.max(0, t.end - t.start);
        continue;
      }
      if (cStart >= 0 && (count >= TALK_CLUSTER_MIN || talkMs >= TALK_CLUSTER_MS)) {
        out.push({ start: cStart, end: cEnd });
      }
      cStart = t.start;
      cEnd = t.end;
      count = 1;
      talkMs = Math.max(0, t.end - t.start);
    }
    if (cStart >= 0 && (count >= TALK_CLUSTER_MIN || talkMs >= TALK_CLUSTER_MS)) {
      out.push({ start: cStart, end: cEnd });
    }
    return out;
  }

  /** 所有扰动：醒来类 + 巨响 + 成簇的人声。用来找“第一段长安静”。 */
  private static disturbed(events: SleepEvent[], ev: Evidence[], chatting: AwakeSpan[]): AwakeSpan[] {
    const out: AwakeSpan[] = [];
    for (let i = 0; i < ev.length; i++) {
      out.push({ start: ev[i].start, end: ev[i].end });
    }
    for (let i = 0; i < chatting.length; i++) {
      out.push({ start: chatting[i].start, end: chatting[i].end });
    }
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind === 'loud') {
        out.push(spanOf(e));
      }
    }
    out.sort((a: AwakeSpan, b: AwakeSpan) => a.start - b.start);
    return out;
  }

  /** 5 分钟内连着醒的动作算一次。 */
  private static merge(spans: AwakeSpan[]): AwakeSpan[] {
    const out: AwakeSpan[] = [];
    for (let i = 0; i < spans.length; i++) {
      const n: AwakeSpan = spans[i];
      const last: AwakeSpan | undefined = out.length > 0 ? out[out.length - 1] : undefined;
      if (last !== undefined && n.start - last.end <= AWAKE_MERGE) {
        last.end = Math.max(last.end, n.end);
      } else {
        out.push({ start: n.start, end: n.end });
      }
    }
    return out;
  }

  /** 把 spans 裁到 [from,to] 内并求并集长度。 */
  private static clipped(spans: AwakeSpan[], from: number, to: number): number {
    let sum: number = 0;
    for (let i = 0; i < spans.length; i++) {
      const a: number = Math.max(spans[i].start, from);
      const b: number = Math.min(spans[i].end, to);
      if (b > a) {
        sum += b - a;
      }
    }
    return Math.min(sum, Math.max(0, to - from));
  }

  /**
   * 从 [from] 起这一串醒着持续到什么时候：往前推 dist，遇到 ≥15 分钟安静就停，
   * 一直没安静就到记录结束。用来判断“醒着够不够久”。
   */
  private static awakeRunEnd(dist: AwakeSpan[], from: number, end: number): number {
    let at: number = from;
    for (let i = 0; i < dist.length; i++) {
      const d: AwakeSpan = dist[i];
      if (d.end <= at) {
        continue;
      }
      if (d.start - at >= RESLEEP) {
        return at;
      }
      at = Math.max(at, d.end);
    }
    return end;
  }

  /**
   * [from, to] 这 10 分钟窗口里满足几类证据（原版 WakeRules.kinds）：
   * 解锁（鸿蒙拿不到）、拔线、10 分钟内拿起 ≥3 次、10 分钟内亮屏累计 ≥2 分钟。
   */
  private static kindCount(ev: Evidence[], from: number, to: number): number {
    let unplug: boolean = false;
    let pickups: number = 0;
    let screenMs: number = 0;
    for (let i = 0; i < ev.length; i++) {
      const it: Evidence = ev[i];
      if (it.start < from || it.start > to) {
        continue;
      }
      if (it.kind === 'unplug') {
        unplug = true;
      } else if (it.kind === 'pickup') {
        pickups++;
      } else if (it.kind === 'screen') {
        const a: number = Math.max(it.start, from);
        const b: number = Math.min(it.end, to);
        if (b > a) {
          screenMs += b - a;
        }
      }
    }
    let kinds: number = 0;
    if (unplug) {
      kinds++;
    }
    if (pickups >= PICKUPS) {
      kinds++;
    }
    if (screenMs >= SCREEN_EVIDENCE) {
      kinds++;
    }
    return kinds;
  }

  /**
   * 起床时间往前回看 45 分钟：早上手机放着去洗漱会像“又安静了”，
   * 同一串早上的动作都算这次起床，取最早那一下。
   */
  private static lookBack(ev: Evidence[], from: number, floor: number): number {
    let wake: number = from;
    let moved: boolean = true;
    while (moved) {
      moved = false;
      for (let i = 0; i < ev.length; i++) {
        const it: Evidence = ev[i];
        if (it.start < wake && wake - it.start <= LOOKBACK && it.start >= floor &&
          SleepOnset.morning(SleepOnset.minuteOf(it.start))) {
          wake = it.start;
          moved = true;
          break;
        }
      }
    }
    return wake;
  }

  /**
   * 起床判定（对齐 WakeRules.shouldFinish / decide / atWindowEnd）：
   * - 夜里（18:00–5:00）的证据一律不算起床；
   * - 一串证据之后如果又安静满 15 分钟，那就是回笼觉，继续往后看；
   * - 早上 5:00–15:00 有 ≥2 类证据 → 直接定；否则要醒着满 30 分钟；
   * - 比平时起床早 60 分钟以上（或没有历史可比）→ 要连续醒着满 45 分钟，
   *   专门挡“凌晨 3 点看了眼手机就被判起床、睡眠被截短”；
   * - 记录结束时还停在早上的那串动作上，就把那串算起床（atWindowEnd）。
   */
  private static decideWake(ev: Evidence[], dist: AwakeSpan[], onset: number, end: number,
    usualWakeMinute: number): WakeDecision {
    const all: Evidence[] = [];
    for (let i = 0; i < ev.length; i++) {
      if (ev[i].start >= onset) {
        all.push(ev[i]);
      }
    }
    if (all.length === 0) {
      return { wakeMs: end, estimated: true };
    }

    let i: number = 0;
    while (i < all.length) {
      const clusterStart: number = all[i].start;
      const windowEnd: number = clusterStart + CLUSTER;
      let kinds: number = 0;
      // 窗口内所有证据一起数类型
      kinds = SleepOnset.kindCount(all, clusterStart, windowEnd);
      while (i < all.length && all[i].start <= windowEnd) {
        i++;
      }
      const minute: number = SleepOnset.minuteOf(clusterStart);
      if (SleepOnset.deepNight(minute)) {
        continue;
      }
      const runEnd: number = SleepOnset.awakeRunEnd(dist, clusterStart, end);
      const awakeLen: number = runEnd - clusterStart;
      const early: boolean = usualWakeMinute >= 0 && minute < usualWakeMinute - EARLY_MARGIN;
      // 还没有历史（不足 3 晚）时按“偏早”处理：宁可多等 15 分钟也不要把
      // “早上刷手机又睡着”当成起床，把这一夜截短。真起床的话，
      // 记录结束时 atWindowEnd 会把这串动作补成起床，时间点不丢。
      const noHistory: boolean = usualWakeMinute < 0;
      const need: number = (early || noHistory) ? EARLY_HOLD : SETTLE;
      const strong: boolean = SleepOnset.morning(minute) && kinds >= 2;
      if (strong || awakeLen >= need) {
        const wake: number = SleepOnset.lookBack(all, clusterStart, onset);
        return { wakeMs: wake, estimated: false };
      }
    }

    // 走到这里说明：要么最后一串在夜里（不该收尾），要么醒着时间不够（像起夜）。
    // 记录如果在早上结束，就把早上最后那串动作当起床；否则只能算到记录结束。
    const endMinute: number = SleepOnset.minuteOf(end);
    if (SleepOnset.morning(endMinute)) {
      let last: number = -1;
      for (let k = all.length - 1; k >= 0; k--) {
        if (SleepOnset.morning(SleepOnset.minuteOf(all[k].start))) {
          last = all[k].start;
          break;
        }
      }
      if (last >= 0 && end - last <= LOOKBACK + CLUSTER) {
        return { wakeMs: SleepOnset.lookBack(all, last, onset), estimated: false };
      }
    }
    return { wakeMs: end, estimated: true };
  }

  /**
   * @param usualWakeMinute 最近几晚起床时刻的中位数（本地分钟），<0 表示还没有历史可比。
   */
  static compute(s: SleepSession, usualWakeMinute: number = -1): OnsetResult {
    const start: number = s.startMs;
    const end: number = Math.max(s.endMs, s.startMs);
    const events: SleepEvent[] = s.events ?? [];
    const ev: Evidence[] = SleepOnset.evidenceOf(events);
    // 成簇的人声按“醒着说话”处理：破入睡安静、也计入醒来（入睡前的会被裁掉）
    const chatting: AwakeSpan[] = SleepOnset.talkClusters(events);
    const waking: AwakeSpan[] = [];
    for (let i = 0; i < ev.length; i++) {
      waking.push({ start: ev[i].start, end: ev[i].end });
    }
    for (let i = 0; i < chatting.length; i++) {
      waking.push({ start: chatting[i].start, end: chatting[i].end });
    }
    const dist: AwakeSpan[] = SleepOnset.disturbed(events, ev, chatting);

    // 1) 入睡：从记录起点找第一段 ≥15 分钟安静
    let quietAt: number = start;
    let onset: number = -1;
    for (let i = 0; i < dist.length; i++) {
      const d: AwakeSpan = dist[i];
      if (d.end < quietAt) {
        continue;
      }
      if (d.start - quietAt >= QUIET_ONSET) {
        onset = quietAt;
        break;
      }
      quietAt = Math.max(quietAt, d.end);
    }
    if (onset < 0 && end - quietAt >= QUIET_ONSET) {
      onset = quietAt;
    }

    // 2) 鼾声是“已经睡着”的硬证据；比上面算出来的更早就以鼾声为准
    let snoreAt: number = -1;
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind === 'snore' && e.feedback !== 'no') {
        if (snoreAt < 0 || e.startMs < snoreAt) {
          snoreAt = e.startMs;
        }
      }
    }
    let onsetEstimated: boolean = false;
    if (snoreAt >= 0 && (onset < 0 || snoreAt < onset)) {
      onset = snoreAt;
      onsetEstimated = false;
    } else if (onset < 0) {
      // 既没有醒来证据也没有鼾声：只能按记录起点算，明确标成估计
      onset = start;
      onsetEstimated = true;
    }
    onset = Math.min(Math.max(onset, start), end);

    // 3) 起床：走 WakeRules 的关卡，不再“最后一个动作就是起床”
    const decided: WakeDecision = SleepOnset.decideWake(ev, dist, onset, end, usualWakeMinute);
    let wake: number = Math.min(Math.max(decided.wakeMs, onset), end);
    const wakeEstimated: boolean = decided.estimated;

    // 4) 睡眠 = 起床 − 入睡 − 区间内醒着
    const merged: AwakeSpan[] = SleepOnset.merge(waking);
    const inside: AwakeSpan[] = [];
    let awakeCount: number = 0;
    for (let i = 0; i < merged.length; i++) {
      const m: AwakeSpan = merged[i];
      if (m.end <= onset || m.start >= wake) {
        continue;
      }
      const a: number = Math.max(m.start, onset);
      const b: number = Math.min(m.end, wake);
      if (b > a) {
        inside.push({ start: a, end: b });
        if (b - a >= AWAKE_MIN) {
          awakeCount++;
        }
      }
    }
    const awakeMs: number = SleepOnset.clipped(inside, onset, wake);
    const asleepMs: number = Math.max(0, (wake - onset) - awakeMs);

    return {
      bedMs: start,
      onsetMs: onset,
      wakeMs: wake,
      asleepMs: asleepMs,
      awakeMs: awakeMs,
      awakeCount: awakeCount,
      onsetEstimated: onsetEstimated,
      wakeEstimated: wakeEstimated,
      awake: inside,
      hasEvidence: merged.length > 0,
    };
  }

  /** 本地分钟，给“历史起床中位数”复用。 */
  static minuteOfMs(ms: number): number {
    return SleepOnset.minuteOf(ms);
  }

  /** 本地分钟的 HH:MM，日志/调试用。 */
  static clock(ms: number): string {
    if (ms <= 0) {
      return '--';
    }
    const d: Date = new Date(ms);
    return `${d.getHours()}:${pad2(d.getMinutes())}`;
  }
}
