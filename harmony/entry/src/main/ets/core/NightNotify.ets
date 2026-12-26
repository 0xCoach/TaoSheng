/**
 * #245 夜间本机通知：
 *  - 早上“要记一下梦吗？”：一夜结束后 30 分钟内最多一次（nightDreamPrompt）。
 *  - 睡眠周报出稿：一条本机通知（受 nightWeeklyReport && nightIncludeInPush 控制）。
 * 点通知只负责拉起 App（与现有 StarWatch 一致，不额外引 WantAgent 路由）。
 */
import { common } from '@kit.AbilityKit';
import { notificationManager } from '@kit.NotificationKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SleepSession, SleepStore } from './SleepStore';
import { NightWeekReport } from './NightWeek';
import { AppFlags } from './Settings';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const DREAM_NOTIFY_ID: number = 2071;
const WEEK_NOTIFY_ID: number = 2072;
const DREAM_WINDOW_MS: number = 30 * 60 * 1000;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function dur(ms: number): string {
  const m: number = Math.max(0, Math.floor(ms / 60000));
  return m >= 60 ? `${Math.floor(m / 60)}小时${m % 60}分` : `${m}分`;
}

export class NightNotify {
  private static async publish(id: number, title: string, text: string, extra: string): Promise<boolean> {
    try {
      const enabled: boolean = await notificationManager.isNotificationEnabled();
      if (!enabled) {
        log('night_notify_off', id);
        return false;
      }
      const request: notificationManager.NotificationRequest = {
        id: id,
        content: {
          notificationContentType: notificationManager.ContentType.NOTIFICATION_CONTENT_BASIC_TEXT,
          normal: {
            title: title,
            text: text,
            additionalText: extra,
          },
        },
        tapDismissed: true,
      };
      await notificationManager.publish(request);
      return true;
    } catch (e) {
      const err = e as BusinessError;
      log('night_notify_error', `${id}:${err.code}:${err.message}`);
      return false;
    }
  }

  /**
   * 检查刚结束的夜：结束 30 分钟内、尚未提醒过 → 发“要记一下梦吗？”。
   * 返回本次提醒的夜数。
   */
  static async promptDreams(ctx: common.Context, now: number = Date.now()): Promise<number> {
    if (!AppFlags.nightDreamPrompt) {
      return 0;
    }
    let sent: number = 0;
    const list: SleepSession[] = SleepStore.list(ctx);
    for (let i = 0; i < list.length; i++) {
      const s: SleepSession = list[i];
      if (s.state !== 'done' && s.state !== 'interrupted') {
        continue;
      }
      if (s.feedback === 'awake' || s.endMs <= 0) {
        continue;
      }
      if (s.dreamPromptAt !== undefined && s.dreamPromptAt > 0) {
        continue;
      }
      const gap: number = now - s.endMs;
      if (gap < 0 || gap > DREAM_WINDOW_MS) {
        continue;
      }
      const ok: boolean = await NightNotify.publish(DREAM_NOTIFY_ID,
        '昨晚 · 要记一下梦吗？', '点开涛声，在睡眠报告里记一句梦。', '只记文字，不上传录音');
      if (ok) {
        s.dreamPromptAt = now;
        SleepStore.save(ctx, s);
        sent++;
        log('night_dream_prompt_sent', `${s.id}:${Math.round(gap / 1000)}s`);
      } else {
        // 通知没开时不标记，等用户打开通知后仍在 30 分钟窗口内可补发；超出窗口自然放弃。
        break;
      }
    }
    return sent;
  }

  static async weeklyReport(ctx: common.Context, r: NightWeekReport): Promise<boolean> {
    if (!AppFlags.nightWeeklyReport || !AppFlags.nightIncludeInPush) {
      return false;
    }
    const ok: boolean = await NightNotify.publish(WEEK_NOTIFY_ID, `睡眠周报 · ${r.label}`,
      `上周记录了 ${r.nights} 晚，平均睡眠 ${dur(r.avgSleepMs)}。${r.finding}`, '点开涛声查看周报');
    if (ok) {
      log('night_week_notified', r.label);
    }
    return ok;
  }
}
