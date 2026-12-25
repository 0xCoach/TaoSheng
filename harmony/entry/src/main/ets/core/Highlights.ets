/**
 * “我的重点”：对齐原版 MemoryFolder 的 starred-highlights.md（标题「我的重点」、
 * 副题「标星与进展」）—— 把标了重点的事集中成一份文档，每件事都带“后来有没有进展”。
 *
 * 为什么单独成文档而不是塞进当天的 daily：
 * 重点的价值就是跨天的——标的时候是 12-13，三天后想知道“那事做完了没”，
 * 翻 12-13 的日报是找不到答案的。原版也是同一个思路（独立分类文档，常驻更新）。
 *
 * 关联“这件事下面有哪些待办”走 Origin.resolve：先按 rowId 精确取，老数据没有 rowId
 * 就按文字兜底（阈值偏保守）。宁可少算一条，也不把不相干的待办算成这件事的进展。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Stars, StarRec, StarTodo, StarProgress } from './Stars';
import { MemoryStore, TodoItem } from './MemoryStore';
import { Origin } from './Origin';
import { TranscriptRow } from './SegmentStore';
import { CatalogDoc, MemoryDocs } from './MemoryDocs';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

/** 坚果云上的路径（memoryRoot 之下），与原版文件名一致（根目录，不是 highlights/ 子目录）。 */
export const HIGHLIGHT_PATH: string = 'starred-highlights.md';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

/** 一件重点连同它在原文里的时间与进展。 */
export interface HighlightRow {
  rec: StarRec;
  prog: StarProgress;
  startMs: number;
  endMs: number;
}

export class Highlights {
  /**
   * 某天的重点：todos 只用这一天、且已进入待办列表（含已完成）的条目，
   * rowNos 用 Origin 解析出的行号。返回按开始时间排序的行。
   */
  static rowsOfDay(ctx: common.Context, day: string, recs: StarRec[],
    todos: TodoItem[], rows: TranscriptRow[]): HighlightRow[] {
    const out: HighlightRow[] = [];
    const mine: StarRec[] = Stars.listOf(recs, day);
    if (mine.length === 0) {
      return out;
    }
    // 只留这一天的待办，并预先解析它们各自的行号（一天算一次，不逐条查盘）。
    const local: TodoItem[] = [];
    const rowNos: number[] = [];
    for (let i = 0; i < todos.length; i++) {
      if (todos[i].day !== day) {
        continue;
      }
      let no: number = 0;
      const r: TranscriptRow | undefined = Origin.resolve(ctx, day, todos[i].srcRowId, todos[i].content);
      if (r !== undefined) {
        for (let j = 0; j < rows.length; j++) {
          if (rows[j].id === r.id) {
            no = j + 1;
            break;
          }
        }
      }
      local.push(todos[i]);
      rowNos.push(no);
    }
    const plain: StarTodo[] = [];
    for (let i = 0; i < local.length; i++) {
      plain.push({ content: local[i].content, done: local[i].done, doneDay: local[i].doneDay });
    }
    for (let i = 0; i < mine.length; i++) {
      const rec: StarRec = mine[i];
      const prog: StarProgress = Stars.progressOf(rec, plain, rowNos);
      const from: number = rec.from > 0 ? rec.from : 1;
      const to: number = rec.to >= from ? rec.to : from;
      const a: TranscriptRow | undefined = from <= rows.length ? rows[from - 1] : undefined;
      const b: TranscriptRow | undefined = to <= rows.length ? rows[to - 1] : undefined;
      const startMs: number = a !== undefined ? a.startMs : (rec.at > 0 ? rec.at : 0);
      let endMs: number = b !== undefined ? b.startMs + (b.durMs > 0 ? b.durMs : 0) : startMs;
      if (endMs <= startMs) {
        endMs = startMs + 1;
      }
      out.push({ rec: rec, prog: prog, startMs: startMs, endMs: endMs });
    }
    out.sort((x: HighlightRow, y: HighlightRow): number => x.startMs - y.startMs);
    return out;
  }

  /** 原版那句话：“进展：<相关条目>；标星后已有完成/尚无完成。” */
  static progressLine(p: StarProgress): string {
    const items: string = p.lines.length > 0 ? p.lines.join('；') : '暂无相关条目';
    const tail: string = p.after > 0 ? '标重点后已有完成' : '标重点后尚无完成';
    return `进展：${items}；${tail}。`;
  }

  /** 单条重点的 markdown（标题行由调用方给，避免两处格式不一致）。 */
  private static entry(row: HighlightRow): string {
    let s: string = '';
    const span: string = row.startMs > 0 ? `${clock(row.startMs)}–${clock(row.endMs)} ` : '';
    s += `### ${span}${row.rec.title !== '' ? row.rec.title : '（未命名）'}\n`;
    s += `${Highlights.progressLine(row.prog)}\n`;
    return s;
  }

  /** 原版分类文档格式：frontmatter + `- E<id> · 标题 · [[daily/...#E]]` + 进展。 */
  static build(ctx: common.Context, now: number = Date.now()): string {
    const docs: CatalogDoc[] = MemoryDocs.buildCatalog(ctx,
      { starred: true, todos: false, ideas: false, decisions: false, byCategory: true }, now);
    for (let i = 0; i < docs.length; i++) {
      if (docs[i].path === 'starred-highlights.md') {
        return docs[i].md;
      }
    }
    return MemoryDocs.card('我的重点', '订阅范围', '标星与进展', '我的重点', 0, '', now);
  }

  /** 当天重点栏，接在 daily 文档末尾（当天没有重点就返回空串，不留空标题）。 */
  static daySection(ctx: common.Context, day: string): string {
    const recs: StarRec[] = Stars.load(ctx);
    if (Stars.listOf(recs, day).length === 0) {
      return '';
    }
    let todos: TodoItem[] = [];
    try {
      todos = MemoryStore.listTodos(ctx, true);
    } catch (e) {
      log('highlights_day_todos_error', `${e}`);
    }
    const rows: TranscriptRow[] = Origin.rowsOf(ctx, day);
    const list: HighlightRow[] = Highlights.rowsOfDay(ctx, day, recs, todos, rows);
    if (list.length === 0) {
      return '';
    }
    let s: string = '## 今天的重点\n\n';
    for (let i = 0; i < list.length; i++) {
      s += Highlights.entry(list[i]);
      s += '\n';
    }
    return s;
  }

  /** 有没有任何重点（没有就不推空文档上云，免得覆盖掉云端一份正常的旧文档……虽然内容也是空的）。 */
  static hasAny(ctx: common.Context): boolean {
    return Stars.load(ctx).length > 0;
  }

  /** 页面用：某天每件重点的进展，key = Stars.key(day,from,to)。 */
  static progressOn(ctx: common.Context, day: string, recsIn?: StarRec[],
    todosIn?: TodoItem[], rowsIn?: TranscriptRow[]): Map<string, StarProgress> {
    const out: Map<string, StarProgress> = new Map<string, StarProgress>();
    const recs: StarRec[] = recsIn !== undefined ? recsIn : Stars.load(ctx);
    if (Stars.listOf(recs, day).length === 0) {
      return out;
    }
    let todos: TodoItem[] = [];
    if (todosIn !== undefined) {
      todos = todosIn;
    } else {
      try {
        todos = MemoryStore.listTodos(ctx, true);
      } catch (e) {
        return out;
      }
    }
    const rows: TranscriptRow[] = rowsIn !== undefined ? rowsIn : Origin.rowsOf(ctx, day);
    const list: HighlightRow[] = Highlights.rowsOfDay(ctx, day, recs, todos, rows);
    for (let i = 0; i < list.length; i++) {
      const r: HighlightRow = list[i];
      out.set(Stars.key(r.rec.day, r.rec.from, r.rec.to), r.prog);
    }
    return out;
  }
}
