/**
 * 鼾声中断提示：对齐原版 app.resound.night.NightInsightsRules.SnoreBreaks.shouldRemind
 * 与 NightHome.BreakNotice（reference/src1213/TaoSheng）。
 *
 * 原版口径（一条条照抄，不自行发挥）：
 *   - 文案固定：NOTICE 那一句，不写医学结论，只说“可以找医生做一次睡眠检查”；
 *   - 只在近 7 夜里有 ≥3 个“可统计的夜”换算下来每小时中断 ≥5 次时才提示；
 *     可统计 = 可信度 Good/Fair 且睡眠 > 0（鸿蒙对应 NightPoint.valid 且 sleepMs > 0）；
 *   - 30 天最多提示一次：上次提示时间距今 <30 天就不再提示；
 *   - 用户点过「不再提示」（muted）就永久不再提示；
 *   - 设置里关掉「鼾声中断提醒」也不提示（原版 breakReminder 默认 true）。
 *
 * 鸿蒙差异（有意）：
 *   - 原版把 notice 写进 Room 的 NightNoticeRow；鸿蒙没有 Room，写 files/sleep/break_notice.json，
 *     一份就够（原版也是同一条 notice 反复读，不按夜存历史）；
 *   - 原版 notice 里带 notice-night-<id> 决定“哪一夜的报告顶部显示”；鸿蒙用起床日 day 代替 id，
 *     页面按会话 id 前 8 位（yyyyMMdd）换算成同一天再比，避免两套 id 混用；
 *   - 趋势数据由 NightTrend.load 归夜，这里只吃它的输出，不自己拼会话。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { NightPoint, NightTrend } from './NightTrend';
import { SleepSession, SleepStore } from './SleepStore';
import { AppFlags } from './Settings';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 原版 SnoreBreaks.NOTICE，一个字都不改。 */
export const BREAK_NOTICE: string =
  '最近几晚鼾声中断比较多，如果白天也常犯困，可以找医生做一次睡眠检查。';

/** 原版 30 * 86_400_000：同一提示最多 30 天一次。 */
export const BREAK_REMIND_GAP_MS: number = 30 * 86400000;
/** 原版 snoreBreaks*3_600_000/sleepMillis >= 5：折算每小时中断次数门槛。 */
export const BREAK_PER_HOUR_MIN: number = 5;
/** 原版 count{...} >= 3。 */
export const BREAK_NIGHTS_MIN: number = 3;
/** 原版 take(7)：只看最近 7 夜。 */
export const BREAK_LOOK_NIGHTS: number = 7;

export interface BreakNoticeState {
  /** 提示时刻（毫秒）；0=从没提示过。 */
  at: number;
  /** 用户点过「不再提示」。 */
  muted: boolean;
  /** 这一条提示挂在哪一夜（起床日 yyyy-MM-dd）。 */
  day: string;
  /**
   * 那一夜的主会话 id（原版 notice 里存的是 notice-night-<id>）。
   * 同一天可能有好几场（整夜 + 白天随手录的几分钟），只按日期挂会把提示
   * 贴到那种 8 分钟的碎记录上——真机验收时就撞到了。有 id 就精确到那一场。
   */
  nightId: string;
}

export class NightBreak {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/sleep/break_notice.json`;
  }

  private static empty(): BreakNoticeState {
    return { at: 0, muted: false, day: '', nightId: '' };
  }

  static load(ctx: common.Context): BreakNoticeState {
    const out: BreakNoticeState = NightBreak.empty();
    try {
      const p: string = NightBreak.path(ctx);
      if (!fileIo.accessSync(p)) {
        // 第一次进来就把文件立住：一是让“从没提示过”这件事也有明确状态，
        // 二是排查/自测时能直接覆盖这一份，不用等命中条件才生成。
        NightBreak.save(ctx, out);
        return out;
      }
      const rd = JSON.parse(fileIo.readTextSync(p)) as BreakNoticeState;
      if (rd === null || rd === undefined) {
        return out;
      }
      const at: number = rd.at as number;
      out.at = at > 0 ? at : 0;
      out.muted = rd.muted === true;
      out.day = rd.day ? rd.day : '';
      out.nightId = rd.nightId ? rd.nightId : '';
      return out;
    } catch (e) {
      log('break_notice_load_error', `${e}`);
      return out;
    }
  }

  static save(ctx: common.Context, st: BreakNoticeState): void {
    try {
      const dir: string = `${ctx.filesDir}/sleep`;
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
      const fp = fileIo.openSync(NightBreak.path(ctx),
        fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.CREATE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(fp.fd, JSON.stringify(st));
      fileIo.fsyncSync(fp.fd);
      fileIo.closeSync(fp);
    } catch (e) {
      log('break_notice_save_error', `${e}`);
    }
  }

  /** 用户点「不再提示」：muted 永久落盘。 */
  static mute(ctx: common.Context): BreakNoticeState {
    const st: BreakNoticeState = NightBreak.load(ctx);
    st.muted = true;
    st.at = Date.now();
    NightBreak.save(ctx, st);
    log('break_notice_mute', `day=${st.day}`);
    return st;
  }

  /**
   * 原版 shouldRemind 的逐条翻译。
   * nights 允许乱序，这里按日期降序取最近 7 夜，与原版 sortedByDescending{date}.take(7) 一致。
   */
  static shouldRemind(nights: NightPoint[], at: number, lastAt: number, muted: boolean): boolean {
    if (muted) {
      return false;
    }
    if (lastAt > 0 && at - lastAt < BREAK_REMIND_GAP_MS) {
      return false;
    }
    const sorted: NightPoint[] = nights.slice();
    sorted.sort((a: NightPoint, b: NightPoint) => (a.day < b.day ? 1 : (a.day > b.day ? -1 : 0)));
    const look: NightPoint[] = sorted.slice(0, BREAK_LOOK_NIGHTS);
    let hit: number = 0;
    for (let i = 0; i < look.length; i++) {
      const p: NightPoint = look[i];
      if (!p.valid || !(p.sleepMs > 0)) {
        continue;
      }
      if (p.breaks * 3600000.0 / p.sleepMs >= BREAK_PER_HOUR_MIN) {
        hit += 1;
      }
    }
    return hit >= BREAK_NIGHTS_MIN;
  }

  /**
   * 结算后调用：满足条件就当场写一条 notice（30 天一次），并记在哪一夜。
   * 返回最新状态，调用方不用再 load 一次。
   */
  static evaluate(ctx: common.Context, at: number = Date.now()): BreakNoticeState {
    const st: BreakNoticeState = NightBreak.load(ctx);
    if (st.muted || !NightBreak.enabled(ctx)) {
      return st;
    }
    let points: NightPoint[] = [];
    try {
      points = NightTrend.load(ctx);
    } catch (e) {
      log('break_notice_trend_error', `${e}`);
      return st;
    }
    if (!NightBreak.shouldRemind(points, at, st.at, st.muted)) {
      return st;
    }
    let lastDay: string = '';
    for (let i = 0; i < points.length; i++) {
      if (points[i].day > lastDay) {
        lastDay = points[i].day;
      }
    }
    const next: BreakNoticeState = {
      at: at, muted: false, day: lastDay, nightId: NightBreak.mainNightOf(ctx, lastDay)
    };
    NightBreak.save(ctx, next);
    log('break_notice_set', `${at}:${lastDay}:${next.nightId}`);
    return next;
  }

  /**
   * 同一天里挑“那一夜”的主会话：时长最长的那场（碎记录永远比整夜短）。
   * 一天只有一场就是它自己；一场都没有（比如被清理）就返回空，退回按日期挂。
   */
  private static mainNightOf(ctx: common.Context, day: string): string {
    if (day.length === 0) {
      return '';
    }
    let bestId: string = '';
    let bestMs: number = -1;
    try {
      const all: SleepSession[] = SleepStore.list(ctx);
      for (let i = 0; i < all.length; i++) {
        const s: SleepSession = all[i];
        if (NightBreak.dayOfKey(s.id) !== day) {
          continue;
        }
        const span: number = s.endMs - s.startMs;
        if (span > bestMs) {
          bestMs = span;
          bestId = s.id;
        }
      }
    } catch (e) {
      log('break_notice_main_error', `${e}`);
    }
    return bestId;
  }

  /**
   * 报告里要不要显示这条提示（对应原版 NightDetail.breakNotice）。
   * nightKey 传会话 id 前 8 位（yyyyMMdd）或 NightPoint.day（yyyy-MM-dd），两种都认。
   */
  static noticeFor(ctx: common.Context, nightKey: string, enabled: boolean): string {
    if (!enabled) {
      return '';
    }
    const st: BreakNoticeState = NightBreak.load(ctx);
    if (st.muted || !(st.at > 0) || st.day.length === 0) {
      return '';
    }
    // 有主会话 id 就精确比（同一天可能有好几场），没有才退回按日期比。
    if (st.nightId.length > 0) {
      return nightKey === st.nightId ? BREAK_NOTICE : '';
    }
    const day: string = NightBreak.dayOfKey(nightKey);
    return day === st.day ? BREAK_NOTICE : '';
  }

  /** 把 yyyyMMdd / yyyyMMdd-HHmmss / yyyy-MM-dd 统一成 yyyy-MM-dd。 */
  static dayOfKey(key: string): string {
    if (key.length >= 10 && key.charAt(4) === '-') {
      return key.substring(0, 10);
    }
    if (key.length >= 8) {
      return `${key.substring(0, 4)}-${key.substring(4, 6)}-${key.substring(6, 8)}`;
    }
    return '';
  }

  /** 设置开关（原版 breakReminder，默认开）。包一层 try，避免设置未加载时把报告卡打死。 */
  private static enabled(ctx: common.Context): boolean {
    try {
      return AppFlags.breakReminder;
    } catch (e) {
      return true;
    }
  }
}
