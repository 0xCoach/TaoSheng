/**
 * 卡片数据"自己能算"的那一部分：今日时长/段数/待办/待确认、最近三条转写、今天完成进度。
 *
 * 为什么单独一个文件：App 页面（Record）和卡片进程（CaptureFormAbility）都要用。
 * 卡片进程活着的时间很短，但它**能读同一个 filesDir** —— 所以 App 被系统清掉时，
 * 卡片按 updateDuration 定时醒来也能自己把数字刷新一遍，不再停在几天前的快照上。
 *
 * 只读、无副作用：不写任何文件，不碰录音与业务状态。
 */
import { common } from '@kit.AbilityKit';
import { SegmentStore, TranscriptRow } from './SegmentStore';
import { MemoryStore, TodoItem } from './MemoryStore';
import { TodoAgenda, agendaDueDay } from './TodoAgenda';
import { TodoSnap } from './Widget';

/** 一条转写在卡面上最多显示多少字（一行放得下）。 */
const CUT: number = 26;

/** 待办分桶结果（与页面 TodoAgenda 四桶对齐）。 */
interface TodoBuckets {
  today: TodoItem[];
  overdue: TodoItem[];
  later: TodoItem[];
  anytime: TodoItem[];
}

/** 首页大号统计的一段：数字（unit=false，大字号）或单位（unit=true，小字号），对齐原版 NumberPart。 */
export interface SpeechPart {
  text: string;
  unit: boolean;
}

export class WidgetStat {
  /** 秒 → 「H:mm」，卡片第二/三行的时间前缀。 */
  private static hm(at: number): string {
    if (at <= 0) {
      return '';
    }
    const d: Date = new Date(at);
    const mm: string = d.getMinutes() < 10 ? `0${d.getMinutes()}` : `${d.getMinutes()}`;
    return `${d.getHours()}:${mm}`;
  }

  private static clip(t: string): string {
    const s: string = t.replace(/\s+/g, ' ').trim();
    return s.length > CUT ? `${s.substring(0, CUT)}…` : s;
  }

  /**
   * 今日人声时长（毫秒）：采集侧保留的 VAD 人声段总时长。
   * 与桌面胶囊、首页统计行共用同一口径；不依赖转写是否完成（见 SegmentStore.speechMillisOfDay）。
   */
  static speechMsToday(ctx: common.Context): number {
    return SegmentStore.speechMillisOfDay(ctx, MemoryStore.today());
  }

  /**
   * 人声时长拆成“数字/单位”段，对齐原版 HomeRules.speechParts：
   * ≥1 小时「X小时 Y分」（整点不挂 0 分）、≥1 分「X分钟」、否则「X秒」。
   */
  static speechParts(ms: number): SpeechPart[] {
    const safe: number = Number.isFinite(ms) && ms > 0 ? Math.floor(ms) : 0;
    const mins: number = Math.floor(safe / 60000);
    if (mins >= 60) {
      const h: number = Math.floor(mins / 60);
      const rm: number = mins % 60;
      const parts: SpeechPart[] = [
        { text: `${h}`, unit: false },
        { text: '小时', unit: true }
      ];
      if (rm > 0) {
        parts.push({ text: `${rm}`, unit: false });
        parts.push({ text: '分', unit: true });
      }
      return parts;
    }
    if (mins >= 1) {
      return [
        { text: `${mins}`, unit: false },
        { text: '分钟', unit: true }
      ];
    }
    return [
      { text: `${Math.max(0, Math.floor(safe / 1000))}`, unit: false },
      { text: '秒', unit: true }
    ];
  }

  /** 四颗胶囊：[今日人声时长, 已转写句数, 待办, 待确认]；不显示的那一颗返回空串。 */
  static st(ctx: common.Context): string[] {
    const out: string[] = ['', '', '', ''];
    // 句数仍取自当天转写（与“待转写 N 段”配套）；时长在下面改用人声段口径。
    let rows: TranscriptRow[] = [];
    try {
      rows = SegmentStore.loadTranscripts(ctx, MemoryStore.today());
    } catch (e) {
      rows = [];
    }
    try {
      const ms: number = WidgetStat.speechMsToday(ctx);
      const mins: number = Math.floor(ms / 60000);
      if (ms <= 0) {
        out[0] = '今天还没说话';
      } else if (mins > 0) {
        out[0] = `今日 ${mins} 分`;
      } else {
        out[0] = `今日 ${Math.max(1, Math.floor(ms / 1000))} 秒`;
      }
      out[1] = rows.length > 0 ? `${rows.length} 段` : '';
    } catch (e) {
      out[0] = '';
    }
    try {
      const n: number = MemoryStore.listTodos(ctx, false).length;
      out[2] = n > 0 ? `待办 ${n} 条` : '';
      const p: number = MemoryStore.pendingCount(ctx);
      out[3] = p > 0 ? `待确认 ${p}` : '';
    } catch (e) {
      out[2] = '';
      out[3] = '';
    }
    return out;
  }

  /** 最近三条转写（最新在前）：[r1, r2, r3]，不够的就是空串。 */
  static recent3(ctx: common.Context): string[] {
    const out: string[] = ['', '', ''];
    try {
      const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, MemoryStore.today());
      let k: number = 0;
      for (let i = rows.length - 1; i >= 0 && k < 3; i--) {
        const txt: string = (rows[i].text !== undefined && rows[i].text !== null) ? rows[i].text : '';
        const c: string = WidgetStat.clip(txt);
        if (c === '') {
          continue;
        }
        const t: string = WidgetStat.hm(rows[i].startMs);
        out[k] = t !== '' ? `${t} ${c}` : c;
        k++;
      }
    } catch (e) {
      return out;
    }
    return out;
  }

  /** 当天最后三条的原始时间戳（毫秒），与 recent3 一一对应；用于页面按时间插序。 */
  static recent3Ms(ctx: common.Context): number[] {
    const out: number[] = [0, 0, 0];
    try {
      const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, MemoryStore.today());
      let n = 0;
      for (let i = rows.length - 1; i >= 0 && n < 3; i--) {
        const r: TranscriptRow = rows[i];
        if (r.text === undefined || r.text === null || r.text.trim() === '') {
          continue;
        }
        out[n] = r.startMs;
        n++;
      }
    } catch (e) {
      return out;
    }
    return out;
  }

  /** 今天完成进度：[已完成, 今天应做总数]；今天没有事就是 [0,0]。口径对齐 TodoAgenda：
   *  只有到期日就是今天的算「今天」；没日期的归随时做，不进今天。 */
  static todayProgress(ctx: common.Context): number[] {
    try {
      const today: string = MemoryStore.today();
      const all: TodoItem[] = MemoryStore.listTodos(ctx, true);
      let done: number = 0;
      let left: number = 0;
      for (let i = 0; i < all.length; i++) {
        const t: TodoItem = all[i];
        if (t.done) {
          if (t.doneDay === today) {
            done++;
          }
          continue;
        }
        if (agendaDueDay(t.due) === today) {
          left++;
        }
      }
      return done + left > 0 ? [done, done + left] : [0, 0];
    } catch (e) {
      return [0, 0];
    }
  }

  /**
   * 待办分桶：直接复用页面 TodoAgenda.build 的同一套规则，卡片与待办页永远同一口径，
   * 不在卡片侧另写一套日期比较（2026-12-17 方卡混入远期/随时做条目，就是两套口径漂移）。
   * today=今天到期；overdue=逾期未完成；later=远期有日期；anytime=没日期的随时做。
   */
  private static buckets(ctx: common.Context): TodoBuckets {
    const today: string = MemoryStore.today();
    const ongoing: TodoItem[] = MemoryStore.listTodos(ctx, false);
    const agenda = TodoAgenda.build(ongoing, [], today);
    const later: TodoItem[] = [];
    for (let g = 0; g < agenda.later.length; g++) {
      const items: TodoItem[] = agenda.later[g].items;
      for (let i = 0; i < items.length; i++) {
        later.push(items[i]);
      }
    }
    return { today: agenda.days[0].items, overdue: agenda.overdue, later: later, anytime: agenda.anytime };
  }

  /**
   * 待办方卡整张卡面：App 页面和卡片进程都调它，保证两边口径一模一样。
   * 卡片是「今日待办」：主列表只放今天到期 + 逾期未完成（拖到今天仍要做）；
   * 远期有日期、没日期的随时做都不铺进今日卡片，只在待办页看。
   */
  static todoSnap(ctx: common.Context): TodoSnap {
    const now: number = Date.now();
    const b = WidgetStat.buckets(ctx);
    const pending: number = MemoryStore.pendingCount(ctx);
    const today: TodoItem[] = b.today;
    const overdue: TodoItem[] = b.overdue;
    const open: number = today.length + overdue.length;
    const prog: number[] = WidgetStat.todayProgress(ctx);
    const pick: TodoItem[] = today.concat(overdue);
    const cnt: number = today.length;
    let room: number = 5;
    let more: string = '';
    if (cnt > 5) {
      room = 4;
      more = `还有 ${cnt - 4} 条今天的`;
    }
    const l: string[] = [];
    for (let i = 0; i < pick.length && l.length < room; i++) {
      const t: TodoItem = pick[i];
      // 用户 2026-12-17：2*2 卡上不显示日期，整行宽度全给内容
      l.push(t.content);
    }
    const snap: TodoSnap = {
      // 标题永远叫「今日待办」：逾期的事另有 foot 一行说清，标题再写一遍就是同一句话说三次
      title: cnt > 0 ? `今日待办 · ${cnt} 条` : '今日待办',
      open: open,
      pending: pending,
      done: prog[0],
      total: prog[1],
      l1: l.length > 0 ? l[0] : '',
      l2: l.length > 1 ? l[1] : '',
      l3: l.length > 2 ? l[2] : '',
      l4: l.length > 3 ? l[3] : '',
      l5: l.length > 4 ? l[4] : '',
      more: more,
      foot: WidgetStat.todoFoot(overdue.length, pending),
      empty: pending > 0 ? `有 ${pending} 条待确认` : '今天没有待办了',
      at: now
    };
    return snap;
  }

  /** 方卡底部那一行：逾期 / 待确认，短句不占位、也不跟标题重复；不再甩全量存量。 */
  static todoFoot(overdue: number, pending: number): string {
    const parts: string[] = [];
    if (overdue > 0) {
      parts.push(`逾期 ${overdue} 条`);
    }
    if (pending > 0) {
      parts.push(`待确认 ${pending}`);
    }
    return parts.join(' · ');
  }
}
