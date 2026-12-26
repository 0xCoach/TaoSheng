/**
 * 待办提醒排程（对齐原版：强提醒 / 开始前提醒 / 头一天晚上提醒）。
 *
 * 为什么不用 App 内定时器：我们的 App 被系统挂起或杀掉后定时器就没了，原版的强提醒是
 * “到点弹出、响铃、震动，直到你回应”，这必须在 App 不运行时也成立。鸿蒙的正解是
 * 系统代理提醒 reminderAgentManager：把提醒交给系统，由系统在到点拉起。
 *
 * 三类提醒统一在这里排：
 *  1) 开始前提醒：due - leadMin（普通通知式，CALENDAR）
 *  2) 强提醒：due 时刻（ALARM，响铃+震动+snooze），只有开了强提醒且定到几点才排
 *  3) 头一天晚上：明天有时间的条目，在今晚 eveningHour 提醒一次
 *
 * 幂等靠 key：`type|id|due|额外参数`。同一 key 已排过就跳过；条目被改/被完成/被删，
 * 对应 key 消失，排程里的提醒会被取消。状态文件 reminders.json 只记 key 和 reminderId，
 * 不存业务数据。
 */
import { reminderAgentManager } from '@kit.BackgroundTasksKit';
import { notificationManager } from '@kit.NotificationKit';
import { common } from '@kit.AbilityKit';
import { BuildInfo } from './BuildInfo';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { MemoryStore, TodoItem } from './MemoryStore';
import { AppFlags } from './Settings';

const FILE: string = 'reminders.json';
/** 太近的提醒系统会立刻弹，反而像误报；排程只接受 1 分钟以后的。 */
const MIN_LEAD_MS: number = 60 * 1000;
/**
 * 系统给单个应用的代理提醒是有配额的（超了报 1700002）。
 * 待办数量不设上限，所以不能"一条待办排三条"，只能排最近的一段窗口，
 * 由前台/后台周期 sync 向前滚动。23 条给配额留了余量，其中 **1 条专门留给
 * 「停录到点恢复」**（QuietResume）：夜里没人在看屏幕，那一条关系到录音能不能
 * 接上，比第 24 条待办提醒重要得多，不能跟待办抢同一个配额。
 */
const MAX_LIVE: number = 23;
/** 窗口里优先塞强提醒，但也不能全被强提醒占满，普通提醒要留口子。 */
const MAX_STRONG: number = 18;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface Plan {
  key: string;
  at: number;
  strong: boolean;
  title: string;
  content: string;
}

interface Book {
  /** key -> reminderId */
  ids: Record<string, number>;
  /** key -> 触发时间戳，用于判断是否该重排 */
  ats: Record<string, number>;
  /** 系统侧拒发后的冷却截止时刻（华为对三方有 reminder_capability 鉴权，过不了就一直报 1700002） */
  offUntil: number;
}

function emptyBook(): Book {
  return { ids: {}, ats: {}, offUntil: 0 };
}

/** 把 "2026-12-14 09:00" / "2026-12-14" 解析成本地时间戳；解析不出返回 0。 */
export function parseDueMs(s: string): number {
  const t: string = s.trim();
  if (t.length >= 16 && t.charAt(4) === '-' && t.charAt(10) === ' ') {
    const y: number = Number(t.substring(0, 4));
    const mo: number = Number(t.substring(5, 7)) - 1;
    const d: number = Number(t.substring(8, 10));
    const h: number = Number(t.substring(11, 13));
    const mi: number = Number(t.substring(14, 16));
    const out: number = new Date(y, mo, d, h, mi, 0).getTime();
    return isNaN(out) ? 0 : out;
  }
  if (t.length === 10 && t.charAt(4) === '-') {
    const y: number = Number(t.substring(0, 4));
    const mo: number = Number(t.substring(5, 7)) - 1;
    const d: number = Number(t.substring(8, 10));
    const out: number = new Date(y, mo, d, 9, 0, 0).getTime();
    return isNaN(out) ? 0 : out;
  }
  return 0;
}

/** 有没有具体到几点——强提醒必须有，只写了日期的按 09:00 算但要在界面上提示。 */
export function hasClock(s: string): boolean {
  return s.trim().length >= 16;
}

export class Reminders {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/${FILE}`;
  }

  private static load(ctx: common.Context): Book {
    try {
      const p: string = Reminders.path(ctx);
      if (!fileIo.accessSync(p)) {
        return emptyBook();
      }
      const b: Book = JSON.parse(fileIo.readTextSync(p)) as Book;
      return {
        ids: b.ids !== undefined && b.ids !== null ? b.ids : {},
        ats: b.ats !== undefined && b.ats !== null ? b.ats : {},
        offUntil: b.offUntil !== undefined && b.offUntil !== null ? b.offUntil : 0,
      };
    } catch (e) {
      log('reminder_book_error', `${e}`);
      return emptyBook();
    }
  }

  private static save(ctx: common.Context, b: Book): void {
    try {
      const f: fileIo.File = fileIo.openSync(Reminders.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(b));
      fileIo.closeSync(f);
    } catch (e) {
      log('reminder_book_save_error', `${e}`);
    }
  }

  /** 按当前设置和当前待办算出应存在的提醒清单。 */
  private static plans(todos: TodoItem[], now: number): Plan[] {
    const out: Plan[] = [];
    const lead: number = AppFlags.todoLeadMin * 60 * 1000;
    const eveningHour: number = AppFlags.todoEveningHour;
    for (let i = 0; i < todos.length; i++) {
      const it: TodoItem = todos[i];
      if (it.done) {
        continue;
      }
      const due: number = parseDueMs(it.due);
      if (due === 0) {
        continue;
      }
      const head: string = it.category === '约定' ? '约定' : '待办';
      // 1) 开始前提醒
      if (lead > 0) {
        const at: number = due - lead;
        if (at - now >= MIN_LEAD_MS) {
          out.push({
            key: `lead|${it.id}|${it.due.trim()}|${AppFlags.todoLeadMin}`, at: at, strong: false,
            title: `${head}${AppFlags.todoLeadMin} 分钟后`,
            content: it.content + (it.who !== '' ? `（${it.who}）` : ''),
          });
        }
      }
      // 2) 强提醒：正点，闹钟式
      if (it.strong && due - now >= MIN_LEAD_MS) {
        out.push({
          key: `strong|${it.id}|${it.due.trim()}`, at: due, strong: true,
          title: `该做了：${head}`, content: it.content,
        });
      }
      // 3) 头一晚提醒：第二天有时间的，前一晚 eveningHour 点说一声（只提醒未来 1 天内的）
      if (AppFlags.todoEveningBefore) {
        const day: Date = new Date(due);
        const eve: Date = new Date(day.getFullYear(), day.getMonth(), day.getDate() - 1, eveningHour, 0, 0);
        const eveAt: number = eve.getTime();
        if (eveAt - now >= MIN_LEAD_MS) {
          out.push({
            key: `eve|${it.id}|${it.due.trim()}|${eveningHour}`, at: eveAt, strong: false,
            title: '明天有安排',
            content: `${it.content}（明天 ${new Date(due).getHours() < 10 ? '0' : ''}${new Date(due).getHours()}:` +
              `${new Date(due).getMinutes() < 10 ? '0' : ''}${new Date(due).getMinutes()}）`,
          });
        }
      }
    }
    return out;
  }

  /**
   * 从全量候选里挑进系统配额的那一批。
   * 规则只有两条：强提醒先占位（用户明确要求到点响），剩下的空位按"离现在最近"补。
   * 选完再按时间排，保证同一时刻多条时顺序稳定。
   */
  private static window(all: Plan[]): Plan[] {
    const strong: Plan[] = [];
    const normal: Plan[] = [];
    for (let i = 0; i < all.length; i++) {
      if (all[i].strong) {
        strong.push(all[i]);
      } else {
        normal.push(all[i]);
      }
    }
    strong.sort((a: Plan, b: Plan) => a.at - b.at);
    normal.sort((a: Plan, b: Plan) => a.at - b.at);
    const picked: Plan[] = [];
    for (let i = 0; i < strong.length && i < MAX_STRONG; i++) {
      picked.push(strong[i]);
    }
    for (let i = 0; i < normal.length && picked.length < MAX_LIVE; i++) {
      picked.push(normal[i]);
    }
    picked.sort((a: Plan, b: Plan) => a.at - b.at);
    if (picked.length < all.length) {
      log('reminder_window', `cand=${all.length}:pick=${picked.length}:strong=${Math.min(strong.length, MAX_STRONG)}`);
    }
    return picked;
  }

  /**
   * 一条提醒交给系统。
   *
   * 为什么强提醒也用 CALENDAR 而不是 ALARM：ALARM 型在鸿蒙里只接受"几点几分"，
   * 语义是每天这个点都响，我们拿不到"响完就作废"的时机（App 可能一直不被打开），
   * 会变成明天同一时刻再响一次。CALENDAR 型支持具体日期时间，同样吃
   * ringDuration/snoozeTimes/timeInterval，一样能响铃、震动、延后再响，
   * 而且是"响一次就完"，符合待办提醒的语义。
   */
  private static async publish(p: Plan): Promise<number> {
    const d: Date = new Date(p.at);
    const req: reminderAgentManager.ReminderRequestCalendar = {
      reminderType: reminderAgentManager.ReminderType.REMINDER_TYPE_CALENDAR,
      dateTime: {
        year: d.getFullYear(), month: d.getMonth() + 1, day: d.getDate(),
        hour: d.getHours(), minute: d.getMinutes(), second: 0,
      },
      title: p.title,
      content: p.content,
      // 强提醒：响 30 秒、允许延后 3 次每次 5 分钟——对齐"响到你回应"。
      ringDuration: p.strong ? 30 : 0,
      snoozeTimes: p.strong ? 3 : 0,
      timeInterval: p.strong ? 300 : 0,
      slotType: p.strong ? notificationManager.SlotType.SOCIAL_COMMUNICATION
        : notificationManager.SlotType.SERVICE_INFORMATION,
      wantAgent: {
        pkgName: BuildInfo.bundle(),
        abilityName: 'EntryAbility',
      },
    };
    return await reminderAgentManager.publishReminder(req);
  }

  /**
   * 与待办状态对齐：该有的排上，不该有的取消。返回本次新增条数。
   * 调用时机：App 启动、回前台、接受/编辑/完成/删除待办、改提醒设置。
   */
  static async sync(ctx: common.UIAbilityContext): Promise<number> {
    try {
      const now: number = Date.now();
      const todos: TodoItem[] = MemoryStore.listTodos(ctx, false);
      const want: Plan[] = Reminders.window(Reminders.plans(todos, now));
      const live: number = await Reminders.count();
      log('reminder_live_before', `${live}:want=${want.length}`);
      const book: Book = Reminders.load(ctx);
      const keepKeys: string[] = [];

      // 先把已经不需要的取消掉（待办被完成、被删、被改时间、设置变了）。
      const wantMap: Record<string, Plan> = {};
      for (let i = 0; i < want.length; i++) {
        wantMap[want[i].key] = want[i];
      }
      const oldKeys: string[] = Object.keys(book.ids);
      const nextIds: Record<string, number> = {};
      const nextAts: Record<string, number> = {};
      for (let i = 0; i < oldKeys.length; i++) {
        const k: string = oldKeys[i];
        const p: Plan | undefined = wantMap[k];
        // 时间改了也要重排：key 里带了 due，会自然变成另一个 key，旧的在这里被取消。
        if (p === undefined || book.ats[k] !== p.at) {
          try {
            await reminderAgentManager.cancelReminder(book.ids[k]);
          } catch (e) {
            const err = e as BusinessError;
            log('reminder_cancel_error', `${k}:${err.code}`);
          }
        } else {
          nextIds[k] = book.ids[k];
          nextAts[k] = book.ats[k];
          keepKeys.push(k);
        }
      }
      book.ids = nextIds;
      book.ats = nextAts;

      let added: number = 0;
      if (now < book.offUntil) {
        // 系统侧明确拒收（能力鉴权没过）：这段时间不再尝试，到点提醒由应用内通道负责。
        Reminders.save(ctx, book);
        log('reminder_off', `until=${book.offUntil}`);
        return 0;
      }
      for (let i = 0; i < want.length; i++) {
        const p: Plan = want[i];
        if (keepKeys.includes(p.key)) {
          continue;
        }
        try {
          const id: number = await Reminders.publish(p);
          book.ids[p.key] = id;
          book.ats[p.key] = p.at;
          added++;
        } catch (e) {
          const err = e as BusinessError;
          log('reminder_publish_error', `${p.key}:${err.code}:${err.message}`);
          // 1700002：华为侧要么真超限、要么提醒能力鉴权没过。都别再连着撞，冷却 6 小时。
          if (err.code === 1700002) {
            book.offUntil = now + 6 * 60 * 60 * 1000;
          }
        }
      }
      Reminders.save(ctx, book);
      log('reminder_sync', `want=${want.length}:add=${added}:keep=${keepKeys.length}`);
      return added;
    } catch (e) {
      const err = e as BusinessError;
      log('reminder_sync_error', `${err.code}:${err.message}`);
      return 0;
    }
  }

  /** 自检用：列出系统里当前有效的提醒条数。 */
  /** 系统是否刚拒绝过代理提醒（错误码 1700002 后的 6 小时冷却）。 */
  static cooling(ctx: common.Context): boolean {
    const b: Book = Reminders.load(ctx);
    return b.offUntil > Date.now();
  }

  static async count(): Promise<number> {
    try {
      const list: Array<reminderAgentManager.ReminderRequest> = await reminderAgentManager.getValidReminders();
      return list.length;
    } catch (e) {
      const err = e as BusinessError;
      log('reminder_count_error', `${err.code}:${err.message}`);
      return -1;
    }
  }

  /** 自检用：把本应用在系统里的提醒全部撤掉。 */
  static async cancelAll(): Promise<number> {
    const before: number = await Reminders.count();
    try {
      await reminderAgentManager.cancelAllReminders();
      log('reminder_cancel_all', before);
    } catch (e) {
      const err = e as BusinessError;
      log('reminder_cancel_all_error', `${err.code}:${err.message}`);
    }
    return before;
  }
}
