/**
 * 自动睡眠「允许进入 / 暂定期」时间窗（#190 对齐原版 SleepWindows）。
 *
 * 铁律（#189「6 点假起床」教训）：这个窗口只决定——
 *  1. 什么时段允许自动开始睡眠判定（sleepGate / maybeAutoSwitchRecordingToSleep）；
 *  2. 尚未确认的「暂定期」出窗时撤销本次尝试。
 * 绝不能用它硬停一段【已确认】的睡眠：已确认会话只能由醒来证据（WakeRules）
 * 或 18 小时超长保护收口，否则晚起的人会在固定端点被谎报起床。
 *
 * 自动档口径与原版 SleepWindows.automatic 逐项一致：
 *   - 取最近 14 天里可信的完整夜（Good/Fair），至少 7 晚才学习，否则 fallback；
 *   - 入睡/起床各取跨午夜中位数（在最大空档处切开一天）；
 *   - 开始 = 中位入睡 - 120 分钟；结束 = 中位入睡 + 夜长 + 240 分钟；
 *   - 两个端点四舍五入到最近 30 分钟；总时长钳制在 480–1080 分钟；
 *   - 记满 7 晚之前 fallback = 20:00 – 次日 12:00（原版 SleepWindows.fallback）。
 *
 * 分钟口径：0..1439；end <= start 表示跨午夜（如 20:00–次日 12:00）；
 * start === end 与 Quiet 停录时段一致按「全天」兜底（正常 UI 不主动制造相等值）。
 */
export interface SleepWindow {
  startMinute: number;
  endMinute: number;
  auto: boolean;
}

/** 一晚用于学习作息的样本：本地分钟（0..1439）。 */
export interface NightSample {
  onset: number;
  wake: number;
}

export class NightWindow {
  static readonly DEFAULT_START_MIN: number = 20 * 60;
  static readonly DEFAULT_END_MIN: number = 12 * 60;

  /** 非法分钟回落 dft；合法值取整。 */
  static cleanMinute(v: number, dft: number): number {
    if (typeof v !== 'number' || !Number.isFinite(v)) {
      return dft;
    }
    const n: number = Math.floor(v);
    if (n < 0 || n > 1439) {
      return dft;
    }
    return n;
  }

  /**
   * 某一分钟是否落在允许窗内（区间左闭右开）。
   * 与旧 Record.inAutoWindow 逐分支等价：s < e 为普通区间；否则按跨午夜 OR；
   * s === e 时 OR 覆盖全天（沿用旧实现与 Quiet「start===end 全天」口径）。
   */
  static contains(minute: number, start: number, end: number): boolean {
    const m: number = NightWindow.cleanMinute(minute, -1);
    const s: number = NightWindow.cleanMinute(start, NightWindow.DEFAULT_START_MIN);
    const e: number = NightWindow.cleanMinute(end, NightWindow.DEFAULT_END_MIN);
    if (m < 0) {
      return false;
    }
    if (s < e) {
      return m >= s && m < e;
    }
    return m >= s || m < e;
  }

  /** 人类可读区间，跨午夜结束加「次日」。 */
  static label(start: number, end: number): string {
    const s: number = NightWindow.cleanMinute(start, NightWindow.DEFAULT_START_MIN);
    const e: number = NightWindow.cleanMinute(end, NightWindow.DEFAULT_END_MIN);
    return `${NightWindow.clock(s)} – ${e <= s ? '次日 ' : ''}${NightWindow.clock(e)}`;
  }

  /** 分钟 → HH:mm。 */
  static clock(m: number): string {
    const n: number = NightWindow.cleanMinute(m, 0);
    const h: number = Math.floor(n / 60);
    const mm: number = n % 60;
    return `${h < 10 ? '0' : ''}${h}:${mm < 10 ? '0' : ''}${mm}`;
  }
}

/**
 * 原版 SleepWindows 的纯函数版本（无 @kit/import，可在 Node 里直接跑真身自测）。
 */
export class SleepWindows {
  /** 自动时段在平时入睡前、起床后各留的余量（分钟）。 */
  static readonly AUTO_BEFORE_MIN: number = 120;
  static readonly AUTO_AFTER_MIN: number = 240;
  static readonly AUTO_MIN_NIGHTS: number = 7;
  static readonly AUTO_DAYS: number = 14;
  static readonly AUTO_ROUND_MIN: number = 30;
  static readonly AUTO_MIN_DURATION_MIN: number = 480;
  static readonly AUTO_MAX_DURATION_MIN: number = 1080;

  /** 样本不足 7 晚的默认窗：20:00 – 次日 12:00（原版 fallback）。 */
  static fallback(): SleepWindow {
    return {
      startMinute: NightWindow.DEFAULT_START_MIN,
      endMinute: NightWindow.DEFAULT_END_MIN,
      auto: true,
    };
  }

  /**
   * 跨午夜中位数：先按一天内最大空档把样本切开，再把切开点之前的分钟
   * 加 1440 拉到同一侧，取普通中位数后折回 0..1439。与原版 medianMinute 同逻辑。
   */
  private static medianMinute(minutes: number[]): number {
    const sorted: number[] = minutes.slice();
    sorted.sort((a: number, b: number) => a - b);
    const last: number = sorted.length - 1;
    let cut: number = 0;
    let bestGap: number = -1;
    for (let i: number = 0; i <= last; i++) {
      const next: number = i === last ? sorted[0] + 1440 : sorted[i + 1];
      const gap: number = next - sorted[i];
      // 与原版 maxBy 一致：相等时保留第一个最大空档。
      if (gap > bestGap) {
        bestGap = gap;
        cut = i;
      }
    }
    const first: number = sorted[(cut + 1) % sorted.length];
    const lifted: number[] = [];
    for (let i: number = 0; i < sorted.length; i++) {
      lifted.push(sorted[i] < first ? sorted[i] + 1440 : sorted[i]);
    }
    lifted.sort((a: number, b: number) => a - b);
    const mid: number = Math.floor(lifted.length / 2);
    const median: number = lifted.length % 2 === 1
      ? lifted[mid]
      : Math.floor((lifted[mid - 1] + lifted[mid]) / 2);
    return median % 1440;
  }

  /** 四舍五入到最近 30 分钟（与原版 (minute + 15) / 30 * 30 的整数除法一致）。 */
  private static round30(minute: number): number {
    return Math.floor((minute + 15) / 30) * 30;
  }

  /**
   * 按最近可信作息学习自动夜里窗口。
   * 与原版 SleepWindows.automatic 逐项一致；样本 < 7 直接返回 fallback。
   */
  static automatic(samples: NightSample[]): SleepWindow {
    if (samples.length < SleepWindows.AUTO_MIN_NIGHTS) {
      return SleepWindows.fallback();
    }
    const onsets: number[] = [];
    const wakes: number[] = [];
    for (let i: number = 0; i < samples.length; i++) {
      onsets.push(samples[i].onset);
      wakes.push(samples[i].wake);
    }
    const onset: number = SleepWindows.medianMinute(onsets);
    const wake: number = SleepWindows.medianMinute(wakes);
    const start: number = SleepWindows.round30(onset + 1440 - SleepWindows.AUTO_BEFORE_MIN);
    const sleep: number = (wake - onset + 1440) % 1440;
    const end: number = SleepWindows.round30(onset + 1440 + sleep + SleepWindows.AUTO_AFTER_MIN);
    const span: number = end - start;
    const duration: number = Math.max(SleepWindows.AUTO_MIN_DURATION_MIN,
      Math.min(SleepWindows.AUTO_MAX_DURATION_MIN, span));
    return {
      startMinute: start % 1440,
      endMinute: (start + duration) % 1440,
      auto: true,
    };
  }

  /** 设置解析：自动档用学习值，手动档用用户填的起止分钟。 */
  static resolve(autoOn: boolean, auto: SleepWindow, manualStart: number, manualEnd: number): SleepWindow {
    if (autoOn) {
      return auto;
    }
    return { startMinute: manualStart, endMinute: manualEnd, auto: false };
  }
}
