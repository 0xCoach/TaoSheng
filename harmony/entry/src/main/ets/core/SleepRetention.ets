/**
 * #245 夜间片段保留策略（对齐原版 NightSettings 页脚与 NightSheet.keepUntil）：
 *   - 用户确认过“是”的录音（feedback = snore / talk / yes）保留 90 天；
 *   - 其余录音（未确认、待确认、已否决“不是”、巨响等）保留 7 天；
 *   - 到期只删事件片段 WAV，保留 meta/统计/事件时间，趋势与周报不受影响。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SleepEvent, SleepSession, SleepStore } from './SleepStore';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export class SleepRetention {
  static readonly KEEP_UNCONFIRMED_MS: number = 7 * 86400000;
  static readonly KEEP_CONFIRMED_MS: number = 90 * 86400000;

  static isConfirmed(e: SleepEvent): boolean {
    return e.feedback === 'snore' || e.feedback === 'talk' || e.feedback === 'yes';
  }

  static keepUntil(e: SleepEvent): number {
    const base: number = e.endMs > 0 ? e.endMs : e.startMs;
    return base + (SleepRetention.isConfirmed(e) ? SleepRetention.KEEP_CONFIRMED_MS : SleepRetention.KEEP_UNCONFIRMED_MS);
  }

  /** 清理到期的夜间片段，返回删除的文件数。幂等，可在启动/进睡眠页/定时节拍里反复调。 */
  static prune(ctx: common.Context, now: number = Date.now()): number {
    let removed: number = 0;
    let sessions: SleepSession[] = [];
    try {
      sessions = SleepStore.list(ctx);
    } catch (e) {
      log('sleep_retention_list_error', `${e}`);
      return 0;
    }
    for (let i = 0; i < sessions.length; i++) {
      const s: SleepSession = sessions[i];
      const events: SleepEvent[] = s.events ?? [];
      let changed: boolean = false;
      for (let k = 0; k < events.length; k++) {
        const e: SleepEvent = events[k];
        if (e.clip === '' || now < SleepRetention.keepUntil(e)) {
          continue;
        }
        try {
          const p: string = SleepStore.clipAbs(ctx, s, e.clip);
          if (fileIo.accessSync(p)) {
            fileIo.unlinkSync(p);
          }
          removed++;
        } catch (err) {
          log('sleep_retention_unlink_error', `${s.id}:${e.clip}:${err}`);
        }
        e.clip = '';
        e.bytes = 0;
        changed = true;
      }
      if (changed) {
        SleepStore.save(ctx, s);
      }
    }
    if (removed > 0) {
      log('sleep_retention_pruned', removed);
    }
    return removed;
  }
}
