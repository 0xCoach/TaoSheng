/**
 * 待办「按日子看」的纯规则，对齐原版 shared/.../todo/TodoAgendaRules.kt：
 * 逾期收在最上面；今天起 7 天逐天列；再往后合并成「下周」「本月晚些时候」「N 月」；没日子的归「随时做」。
 * 待确认但有日子的，也放进对应那天（界面画成虚线），不进「随时做」。
 *
 * 只放规则、不碰 UI，也不读写文件——这样能被 selftest 直接跑。
 */
import { TodoItem } from './MemoryStore';

/** 逐天列的天数：今天起 7 天（与原版 WINDOW_DAYS 一致）。 */
export const AGENDA_WINDOW_DAYS: number = 7;

const WEEK_TEXT: string = '一二三四五六日';

export interface AgendaDay {
  date: string;
  items: TodoItem[];
  pending: TodoItem[];
}

export interface AgendaLater {
  key: string;
  title: string;
  /** 只有「下周」有区间文案，其余为空串。 */
  range: string;
  first: string;
  items: TodoItem[];
  pending: TodoItem[];
}

export interface Agenda {
  overdue: TodoItem[];
  days: AgendaDay[];
  later: AgendaLater[];
  anytime: TodoItem[];
}

/** 日历格上的点：几件（最多画 3 个点）、有没有过期、有没有待确认。 */
export interface CalMark {
  count: number;
  overdue: boolean;
  pending: boolean;
}

/** 到期里带没带时刻（原版 hasTime）：`2026-12-11 09:00` 算带，`2026-12-11` 不算。 */
export function agendaHasClock(due: string): boolean {
  const s: string = due.trim();
  return s.length >= 16 && s.charAt(10) === ' ';
}

/** 到期取日期部分，没有日期返回空串。 */
export function agendaDueDay(due: string): string {
  const s: string = due.trim();
  if (s.length >= 10 && s.charAt(4) === '-' && s.charAt(7) === '-') {
    return s.substring(0, 10);
  }
  return '';
}

export function agendaWeekday(day: string): string {
  const d: Date = new Date(`${day}T00:00:00`);
  const n: number = d.getDay(); // 0=周日
  const i: number = n === 0 ? 6 : n - 1;
  return `周${WEEK_TEXT.charAt(i)}`;
}

export function agendaMd(day: string): string {
  return `${parseInt(day.substring(5, 7), 10)}月${parseInt(day.substring(8, 10), 10)}日`;
}

function dayDiff(a: string, b: string): number {
  const da: Date = new Date(`${a}T00:00:00`);
  const db: Date = new Date(`${b}T00:00:00`);
  return Math.round((da.getTime() - db.getTime()) / 86400000);
}

export class TodoAgenda {
  /**
   * 只定了哪天的：过了那一天才算过期；定到几点的：过了那个时刻才算（原版 isOverdue）。
   * 这里只判“日期在过去”，当天是否已过时刻由界面按 now 决定更细——待办没有真实时刻比较需求，日期口径足够。
   */
  static isOverdue(it: TodoItem, today: string): boolean {
    const d: string = agendaDueDay(it.due);
    if (d === '' || it.done || it.pending) {
      return false;
    }
    return d < today;
  }

  static build(ongoing: TodoItem[], pending: TodoItem[], today: string): Agenda {
    const live: TodoItem[] = ongoing.filter((it: TodoItem) => !it.done);
    const overdue: TodoItem[] = live
      .filter((it: TodoItem) => TodoAgenda.isOverdue(it, today))
      .sort((a: TodoItem, b: TodoItem) => a.due.localeCompare(b.due));

    const dated: TodoItem[] = live.filter((it: TodoItem) => {
      const d: string = agendaDueDay(it.due);
      return d !== '' && d >= today;
    });
    const pendingDated: TodoItem[] = pending.filter((it: TodoItem) => {
      const d: string = agendaDueDay(it.due);
      return d !== '' && d >= today;
    });

    const windowEnd: string = TodoAgenda.addDays(today, AGENDA_WINDOW_DAYS - 1);
    const days: AgendaDay[] = [];
    for (let i = 0; i < AGENDA_WINDOW_DAYS; i++) {
      const d: string = TodoAgenda.addDays(today, i);
      days.push({
        date: d,
        items: dated.filter((it: TodoItem) => agendaDueDay(it.due) === d)
          .sort((a: TodoItem, b: TodoItem) => a.due.localeCompare(b.due)),
        pending: pendingDated.filter((it: TodoItem) => agendaDueDay(it.due) === d)
          .sort((a: TodoItem, b: TodoItem) => a.due.localeCompare(b.due)),
      });
    }

    const laterEdge: string = TodoAgenda.addDays(today, AGENDA_WINDOW_DAYS);
    const beyond: TodoItem[] = dated.filter((it: TodoItem) => agendaDueDay(it.due) > windowEnd);
    const beyondPending: TodoItem[] = pendingDated.filter((it: TodoItem) => agendaDueDay(it.due) > windowEnd);

    const keys: string[] = [];
    const bucket: Map<string, TodoItem[]> = new Map<string, TodoItem[]>();
    const all: TodoItem[] = beyond.concat(beyondPending);
    for (let i = 0; i < all.length; i++) {
      const k: string = TodoAgenda.laterKey(agendaDueDay(all[i].due), today);
      if (!bucket.has(k)) {
        bucket.set(k, []);
        keys.push(k);
      }
      const arr: TodoItem[] = bucket.get(k) as TodoItem[];
      arr.push(all[i]);
    }
    const later: AgendaLater[] = [];
    for (let i = 0; i < keys.length; i++) {
      const k: string = keys[i];
      const list: TodoItem[] = bucket.get(k) as TodoItem[];
      let first: string = agendaDueDay(list[0].due);
      for (let j = 1; j < list.length; j++) {
        const d: string = agendaDueDay(list[j].due);
        if (d < first) {
          first = d;
        }
      }
      later.push({
        key: k,
        title: TodoAgenda.laterTitle(k, today),
        range: TodoAgenda.laterRange(k, today),
        first: first,
        items: list.filter((it: TodoItem) => !it.pending)
          .sort((a: TodoItem, b: TodoItem) => a.due.localeCompare(b.due)),
        pending: list.filter((it: TodoItem) => it.pending)
          .sort((a: TodoItem, b: TodoItem) => a.due.localeCompare(b.due)),
      });
    }
    later.sort((a: AgendaLater, b: AgendaLater) => a.first.localeCompare(b.first));

    const anytime: TodoItem[] = live.filter((it: TodoItem) => agendaDueDay(it.due) === '');
    return { overdue: overdue, days: days, later: later, anytime: anytime };
  }

  /** 日历上的标记：那天有几件、有没有过期、有没有待确认。 */
  static marks(ongoing: TodoItem[], pending: TodoItem[], today: string): Map<string, CalMark> {
    const map: Map<string, CalMark> = new Map<string, CalMark>();
    const live: TodoItem[] = ongoing.filter((it: TodoItem) => !it.done);
    for (let i = 0; i < live.length; i++) {
      const d: string = agendaDueDay(live[i].due);
      if (d === '') {
        continue;
      }
      const m: CalMark = map.get(d) ?? { count: 0, overdue: false, pending: false };
      m.count++;
      if (TodoAgenda.isOverdue(live[i], today)) {
        m.overdue = true;
      }
      map.set(d, m);
    }
    for (let i = 0; i < pending.length; i++) {
      const d: string = agendaDueDay(pending[i].due);
      if (d === '') {
        continue;
      }
      const m: CalMark = map.get(d) ?? { count: 0, overdue: false, pending: false };
      m.pending = true;
      map.set(d, m);
    }
    return map;
  }

  /** 今天起第 8～14 天算「下周」；再往后按月。 */
  static laterKey(d: string, today: string): string {
    const n: number = dayDiff(d, today);
    if (n < AGENDA_WINDOW_DAYS * 2) {
      return 'next';
    }
    return `m-${d.substring(0, 4)}-${d.substring(5, 7)}`;
  }

  static laterTitle(key: string, today: string): string {
    if (key === 'next') {
      return '下周';
    }
    const y: string = key.substring(2, 6);
    const m: number = parseInt(key.substring(7, 9), 10);
    if (y === today.substring(0, 4) && m === parseInt(today.substring(5, 7), 10)) {
      return '本月晚些时候';
    }
    if (y === today.substring(0, 4)) {
      return `${m} 月`;
    }
    return `${y}年${m}月`;
  }

  static laterRange(key: string, today: string): string {
    if (key !== 'next') {
      return '';
    }
    const a: string = TodoAgenda.addDays(today, AGENDA_WINDOW_DAYS);
    const b: string = TodoAgenda.addDays(today, AGENDA_WINDOW_DAYS * 2 - 1);
    return `${agendaMd(a)}—${agendaMd(b)}`;
  }

  /** 日期标题的大字：今天 / 明天 / 19。 */
  static dayTitle(d: string, today: string): string {
    const n: number = dayDiff(d, today);
    if (n === 0) {
      return '今天';
    }
    if (n === 1) {
      return '明天';
    }
    return `${parseInt(d.substring(8, 10), 10)}`;
  }

  /** 日期标题的小字：11月19日 周三 · 3 天后。 */
  static dayCaption(d: string, today: string): string {
    const n: number = dayDiff(d, today);
    let rel: string = '';
    if (n === 2) {
      rel = '后天';
    } else if (n > 2) {
      rel = `${n} 天后`;
    } else if (n < 0) {
      rel = `${-n} 天前`;
    }
    const head: string = `${agendaMd(d)} ${agendaWeekday(d)}`;
    return rel === '' ? head : `${head} · ${rel}`;
  }

  static addDays(day: string, n: number): string {
    const d: Date = new Date(`${day}T00:00:00`);
    d.setDate(d.getDate() + n);
    const mm: string = d.getMonth() + 1 < 10 ? `0${d.getMonth() + 1}` : `${d.getMonth() + 1}`;
    const dd: string = d.getDate() < 10 ? `0${d.getDate()}` : `${d.getDate()}`;
    return `${d.getFullYear()}-${mm}-${dd}`;
  }

  /** 那一天所在周的周一。 */
  static weekStart(day: string): string {
    const d: Date = new Date(`${day}T00:00:00`);
    const n: number = d.getDay();
    const back: number = n === 0 ? 6 : n - 1;
    return TodoAgenda.addDays(day, -back);
  }
}
