/**
 * N6 夜间上下文事件：结算侧的“记录缺口”与“翻身”统计。
 *
 * 分工（为什么这么切）：
 * - 鼾声中断、巨响必须实时看 2 秒电平轨迹，已放在 SleepDetectWorker 里产出事件；
 * - 记录缺口只能在段确定后算，比心跳信号更可靠（进程被杀时心跳自己也没了）；
 * - 翻身每秒都在动，整夜落事件会把存储和写 IO 拖垮，只在 SleepTracker 内存计数、
 *   随 30 秒 tick 落一次 summary。
 * 这样医生报告新增的每个数字都有可复核来源，且不给夜间链路加常驻开销。
 */
import { SleepEvent } from './SleepStore';

export interface NightSpan {
  startMs: number;
  endMs: number;
}

export interface BreakResult {
  /** 次数。 */
  count: number;
  /** 最长的一段时间（毫秒）。 */
  maxMs: number;
  /** 总时长（毫秒）。 */
  totalMs: number;
  /** 每段的区间，报告可标在时间轴上。 */
  spans: NightSpan[];
}

export class NightEvents {
  /** 记录段之间的空档超过 5 分钟才提示“记录中断”，几秒的写入延迟不算。 */
  static readonly GAP_MIN: number = 300000;

  /** 旧链路（只有 snore/talk 事件）的报告口径：按事件算巨响，供兼容旧数据。 */
  static readonly LOUD_DB: number = 25;
  static readonly LOUD_MAX_MS: number = 5000;
  static readonly LOUD_SPEECH_MAX: number = 0.45;

  /**
   * 记录缺口：同一夜里两段真实录音之间的空档。
   * 空档里既没有声音也没有动作，不能当“在睡”，报告必须把这段标成“没记到”。
   */
  static gaps(segs: number[]): BreakResult {
    const res: BreakResult = { count: 0, maxMs: 0, totalMs: 0, spans: [] };
    for (let i = 2; i + 1 < segs.length; i += 2) {
      const prevEnd: number = segs[i - 1];
      const nextStart: number = segs[i];
      const gap: number = nextStart - prevEnd;
      if (gap >= NightEvents.GAP_MIN) {
        res.count++;
        res.totalMs += gap;
        res.maxMs = Math.max(res.maxMs, gap);
        res.spans.push({ startMs: prevEnd, endMs: nextStart });
      }
    }
    return res;
  }

  /**
   * 旧数据兼容：早期版本没有实时巨响事件，只能用“未确认为人声、时长 ≤5 秒、比背景高 25dB”的段估算。
   * 新数据优先用 summary.loudCount（worker 实时判定，含冷却去重）。
   */
  static louds(events: SleepEvent[]): number {
    let n: number = 0;
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind === 'loud') {
        n++;
        continue;
      }
      if (e.kind !== 'talk' || e.label === 'talk' || e.label === 'media' || e.mine) {
        continue;
      }
      const dur: number = e.endMs - e.startMs;
      if (dur <= 0 || dur > NightEvents.LOUD_MAX_MS) {
        continue;
      }
      if ((e.aboveDb ?? 0) < NightEvents.LOUD_DB) {
        continue;
      }
      if ((e.speechScore ?? 1) >= NightEvents.LOUD_SPEECH_MAX) {
        continue;
      }
      n++;
    }
    return n;
  }

  /** 翻身次数：来自 summary 的加速度计计数（不落事件，只计数）。 */
  static turnsOf(turnCount: number): number {
    return turnCount > 0 ? Math.round(turnCount) : 0;
  }
}
