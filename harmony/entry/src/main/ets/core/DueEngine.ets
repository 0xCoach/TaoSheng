/**
 * 待办到点提醒的"到点引擎"（主力通道）。
 *
 * 为什么需要它：原版靠安卓的日历/闹钟通道到点必响；鸿蒙的代理提醒（reminderAgentManager）
 * 在华为真机上对三方应用要过云侧"提醒能力"鉴权（实测 hilog：
 * VerifyCloudCapability failed, capability=reminder_capability →
 * ReminderControl ... notification not allowed），未上架/未申请就一条都发不出去，
 * 对外只报 1700002「数量超限」，极具误导性。所以不能把到点提醒押在它身上。
 *
 * 我们的实际情况：涛声是常驻录音的（长时任务 + 前台服务），进程基本一直在，
 * 所以"到点由应用自己判断并发通知"是可靠的。这条通道负责三类事件：
 *   1) 开始前提醒：due - leadMin
 *   2) 头一天晚上：due 前一天的 eveningHour 点
 *   3) 强提醒：due 正点（高优先级横幅 + 连续震动 + 首页顶上弹出"该做了"）
 *
 * 去重：事件键 `类型|id|due|参数` 落盘，同一版本只发一次；键里带 due，改时间会重新排。
 * 想补发：超过容忍窗口（普通 10 分钟、强提醒 2 小时）就不补了，避免睡醒后被一串旧提醒刷屏。
 */
import { notificationManager } from '@kit.NotificationKit';
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { vibrator } from '@kit.SensorServiceKit';
import { MemoryStore, TodoItem } from './MemoryStore';
import { AppFlags } from './Settings';
import { parseDueMs, hasClock } from './Reminders';
import { Runtime } from './Runtime';

const SENT_FILE: string = 'due_sent.json';
/** 普通提醒晚发容忍 10 分钟，强提醒 2 小时。 */
const LATE_NORMAL_MS: number = 10 * 60 * 1000;
const LATE_STRONG_MS: number = 2 * 60 * 60 * 1000;
/** 一次 tick 最多发几条通知，防止积压后炸屏。 */
const MAX_PER_TICK: number = 3;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface SentBox {
  keys: string[];
}

/** 一条到点事件。 */
export interface DueHit {
  key: string;
  kind: string;
  strong: boolean;
  title: string;
  content: string;
  itemId: string;
}

interface Cached {
  at: number;
  items: TodoItem[];
}

export class DueEngine {
  /** 首页要显示的"该做了"横幅内容（空 = 没有）。 */
  static banner: string = '';
  /** 横幅对应的待办 id，用于"完成了"按钮。 */
  static bannerId: string = '';
  private static cache: Cached = { at: 0, items: [] };
  private static lastTick: number = 0;

  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/${SENT_FILE}`;
  }

  private static loadSent(ctx: common.Context): string[] {
    try {
      const p: string = DueEngine.path(ctx);
      if (!fileIo.accessSync(p)) {
        return [];
      }
      const box: SentBox = JSON.parse(fileIo.readTextSync(p)) as SentBox;
      return box.keys !== undefined && box.keys !== null ? box.keys : [];
    } catch (e) {
      return [];
    }
  }

  private static saveSent(ctx: common.Context, keys: string[]): void {
    try {
      const keep: string[] = keys.length > 400 ? keys.slice(keys.length - 400) : keys;
      const f: fileIo.File = fileIo.openSync(DueEngine.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify({ keys: keep } as SentBox));
      fileIo.closeSync(f);
    } catch (e) {
      log('due_sent_save_error', `${e}`);
    }
  }

  /** 待办列表缓存 20 秒：30 秒一次的 tick 不必反复读 170KB 的 items.json。 */
  private static todos(ctx: common.Context, now: number): TodoItem[] {
    if (now - DueEngine.cache.at < 20 * 1000) {
      return DueEngine.cache.items;
    }
    let items: TodoItem[] = [];
    try {
      items = MemoryStore.listTodos(ctx, false);
    } catch (e) {
      log('due_list_error', `${e}`);
    }
    DueEngine.cache = { at: now, items: items };
    return items;
  }

  /** 把一条待办展开成三类到点事件（只给"已经到点且还没超容忍窗口"的）。 */
  private static due(ctx: common.Context, now: number): DueHit[] {
    const out: DueHit[] = [];
    const lead: number = AppFlags.todoLeadMin * 60 * 1000;
    const eveHour: number = AppFlags.todoEveningHour;
    const todos: TodoItem[] = DueEngine.todos(ctx, Runtime.probeNow > 0 ? 0 : now);
    for (let i = 0; i < todos.length; i++) {
      const it: TodoItem = todos[i];
      if (it.done) {
        continue;
      }
      const at: number = parseDueMs(it.due);
      if (at === 0) {
        continue;
      }
      const head: string = it.category === '约定' ? '约定' : '待办';
      const who: string = it.who !== '' ? `（${it.who}）` : '';
      // 1) 开始前
      if (lead > 0) {
        const t: number = at - lead;
        if (t <= now && now - t <= LATE_NORMAL_MS) {
          out.push({
            key: `lead|${it.id}|${it.due.trim()}|${AppFlags.todoLeadMin}`, kind: 'lead', strong: false,
            title: `${head}${AppFlags.todoLeadMin} 分钟后`, content: `${it.content}${who} · ${it.due}`,
            itemId: it.id,
          });
        }
      }
      // 2) 头一晚
      if (AppFlags.todoEveningBefore) {
        const d: Date = new Date(at);
        const eve: number = new Date(d.getFullYear(), d.getMonth(), d.getDate() - 1, eveHour, 0, 0).getTime();
        if (eve <= now && now - eve <= LATE_NORMAL_MS) {
          const hh: string = d.getHours() < 10 ? `0${d.getHours()}` : `${d.getHours()}`;
          const mi: string = d.getMinutes() < 10 ? `0${d.getMinutes()}` : `${d.getMinutes()}`;
          out.push({
            key: `eve|${it.id}|${it.due.trim()}|${eveHour}`, kind: 'eve', strong: false,
            title: '明天有安排', content: `${it.content} · 明天 ${hh}:${mi}`,
            itemId: it.id,
          });
        }
      }
      // 3) 强提醒（正点）
      if (it.strong && hasClock(it.due) && at <= now && now - at <= LATE_STRONG_MS) {
        out.push({
          key: `strong|${it.id}|${it.due.trim()}`, kind: 'strong', strong: true,
          title: `该做了：${head}`, content: it.content + who,
          itemId: it.id,
        });
      }
    }
    return out;
  }

  /** 发一条通知；强提醒走高优先级横幅并连续震动。 */
  private static async fire(hit: DueHit): Promise<boolean> {
    try {
      await notificationManager.addSlot(notificationManager.SlotType.SOCIAL_COMMUNICATION);
    } catch (e) {
      // 已经建过就是 1600002，忽略。
    }
    try {
      const req: notificationManager.NotificationRequest = {
        id: hit.strong ? 2001 : 2002,
        content: {
          notificationContentType: notificationManager.ContentType.NOTIFICATION_CONTENT_BASIC_TEXT,
          normal: {
            title: hit.title,
            text: hit.content,
            additionalText: hit.strong ? '涛声强提醒 · 点开处理' : '涛声待办提醒',
          },
        },
        // 通道决定"横幅+提示音"还是"只进通知中心"（slotType 在 API 11 已废弃）。
        notificationSlotType: hit.strong ? notificationManager.SlotType.SOCIAL_COMMUNICATION
          : notificationManager.SlotType.SERVICE_INFORMATION,
        tapDismissed: true,
      };
      await notificationManager.publish(req);
      if (hit.strong) {
        try {
          vibrator.startVibration({ type: 'time', duration: 2000 }, { id: 0, usage: 'alarm' });
        } catch (e) {
          const err = e as BusinessError;
          log('due_vibrate_error', `${err.code}`);
        }
      }
      log('due_fire', `${hit.kind}:${hit.strong ? 'strong' : 'normal'}:${hit.content}`);
      return true;
    } catch (e) {
      const err = e as BusinessError;
      log('due_fire_error', `${hit.kind}:${err.code}:${err.message}`);
      return false;
    }
  }

  /**
   * 每 tick 调一次（首页 30 秒一次）。返回本次真正发出去的强提醒内容（给首页弹横幅）。
   * 同一条事件只发一次；发过就落盘。
   */
  static async tick(ctx: common.UIAbilityContext): Promise<string> {
    // 探针另一种入口：files/probe.json 写 {"now": 时间戳}。一次启动就能连跑多个时间场景，
    // 不用反复重启 App；文件里写 0 或删掉文件就等于回到真实时间。
    try {
      const pp: string = `${ctx.filesDir}/probe.json`;
      if (!fileIo.accessSync(pp)) {
        // 首次自建一份空探针文件：真机上 hdc 无法在 App 私有目录"新建"文件，
        // 但覆盖已存在的文件是允许的，所以自建一次，后续自检直接覆写即可。
        const f: fileIo.File = fileIo.openSync(pp,
          fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
        fileIo.writeSync(f.fd, '{"now":0}');
        fileIo.closeSync(f);
      }
      if (fileIo.accessSync(pp)) {
        const o: Record<string, number> = JSON.parse(fileIo.readTextSync(pp)) as Record<string, number>;
        const v: number = o['now'] !== undefined ? o['now'] : 0;
        if (v > 0) {
          if (Runtime.probeNow !== v) {
            log('due_probe', v);
          }
          Runtime.probeNow = v;
          Runtime.probeAt = Date.now();
        } else {
          Runtime.probeNow = 0;
        }
      }
    } catch (e) {
      log('due_probe_read_error', `${e}`);
    }
    // 启动参数注入的探针 3 分钟后自动失效，防止忘了清掉后一直用假时间。
    if (Runtime.probeNow > 0 && Date.now() - Runtime.probeAt > 180000) {
      Runtime.probeNow = 0;
    }
    // 探针模式（--ps probenow）：用外部注入的时间做确定性自检，不去抖。
    const probe: boolean = Runtime.probeNow > 0;
    const now: number = probe ? Runtime.probeNow : Date.now();
    // 同一秒内可能被多处调用（前台/定时器），做个 5 秒去抖。
    if (!probe && now - DueEngine.lastTick < 5000) {
      return '';
    }
    DueEngine.lastTick = now;
    const hits: DueHit[] = DueEngine.due(ctx, now);
    if (hits.length === 0) {
      return '';
    }
    const sent: string[] = DueEngine.loadSent(ctx);
    const next: string[] = sent.slice();
    let fired: number = 0;
    let strongBanner: string = '';
    // 强提醒优先，其次按时间（due() 里已是同一批）。
    const ordered: DueHit[] = hits.sort((a: DueHit, b: DueHit) => (a.strong === b.strong ? 0 : (a.strong ? -1 : 1)));
    for (let i = 0; i < ordered.length && fired < MAX_PER_TICK; i++) {
      const h: DueHit = ordered[i];
      if (next.includes(h.key)) {
        continue;
      }
      const ok: boolean = await DueEngine.fire(h);
      if (ok) {
        next.push(h.key);
        fired++;
        if (h.strong) {
          strongBanner = `${h.content}`;
          DueEngine.bannerId = h.itemId;
        }
      }
    }
    if (fired > 0) {
      DueEngine.saveSent(ctx, next);
      DueEngine.banner = strongBanner;
      log('due_tick', `fire=${fired}:cand=${hits.length}`);
    }
    return strongBanner;
  }
}
