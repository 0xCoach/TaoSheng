/**
 * 重点三天没进展的提醒（对齐原版 SubscriptionReminders 的 star 分支）。
 *
 * 原版规则（reference/.../push/SubscriptionReminders.kt）：
 *   事件 starred 且 starredAt 非空；该事件下有「待办/约定」条目；
 *   且没有任何相关条目在 starredAt 之后完成/变更状态 →
 *   在 starredAt + 3 天提醒一次，文案「重点三天没进展 · E<id> <标题>」，
 *   去重键 "star:<id>:<starredAt>"。
 *
 * 鸿蒙版没有 event id，用 (day,from,to,starredAt) 当 key——重标一次算一件新事，
 * 允许再提醒一次。原版这一条走推送通道；这里走本地通知（App 回前台/夜间心跳时检查），
 * 与到期待办提醒同一条通道，不额外占系统代理提醒的配额。
 */
import { notificationManager } from '@kit.NotificationKit';
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Stars, StarRec, StarTodo, StarProgress } from './Stars';
import { MemoryStore, TodoItem } from './MemoryStore';
import { Origin } from './Origin';
import { TranscriptRow } from './SegmentStore';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const STATE_FILE: string = 'star_watch.json';
/** 三天没进展才提醒，原版就是这个口径。 */
const WAIT_MS: number = 3 * 86400000;
/** 通知 id：待办到期用的是 1001，这里错开。 */
const NOTIFY_ID: number = 1002;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface WatchState {
  /** 已经提醒过的重点（day|from|to|starredAt）。 */
  sent: string[];
  /** 上次真正扫过的时间：Sched 每 5 分钟 heartbeat 一次，不能每次都全量解析。 */
  lastMs: number;
}

/** 一条该提醒的重点。 */
export interface StarAlert {
  key: string;
  rec: StarRec;
  prog: StarProgress;
  pending: string[];
}

export class StarWatch {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/${STATE_FILE}`;
  }

  private static load(ctx: common.Context): WatchState {
    try {
      const p: string = StarWatch.path(ctx);
      if (!fileIo.accessSync(p)) {
        return { sent: [], lastMs: 0 };
      }
      const st: WatchState = JSON.parse(fileIo.readTextSync(p)) as WatchState;
      if (st === null || st === undefined || st.sent === undefined || st.sent === null) {
        return { sent: [], lastMs: 0 };
      }
      return { sent: st.sent, lastMs: st.lastMs !== undefined && st.lastMs !== null ? st.lastMs : 0 };
    } catch (e) {
      log('star_watch_load_error', `${e}`);
      return { sent: [], lastMs: 0 };
    }
  }

  private static save(ctx: common.Context, st: WatchState): void {
    try {
      const keep: string[] = st.sent.length > 200 ? st.sent.slice(st.sent.length - 200) : st.sent;
      const f: fileIo.File = fileIo.openSync(StarWatch.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify({ sent: keep, lastMs: st.lastMs }));
      fileIo.closeSync(f);
    } catch (e) {
      log('star_watch_save_error', `${e}`);
    }
  }

  static keyOf(rec: StarRec): string {
    return `${rec.day}|${rec.from}|${rec.to}|${rec.at}`;
  }

  /** 标重点那天的 0 点；老数据没有 starredAt 时用它当基准。 */
  private static baseMs(rec: StarRec): number {
    if (rec.at > 0) {
      return rec.at;
    }
    const parts: string[] = rec.day.split('-');
    if (parts.length !== 3) {
      return 0;
    }
    const d: number = new Date(Number(parts[0]), Number(parts[1]) - 1, Number(parts[2]), 0, 0, 0).getTime();
    return isNaN(d) ? 0 : d;
  }

  /**
   * 算出现在该提醒的重点（纯查询，不发通知，便于自测）。
   * 条件：已过 3 天；这件事下面确有「待办/约定」；标重点后一条都没完成；没提醒过。
   */
  static due(ctx: common.Context, now: number = Date.now()): StarAlert[] {
    const out: StarAlert[] = [];
    const recs: StarRec[] = Stars.load(ctx);
    if (recs.length === 0) {
      return out;
    }
    const sent: WatchState = StarWatch.load(ctx);
    let todos: TodoItem[] = [];
    try {
      todos = MemoryStore.listTodos(ctx, true);
    } catch (e) {
      log('star_watch_todos_error', `${e}`);
      return out;
    }
    const dayCache: Map<string, number[]> = new Map<string, number[]>();
    for (let i = 0; i < recs.length; i++) {
      const rec: StarRec = recs[i];
      const base: number = StarWatch.baseMs(rec);
      if (base === 0 || now - base < WAIT_MS) {
        continue;
      }
      const key: string = StarWatch.keyOf(rec);
      if (sent.sent.includes(key)) {
        continue;
      }
      let rowNos: number[] | undefined = dayCache.get(rec.day);
      if (rowNos === undefined) {
        const rows: TranscriptRow[] = Origin.rowsOf(ctx, rec.day);
        const nos: number[] = [];
        for (let j = 0; j < todos.length; j++) {
          if (todos[j].day !== rec.day) {
            continue;
          }
          let no: number = 0;
          const r: TranscriptRow | undefined = Origin.resolve(ctx, rec.day, todos[j].srcRowId, todos[j].content);
          if (r !== undefined) {
            for (let k = 0; k < rows.length; k++) {
              if (rows[k].id === r.id) {
                no = k + 1;
                break;
              }
            }
          }
          nos.push(no);
        }
        // 行号按“天”缓存一份；同一批 todos 在这天内顺序稳定，plainOf 用同样的过滤顺序。
        dayCache.set(rec.day, nos);
        rowNos = nos;
      }
      const plain: StarTodo[] = StarWatch.plainOf(todos, rec.day);
      const prog: StarProgress = Stars.progressOf(rec, plain, rowNos);
      if (prog.total === 0 || prog.after > 0) {
        continue;
      }
      const pending: string[] = [];
      for (let j = 0; j < prog.lines.length && pending.length < 3; j++) {
        if (prog.lines[j].indexOf('（未完成') >= 0) {
          pending.push(prog.lines[j]);
        }
      }
      out.push({ key: key, rec: rec, prog: prog, pending: pending });
    }
    return out;
  }

  private static plainOf(todos: TodoItem[], day: string): StarTodo[] {
    const out: StarTodo[] = [];
    for (let i = 0; i < todos.length; i++) {
      if (todos[i].day !== day) {
        continue;
      }
      out.push({ content: todos[i].content, done: todos[i].done, doneDay: todos[i].doneDay });
    }
    return out;
  }

  /**
   * 检查并发提醒。返回本次提醒条数。
   * 一条提醒把多件重点合在一起说——原版是按条推，但手机通知弹十条没人看，
   * 合并成「3 件重点没进展」更符合“别打扰我”的体验。
   */
  static async check(ctx: common.Context, now: number = Date.now()): Promise<number> {
    const st: WatchState = StarWatch.load(ctx);
    // 6 小时一次就够：这条提醒的粒度是“天”，没必要每次心跳都全量解析原文。
    if (now - st.lastMs < 6 * 60 * 60 * 1000) {
      return 0;
    }
    const list: StarAlert[] = StarWatch.due(ctx, now);
    st.lastMs = now;
    if (list.length === 0) {
      StarWatch.save(ctx, st);
      return 0;
    }
    try {
      const enabled: boolean = await notificationManager.isNotificationEnabled();
      if (!enabled) {
        log('star_notify_off', list.length);
        return 0;
      }
      const head: StarAlert = list[0];
      let text: string = '';
      if (list.length === 1) {
        text = head.pending.length > 0 ? head.pending.join('\n') : `相关待办 ${head.prog.total} 条，都还没完成`;
      } else {
        const titles: string[] = [];
        for (let i = 0; i < list.length && titles.length < 3; i++) {
          titles.push(`· ${list[i].rec.title !== '' ? list[i].rec.title : list[i].rec.day}`);
        }
        text = `${titles.join('\n')}\n相关待办都还没完成`;
      }
      const title: string = list.length === 1
        ? `重点三天没进展 · ${head.rec.title !== '' ? head.rec.title : head.rec.day}`
        : `重点三天没进展 · ${list.length} 件`;
      const request: notificationManager.NotificationRequest = {
        id: NOTIFY_ID,
        content: {
          notificationContentType: notificationManager.ContentType.NOTIFICATION_CONTENT_BASIC_TEXT,
          normal: {
            title: title,
            text: text,
            additionalText: '点开涛声看看这几件事',
          },
        },
        tapDismissed: true,
      };
      await notificationManager.publish(request);
      for (let i = 0; i < list.length; i++) {
        st.sent.push(list[i].key);
      }
      StarWatch.save(ctx, st);
      log('star_notify_publish', list.length);
      return list.length;
    } catch (e) {
      const err = e as BusinessError;
      log('star_notify_error', `${err.code}:${err.message}`);
      return 0;
    }
  }

  /** 取消重点时顺手把它的提醒记录也去掉，重标一次还能再提醒。 */
  static forget(ctx: common.Context, day: string, from: number, to: number): void {
    const st: WatchState = StarWatch.load(ctx);
    const prefix: string = `${day}|${from}|${to}|`;
    const keep: string[] = [];
    for (let i = 0; i < st.sent.length; i++) {
      if (!st.sent[i].startsWith(prefix)) {
        keep.push(st.sent[i]);
      }
    }
    if (keep.length !== st.sent.length) {
      StarWatch.save(ctx, { sent: keep, lastMs: st.lastMs });
    }
  }
}
