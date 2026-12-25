/**
 * 到期待办本地提醒：只对「未完成 + due 可解析 + 已到期/15 分钟内到期」发系统通知。
 * 去重键 = 待办 id + due，同一版本只提醒一次；App 冷启动/回前台时检查。
 * 这是本地通知，不依赖坚果云；App 被系统彻底杀掉时无法主动唤醒，属当前 MVP 边界。
 */
import { notificationManager } from '@kit.NotificationKit';
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { MemoryStore, TodoItem } from './MemoryStore';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const SENT_FILE: string = 'todo_notify.json';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface SentBox {
  keys: string[];
}

function parseDue(s: string): number {
  const t: string = s.trim();
  if (t.length >= 16 && t.charAt(4) === '-' && t.charAt(10) === ' ') {
    const y: number = Number(t.substring(0, 4));
    const mo: number = Number(t.substring(5, 7)) - 1;
    const d: number = Number(t.substring(8, 10));
    const h: number = Number(t.substring(11, 13));
    const mi: number = Number(t.substring(14, 16));
    return new Date(y, mo, d, h, mi, 0).getTime();
  }
  if (t.length === 10 && t.charAt(4) === '-') {
    const y: number = Number(t.substring(0, 4));
    const mo: number = Number(t.substring(5, 7)) - 1;
    const d: number = Number(t.substring(8, 10));
    return new Date(y, mo, d, 9, 0, 0).getTime();
  }
  return 0;
}

export class TodoReminder {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/${SENT_FILE}`;
  }

  /** 读到点引擎发过的键（due_sent.json），用于跨通道去重。 */
  private static loadEngineSent(ctx: common.Context): string[] {
    try {
      const p: string = `${ctx.filesDir}/due_sent.json`;
      if (!fileIo.accessSync(p)) {
        return [];
      }
      const box: SentBox = JSON.parse(fileIo.readTextSync(p)) as SentBox;
      return box.keys !== undefined && box.keys !== null ? box.keys : [];
    } catch (e) {
      return [];
    }
  }

  private static loadSent(ctx: common.Context): string[] {    try {
      const p: string = TodoReminder.path(ctx);
      if (!fileIo.accessSync(p)) {
        return [];
      }
      const text: string = fileIo.readTextSync(p);
      const box: SentBox = JSON.parse(text) as SentBox;
      return box.keys !== undefined && box.keys !== null ? box.keys : [];
    } catch (e) {
      return [];
    }
  }

  private static saveSent(ctx: common.Context, keys: string[]): void {
    try {
      const keep: string[] = keys.length > 200 ? keys.slice(keys.length - 200) : keys;
      const box: SentBox = { keys: keep };
      const f: fileIo.File = fileIo.openSync(TodoReminder.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(box));
      fileIo.closeSync(f);
    } catch (e) {
      log('todo_notify_save_error', `${e}`);
    }
  }

  /** 返回本次新提醒的条数，便于页面显示。 */
  static async check(ctx: common.UIAbilityContext): Promise<number> {
    const now: number = Date.now();
    let todos: TodoItem[] = [];
    try {
      todos = MemoryStore.listTodos(ctx, false);
    } catch (e) {
      return 0;
    }
    // 与到点引擎共用去重键：同一条待办已被 lead/eve/strong 提醒过，这里就不重复发，
    // 避免"到点横幅 + 已到期汇总"两条通知同时打到用户脸上。
    const engineSent: string[] = TodoReminder.loadEngineSent(ctx);
    const sent: string[] = TodoReminder.loadSent(ctx);
    const fresh: TodoItem[] = [];
    for (let i = 0; i < todos.length; i++) {
      const it: TodoItem = todos[i];
      if (it.done) {
        continue;
      }
      const due: number = parseDue(it.due);
      if (due === 0 || due > now + 15 * 60 * 1000) {
        continue;
      }
      const key: string = `${it.id}|${it.due.trim()}`;
      const trimmed: string = it.due.trim();
      const coveredByEngine: boolean = engineSent.some((k: string) =>
        (k.startsWith(`strong|${it.id}|`) || k.startsWith(`lead|${it.id}|`) || k.startsWith(`eve|${it.id}|`)) &&
          k.indexOf(trimmed) >= 0);
      if (!sent.includes(key) && !coveredByEngine) {
        fresh.push(it);
      }
    }
    if (fresh.length === 0) {
      return 0;
    }
    try {
      const enabled: boolean = await notificationManager.isNotificationEnabled();
      if (!enabled) {
        await notificationManager.requestEnableNotification(ctx);
        log('todo_notify_request', 1);
        return 0;
      }
      const lines: string[] = [];
      for (let i = 0; i < Math.min(3, fresh.length); i++) {
        lines.push(`· ${fresh[i].content}${fresh[i].due !== '' ? `（${fresh[i].due}）` : ''}`);
      }
      const request: notificationManager.NotificationRequest = {
        id: 1001,
        content: {
          notificationContentType: notificationManager.ContentType.NOTIFICATION_CONTENT_BASIC_TEXT,
          normal: {
            title: `涛声待办：${fresh.length} 条已到期`,
            text: lines.join('\n'),
            additionalText: '点开涛声查看待办',
          },
        },
        tapDismissed: true,
      };
      await notificationManager.publish(request);
      const next: string[] = sent.slice();
      for (let i = 0; i < fresh.length; i++) {
        next.push(`${fresh[i].id}|${fresh[i].due.trim()}`);
      }
      TodoReminder.saveSent(ctx, next);
      log('todo_notify_publish', fresh.length);
      return fresh.length;
    } catch (e) {
      const err = e as BusinessError;
      log('todo_notify_error', `${err.code}:${err.message}`);
      return 0;
    }
  }
}

