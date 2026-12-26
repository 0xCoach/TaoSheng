/**
 * #190 自动睡眠窗口运行时：把原版 NightStore.automaticWindow 的取样链路接到 Harmony。
 *
 * 取最近 14 天（含今天，按起床日）的可信完整夜：
 *  - 已结束的会话（排除正在 recording/ending 的当前夜）；
 *  - 自动暂定未确认（auto=true 且 confirmed!=true）的夜不算样本；
 *  - NightTrend 判定有效（pcm 事件、连续 ≥1 小时、实际睡 ≥1 小时、用户没标“没睡”）；
 *  - 排除 wake 只是推算出来的夜（wakeEstimated=true）；
 *  - 排除 Rough 级大缺口（同夜缺口 ≥30 分钟）；
 *  - 套用用户手动改过的入睡/起床（night_times.json），与报告口径一致。
 * 取本地分钟交给纯函数 SleepWindows.automatic（跨午夜中位数 + 前后余量 + 30 分取整 + 480–1080 钳制）。
 *
 * 原版数据来自 Room Flow，新夜 Ready 后自动重算；Harmony 用文件存储，在进入录音页、
 * 回前台、设置页刷新以及睡眠收口后显式 refresh，凌晨换日由 tick 里的 refreshIfNeeded 兜住。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppFlags } from './Settings';
import { NightPoint, NightTrend } from './NightTrend';
import { SleepSession, SleepStore } from './SleepStore';
import { NightSample, NightWindow, SleepWindow, SleepWindows } from './NightWindow';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
/** 原版 NightPresentation 的 Rough 判定：同夜记录缺口合计 ≥30 分钟只作参考，不进作息学习。 */
const ROUGH_GAP_MS: number = 30 * 60 * 1000;

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

export class NightAuto {
  private static autoWin: SleepWindow = SleepWindows.fallback();
  private static loadedDay: string = '';
  private static samples: number = 0;

  private static dayKey(nowMs: number): string {
    const d: Date = new Date(nowMs);
    return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
  }

  private static minuteOfDay(ms: number): number {
    const d: Date = new Date(ms);
    return d.getHours() * 60 + d.getMinutes();
  }

  /** 从会话/修正文件采集作息样本；口径见文件头。 */
  static collectSamples(ctx: common.Context, now: number = Date.now()): NightSample[] {
    const all: SleepSession[] = SleepStore.list(ctx);
    const usable: SleepSession[] = [];
    for (let i: number = 0; i < all.length; i++) {
      const s: SleepSession = all[i];
      // 当前正在录的夜还没收口，不能当历史作息。
      if (s.state === 'recording' || s.state === 'ending') {
        continue;
      }
      // 自动进入但还没确认（暂定期被中断）的夜不算可信样本；手动开的夜没有 auto 标记，照常看 valid。
      if (s.auto === true && s.confirmed !== true) {
        continue;
      }
      usable.push(s);
    }
    const points: NightPoint[] = NightTrend.build(usable);
    NightTrend.applyOverrides(points, NightTrend.loadOverrides(ctx));
    const recent: NightPoint[] = NightTrend.window(points, SleepWindows.AUTO_DAYS, now);
    const out: NightSample[] = [];
    for (let i: number = 0; i < recent.length; i++) {
      const p: NightPoint = recent[i];
      if (!p.valid || p.onsetMs <= 0 || p.wakeMs <= 0) {
        continue;
      }
      if (p.wakeEstimated) {
        continue;
      }
      if (p.gapMs >= ROUGH_GAP_MS) {
        continue;
      }
      out.push({ onset: NightAuto.minuteOfDay(p.onsetMs), wake: NightAuto.minuteOfDay(p.wakeMs) });
    }
    return out;
  }

  /** 立即重算自动窗口并缓存（写 hilog 供真机诊断）。 */
  static refresh(ctx: common.Context, now: number = Date.now()): SleepWindow {
    const samples: NightSample[] = NightAuto.collectSamples(ctx, now);
    const win: SleepWindow = SleepWindows.automatic(samples);
    NightAuto.autoWin = win;
    NightAuto.samples = samples.length;
    NightAuto.loadedDay = NightAuto.dayKey(now);
    hilog.info(DOMAIN, TAG, '[TAOSHENG] night_auto_window=%{public}s:samples=%{public}d:learned=%{public}d:day=%{public}s',
      NightWindow.label(win.startMinute, win.endMinute), samples.length,
      samples.length >= SleepWindows.AUTO_MIN_NIGHTS ? 1 : 0, NightAuto.loadedDay);
    return win;
  }

  /** 换日时重算；同一天复用缓存（Record tick 每 10 秒可调用，不读盘）。 */
  static refreshIfNeeded(ctx: common.Context, now: number = Date.now()): SleepWindow {
    if (NightAuto.loadedDay !== NightAuto.dayKey(now)) {
      return NightAuto.refresh(ctx, now);
    }
    return NightAuto.autoWin;
  }

  static autoWindow(): SleepWindow {
    return NightAuto.autoWin;
  }

  static sampleCount(): number {
    return NightAuto.samples;
  }

  static learned(): boolean {
    return NightAuto.samples >= SleepWindows.AUTO_MIN_NIGHTS;
  }

  /** 当前生效窗：自动档用学习值，自己设档用手动档（AppFlags 由 Settings.load 写入）。 */
  static currentWindow(): SleepWindow {
    return SleepWindows.resolve(AppFlags.nightAuto, NightAuto.autoWin,
      AppFlags.nightStartMin, AppFlags.nightEndMin);
  }

  static currentLabel(): string {
    const w: SleepWindow = NightAuto.currentWindow();
    return NightWindow.label(w.startMinute, w.endMinute);
  }

  static autoLabel(): string {
    return NightWindow.label(NightAuto.autoWin.startMinute, NightAuto.autoWin.endMinute);
  }
}
