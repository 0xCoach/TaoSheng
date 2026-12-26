/**
 * 一键把待办加进手机日历（对齐原版 PhoneCalendar / CalendarLinks）。
 *
 * 原版思路照搬：不自己造日历，写进用户手机里"默认那个日历"；只加、只撤自己加的，
 * 不动用户已有的日程；待办编号 → 日程编号 存在本机，用来显示"已在日历"和撤销。
 *
 * 与原版的差异（鸿蒙侧能力限制）：原版能拉起日历 App 打开某条日程，鸿蒙的
 * calendarManager 只有数据接口，没有"打开某条日程"的公开入口，所以这里的"查看"
 * 做成在待办里显示已加的时间 + 可撤销，不跳外部 App。
 *
 * 手动「加入日历」不设提醒：涛声自己有强提醒/开始前提醒，两边一起响会烦（原版同此取舍）。
 *
 * #206：鸿蒙对第三方应用的代理提醒（reminderAgentManager）做云侧 reminder_capability
 * 校验，调试签名/未开通能力时永远报 1700002（对外文案像"数量超限"，实际系统日志是
 * VerifyCloudCapability failed → notification not allowed）。强提醒因此改用系统日历兜底：
 * 在独立的本地日历「涛声待办」里建普通日程，reminderTime=[0] 表示到点由系统日历弹提醒；
 * 独立日历不污染用户的默认日历，也不走云同步，待办完成/删除/改时间/关强提醒时自动删改。
 */
import { calendarManager } from '@kit.CalendarKit';
import { abilityAccessCtrl, bundleManager, common, Permissions } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { parseDueMs, hasClock } from './Reminders';
import { TodoItem } from './MemoryStore';

const FILE: string = 'calendar_links.json';
const STRONG_FILE: string = 'strong_calendar.json';
const STRONG_ACCOUNT: string = 'taosheng_todo_strong';
const STRONG_DISPLAY: string = '涛声待办';
/** 和 Reminders 一样，1 分钟内的强提醒不再排系统级，避免刚建就弹。 */
const MIN_STRONG_LEAD_MS: number = 60 * 1000;
/** 没写具体时间的待办，加进日历按全天；有时刻的按 30 分钟一个块的会议。 */
const BLOCK_MS: number = 30 * 60 * 1000;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface Links {
  /** 待办 id -> 日程 id */
  events: Record<string, number>;
}

interface StrongLink {
  /** 独立本地日历里的日程 id */
  id: number;
  due: string;
  content: string;
  who: string;
}

interface StrongBook {
  /** 待办 id -> 强提醒日程 */
  events: Record<string, StrongLink>;
}

interface StrongPlan {
  id: string;
  at: number;
  due: string;
  content: string;
  who: string;
}

/** 强提醒日历同步结果，UI 和自检据此判断兜底是否排上。 */
export interface StrongCalendarSync {
  active: boolean;
  wanted: number;
  linked: number;
  added: number;
  removed: number;
  permission: boolean;
  error: string;
}

function emptyStrongBook(): StrongBook {
  return { events: {} };
}

function resultOf(active: boolean): StrongCalendarSync {
  return { active: active, wanted: 0, linked: 0, added: 0, removed: 0, permission: false, error: '' };
}

export class PhoneCalendar {
  private static strongBusy: boolean = false;
  /** 日历权限弹窗同一时刻只允许一个：同时加手机日历 + 强提醒兜底时不会并发弹两次/记两次 granted。 */
  private static permPending: Promise<boolean> | null = null;

  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/${FILE}`;
  }

  private static strongPath(ctx: common.Context): string {
    return `${ctx.filesDir}/${STRONG_FILE}`;
  }

  private static load(ctx: common.Context): Links {
    try {
      const p: string = PhoneCalendar.path(ctx);
      if (!fileIo.accessSync(p)) {
        return { events: {} };
      }
      const l: Links = JSON.parse(fileIo.readTextSync(p)) as Links;
      return { events: l.events !== undefined && l.events !== null ? l.events : {} };
    } catch (e) {
      log('calendar_links_error', `${e}`);
      return { events: {} };
    }
  }

  private static save(ctx: common.Context, l: Links): void {
    try {
      const f: fileIo.File = fileIo.openSync(PhoneCalendar.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(l));
      fileIo.closeSync(f);
    } catch (e) {
      log('calendar_links_save_error', `${e}`);
    }
  }

  private static loadStrong(ctx: common.Context): StrongBook {
    try {
      const p: string = PhoneCalendar.strongPath(ctx);
      if (!fileIo.accessSync(p)) {
        return emptyStrongBook();
      }
      const b: StrongBook = JSON.parse(fileIo.readTextSync(p)) as StrongBook;
      return { events: b.events !== undefined && b.events !== null ? b.events : {} };
    } catch (e) {
      log('strong_calendar_book_error', `${e}`);
      return emptyStrongBook();
    }
  }

  private static saveStrong(ctx: common.Context, b: StrongBook): void {
    try {
      const f: fileIo.File = fileIo.openSync(PhoneCalendar.strongPath(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(b));
      fileIo.closeSync(f);
    } catch (e) {
      log('strong_calendar_book_save_error', `${e}`);
    }
  }

  /** 这条待办是否已经加过日历（返回日程 id，没加过返回 0）。 */
  static eventOf(ctx: common.Context, itemId: string): number {
    const l: Links = PhoneCalendar.load(ctx);
    const v: number | undefined = l.events[itemId];
    return v !== undefined ? v : 0;
  }

  /** 这条待办的强提醒兜底日程 id（没有返回 0）。 */
  static strongEventOf(ctx: common.Context, itemId: string): number {
    const b: StrongBook = PhoneCalendar.loadStrong(ctx);
    const v: StrongLink | undefined = b.events[itemId];
    return v !== undefined ? v.id : 0;
  }

  /** 当前是否已经拿到日历读写权限（不弹窗，用于后台同步判断）。 */
  static hasPerm(): boolean {
    try {
      const mgr: abilityAccessCtrl.AtManager = abilityAccessCtrl.createAtManager();
      const info = bundleManager.getBundleInfoForSelfSync(bundleManager.BundleFlag.GET_BUNDLE_INFO_WITH_APPLICATION);
      const token: number = info.appInfo.accessTokenId;
      const read: boolean = mgr.checkAccessTokenSync(token, 'ohos.permission.READ_CALENDAR') ===
        abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
      const write: boolean = mgr.checkAccessTokenSync(token, 'ohos.permission.WRITE_CALENDAR') ===
        abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
      return read && write;
    } catch (e) {
      return false;
    }
  }

  /** 申请日历读写权限；已经授过就直接返回 true，不弹窗。 */
  static async ensurePerm(ctx: common.UIAbilityContext): Promise<boolean> {
    if (PhoneCalendar.hasPerm()) {
      return true;
    }
    if (PhoneCalendar.permPending !== null) {
      return PhoneCalendar.permPending;
    }
    const p: Promise<boolean> = PhoneCalendar.askPerm(ctx);
    PhoneCalendar.permPending = p;
    try {
      return await p;
    } finally {
      PhoneCalendar.permPending = null;
    }
  }

  private static async askPerm(ctx: common.UIAbilityContext): Promise<boolean> {
    const perms: Permissions[] = ['ohos.permission.READ_CALENDAR', 'ohos.permission.WRITE_CALENDAR'];
    try {
      const mgr: abilityAccessCtrl.AtManager = abilityAccessCtrl.createAtManager();
      const res = await mgr.requestPermissionsFromUser(ctx, perms);
      let ok: boolean = true;
      for (let i = 0; i < res.authResults.length; i++) {
        if (res.authResults[i] !== 0) {
          ok = false;
        }
      }
      log('calendar_perm', ok ? 'granted' : 'denied');
      return ok;
    } catch (e) {
      const err = e as BusinessError;
      log('calendar_perm_error', `${err.code}:${err.message}`);
      return false;
    }
  }

  /** 把一条待办写进默认日历，成功返回日程 id（同时记下对应关系）。 */
  static async add(ctx: common.UIAbilityContext, itemId: string, content: string, due: string, who: string): Promise<number> {
    const at: number = parseDueMs(due);
    if (at === 0) {
      log('calendar_add_no_due', itemId);
      return 0;
    }
    if (!(await PhoneCalendar.ensurePerm(ctx))) {
      return 0;
    }
    const allDay: boolean = !hasClock(due);
    // 全天日程：开始取当天 0 点、结束取次日 0 点（系统按 24:00 处理）。
    const start: number = allDay ? new Date(new Date(at).getFullYear(), new Date(at).getMonth(),
      new Date(at).getDate(), 0, 0, 0).getTime() : at;
    const end: number = allDay ? start + 24 * 3600 * 1000 : at + BLOCK_MS;
    try {
      const mgr: calendarManager.CalendarManager = calendarManager.getCalendarManager(ctx);
      // 不传 account 就是用户默认日历——原版也是这个策略（省掉选日历这一步）。
      const cal: calendarManager.Calendar = await mgr.getCalendar();
      const ev: calendarManager.Event = {
        type: calendarManager.EventType.NORMAL,
        title: content,
        description: who !== '' ? `涛声待办（${who}）` : '涛声待办',
        startTime: start,
        endTime: end,
        isAllDay: allDay,
      };
      const id: number = await cal.addEvent(ev);
      const l: Links = PhoneCalendar.load(ctx);
      l.events[itemId] = id;
      PhoneCalendar.save(ctx, l);
      log('calendar_added', `${itemId}=${id}`);
      return id;
    } catch (e) {
      const err = e as BusinessError;
      log('calendar_add_error', `${itemId}:${err.code}:${err.message}`);
      return 0;
    }
  }

  /** 撤销：只删自己加的那条日程，并把对应关系去掉。 */
  static async remove(ctx: common.UIAbilityContext, itemId: string): Promise<boolean> {
    const id: number = PhoneCalendar.eventOf(ctx, itemId);
    if (id === 0) {
      return true;
    }
    try {
      const mgr: calendarManager.CalendarManager = calendarManager.getCalendarManager(ctx);
      const cal: calendarManager.Calendar = await mgr.getCalendar();
      await cal.deleteEvent(id);
    } catch (e) {
      const err = e as BusinessError;
      // 用户可能在日历里自己删了：删不到也算撤销成功，别把人卡住。
      log('calendar_delete_error', `${itemId}:${err.code}`);
    }
    const l: Links = PhoneCalendar.load(ctx);
    const nextEvents: Record<string, number> = {};
    const keys: string[] = Object.keys(l.events);
    for (let i = 0; i < keys.length; i++) {
      if (keys[i] !== itemId) {
        nextEvents[keys[i]] = l.events[keys[i]];
      }
    }
    l.events = nextEvents;
    PhoneCalendar.save(ctx, l);
    log('calendar_removed', itemId);
    return true;
  }

  /** 找独立强提醒日历；没有返回 undefined（不创建）。 */
  private static async findStrongCalendar(mgr: calendarManager.CalendarManager): Promise<calendarManager.Calendar | undefined> {
    const all: calendarManager.Calendar[] = await mgr.getAllCalendars();
    for (let i = 0; i < all.length; i++) {
      try {
        const acc: calendarManager.CalendarAccount = all[i].getAccount();
        if (acc.name === STRONG_ACCOUNT && acc.type === calendarManager.CalendarType.LOCAL) {
          return all[i];
        }
      } catch (e) {
        // 单个账户信息异常不影响继续找其它日历。
      }
    }
    return undefined;
  }

  /** 取得或创建独立强提醒日历，并确保该日历打开提醒开关。 */
  private static async ensureStrongCalendar(mgr: calendarManager.CalendarManager): Promise<calendarManager.Calendar> {
    let cal: calendarManager.Calendar | undefined = await PhoneCalendar.findStrongCalendar(mgr);
    if (cal === undefined) {
      const account: calendarManager.CalendarAccount = {
        name: STRONG_ACCOUNT,
        type: calendarManager.CalendarType.LOCAL,
        displayName: STRONG_DISPLAY,
      };
      try {
        cal = await mgr.createCalendar(account);
        log('strong_calendar_created', cal.id);
      } catch (e) {
        const err = e as BusinessError;
        // 可能被并发/上次失败残留创建了：再查一次，找到就复用。
        cal = await PhoneCalendar.findStrongCalendar(mgr);
        if (cal === undefined) {
          log('strong_calendar_create_error', `${err.code}:${err.message}`);
          throw new Error(`strong_calendar_create_failed:${err.code}`);
        }
      }
    }
    const config: calendarManager.CalendarConfig = cal.getConfig();
    if (config.enableReminder !== true) {
      await cal.setConfig({ enableReminder: true, color: '#6a1b9a' });
      log('strong_calendar_config', `${cal.id}:reminder_on`);
    }
    return cal;
  }

  /**
   * 强提醒系统日历兜底：只同步「未完成 + strong + 有具体时刻 + 大于 1 分钟后」的待办。
   * active=false（系统代理提醒已放行）时清掉旧兜底日程，避免两边一起响。
   * 允许多次调用排队（strongBusy），防止同一个待办并发创建两条日程。
   */
  static async syncStrong(ctx: common.UIAbilityContext, todos: TodoItem[],
    allowPrompt: boolean, active: boolean): Promise<StrongCalendarSync> {
    while (PhoneCalendar.strongBusy) {
      await new Promise<void>((resolve: () => void) => {
        setTimeout(() => {
          resolve();
        }, 40);
      });
    }
    PhoneCalendar.strongBusy = true;
    try {
      return await PhoneCalendar.syncStrongInner(ctx, todos, allowPrompt, active);
    } finally {
      PhoneCalendar.strongBusy = false;
    }
  }

  private static async syncStrongInner(ctx: common.UIAbilityContext, todos: TodoItem[],
    allowPrompt: boolean, active: boolean): Promise<StrongCalendarSync> {
    const st: StrongCalendarSync = resultOf(active);
    const now: number = Date.now();
    const desired: Record<string, StrongPlan> = {};
    if (active) {
      for (let i = 0; i < todos.length; i++) {
        const it: TodoItem = todos[i];
        if (it.done || !it.strong) {
          continue;
        }
        const due: string = it.due.trim();
        if (!hasClock(due)) {
          continue;
        }
        const at: number = parseDueMs(due);
        if (at - now < MIN_STRONG_LEAD_MS) {
          continue;
        }
        desired[it.id] = { id: it.id, at: at, due: due, content: it.content, who: it.who };
      }
    }
    const wantKeys: string[] = Object.keys(desired);
    st.wanted = wantKeys.length;
    const book: StrongBook = PhoneCalendar.loadStrong(ctx);
    const oldKeys: string[] = Object.keys(book.events);
    st.permission = PhoneCalendar.hasPerm();
    if (wantKeys.length === 0 && oldKeys.length === 0) {
      return st;
    }
    if (!st.permission) {
      if (!allowPrompt || !(await PhoneCalendar.ensurePerm(ctx))) {
        log('strong_calendar_need_perm', `want=${wantKeys.length}:old=${oldKeys.length}`);
        return st;
      }
      st.permission = true;
    }
    try {
      const mgr: calendarManager.CalendarManager = calendarManager.getCalendarManager(ctx);
      const found: calendarManager.Calendar | undefined = await PhoneCalendar.findStrongCalendar(mgr);
      let cal: calendarManager.Calendar;
      if (found === undefined) {
        if (!active) {
          PhoneCalendar.saveStrong(ctx, emptyStrongBook());
          st.linked = 0;
          return st;
        }
        cal = await PhoneCalendar.ensureStrongCalendar(mgr);
      } else {
        cal = found;
      }
      const next: Record<string, StrongLink> = {};
      for (let i = 0; i < oldKeys.length; i++) {
        const key: string = oldKeys[i];
        const old: StrongLink = book.events[key];
        const want: StrongPlan | undefined = desired[key];
        const same: boolean = active && want !== undefined && old.due === want.due &&
          old.content === want.content && old.who === want.who;
        if (same) {
          next[key] = old;
          continue;
        }
        try {
          await cal.deleteEvent(old.id);
          st.removed++;
          log('strong_calendar_removed', `${key}=${old.id}`);
        } catch (e) {
          const err = e as BusinessError;
          log('strong_calendar_delete_error', `${key}:${err.code}`);
        }
      }
      if (active) {
        for (let i = 0; i < wantKeys.length; i++) {
          const key: string = wantKeys[i];
          if (next[key] !== undefined) {
            continue;
          }
          const want: StrongPlan = desired[key];
          const ev: calendarManager.Event = {
            type: calendarManager.EventType.NORMAL,
            title: want.content,
            description: want.who !== '' ? `涛声强提醒（${want.who}）` : '涛声强提醒',
            startTime: want.at,
            endTime: want.at + BLOCK_MS,
            isAllDay: false,
            reminderTime: [0],
          };
          try {
            const id: number = await cal.addEvent(ev);
            next[key] = { id: id, due: want.due, content: want.content, who: want.who };
            st.added++;
            log('strong_calendar_added', `${key}=${id}`);
          } catch (e) {
            const err = e as BusinessError;
            st.error = `${err.code}:${err.message}`;
            log('strong_calendar_add_error', `${key}:${err.code}:${err.message}`);
          }
        }
      }
      PhoneCalendar.saveStrong(ctx, { events: next });
      st.linked = Object.keys(next).length;
      if (st.added > 0 || st.removed > 0 || st.wanted !== st.linked) {
        log('strong_calendar_sync', `active=${active ? 1 : 0}:want=${st.wanted}:linked=${st.linked}` +
          `:add=${st.added}:del=${st.removed}:err=${st.error}`);
      }
      return st;
    } catch (e) {
      const err = e as BusinessError;
      st.error = `${err.code}:${err.message}`;
      log('strong_calendar_sync_error', st.error);
      return st;
    }
  }
}
