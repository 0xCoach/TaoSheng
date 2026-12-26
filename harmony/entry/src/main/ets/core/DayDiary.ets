/**
 * P5 按天日记：对齐原版 DiaryContentStore / LocalDiaryRepository / ExportSheet。
 * - 按天组装 Markdown：# 日期 / 回顾 / 时间线（媒体未标重点不导出）/ 待办（当天提到·到期·完成）/ 灵感等笔记 / 原话（可选）
 * - 导出文件走系统分享，失败退回剪贴板
 * - 每晚自动备份成功后，若开启 diaryCloudSync，把昨天+今天的日记（不含原话）上传到坚果云日记目录
 */
import { common, Want } from '@kit.AbilityKit';
import { fileIo, fileUri } from '@kit.CoreFileKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { DigestEvent } from './Digest';
import { MemoryStore, StoredItem, TodoItem, TodoState } from './MemoryStore';
import { TranscriptRow } from './SegmentStore';
import { Stars, StarRec } from './Stars';
import { Diary, ReviewDoc, ReviewSection, ReviewLine } from './Diary';
import { Nutstore, PutResult } from './Nutstore';
import { AppFlags } from './Settings';

const TAG: string = 'TAOSHENG';
const WEEK_CN: string[] = ['日', '一', '二', '三', '四', '五', '六'];
export const DIARY_NOTE_CATS: string[] = ['灵感', '关键信息', '决定', '知识'];

function log(k: string, v: string | number): void {
  hilog.info(0x0001, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function parseDay(day: string): Date {
  const y: number = parseInt(day.substring(0, 4), 10);
  const m: number = parseInt(day.substring(5, 7), 10);
  const d: number = parseInt(day.substring(8, 10), 10);
  return new Date(y, m - 1, d);
}

function addDay(day: string, n: number): string {
  const d: Date = parseDay(day);
  d.setDate(d.getDate() + n);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

export interface DiaryEventRow {
  ev: DigestEvent;
  index: number;
  startMs: number;
  endMs: number;
  starred: boolean;
}

export interface DayDiaryData {
  day: string;
  review: ReviewDoc | undefined;
  events: DiaryEventRow[];
  mentioned: TodoItem[];
  due: TodoItem[];
  done: TodoItem[];
  notes: StoredItem[];
  lines: TranscriptRow[];
}

/** #232 性能：用页面已加载的全量待办/状态/条目直接分三组 + 笔记，不重复读盘。 */
export interface DayDiaryGroups {
  mentioned: TodoItem[];
  due: TodoItem[];
  done: TodoItem[];
  notes: StoredItem[];
}

export interface DiaryExportOut {
  ok: boolean;
  path: string;
  name: string;
}

export interface DiarySyncOut {
  tried: number;
  ok: number;
  failed: number;
  skipped: boolean;
}

function emptyData(day: string): DayDiaryData {
  return {
    day: day, review: undefined, events: [], mentioned: [], due: [], done: [], notes: [], lines: [],
  };
}

function dueDayOf(due: string): string {
  const t: string = due.trim();
  if (t.length >= 10 && t.charAt(4) === '-' && t.charAt(7) === '-') {
    return t.substring(0, 10);
  }
  return '';
}

function isTaskCat(category: string): boolean {
  return category === '待办' || category === '约定' || category === '备忘';
}

export class DayDiary {
  static empty(day: string): DayDiaryData {
    return emptyData(day);
  }

  static addDay(day: string, n: number): string {
    return addDay(day, n);
  }

  static weekStart(day: string): string {
    const d: Date = parseDay(day);
    const offset: number = (d.getDay() + 6) % 7;
    return addDay(day, -offset);
  }

  static dayTitle(day: string): string {
    const d: Date = parseDay(day);
    return `${d.getMonth() + 1}月${d.getDate()}日 星期${WEEK_CN[d.getDay()]}`;
  }

  static moment(ms: number): string {
    const d: Date = new Date(ms);
    return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  }

  private static eventAt(ms: number): string {
    const d: Date = new Date(ms);
    return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} 周${WEEK_CN[d.getDay()]} ` +
      `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
  }

  static eventTime(startMs: number, endMs: number): string {
    const a: Date = new Date(startMs);
    const b: Date = new Date(endMs);
    const same: boolean = a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() &&
      a.getDate() === b.getDate();
    const head: string = DayDiary.eventAt(startMs);
    if (same) {
      return `${head}–${pad2(b.getHours())}:${pad2(b.getMinutes())}`;
    }
    return `${head}–${DayDiary.eventAt(endMs)}`;
  }

  /** 按天取数据：与页面同源的 digest / 原话 / 待办状态 / 星标 / 回顾。 */
  static load(ctx: common.Context, day: string): DayDiaryData {
    const out: DayDiaryData = emptyData(day);
    out.review = Diary.load(ctx, day);
    const rows: TranscriptRow[] = MemoryStore.transcripts(ctx, day);
    const sortedRows: TranscriptRow[] = rows.slice().sort((a: TranscriptRow, b: TranscriptRow): number => a.startMs - b.startMs);
    out.lines = sortedRows;
    const dg = MemoryStore.loadDay(ctx, day);
    const stars: StarRec[] = Stars.load(ctx);
    const evs: DiaryEventRow[] = [];
    for (let i = 0; i < dg.events.length; i++) {
      const e: DigestEvent = dg.events[i];
      let s: number = 0;
      let en: number = 0;
      if (e.startMs !== undefined && e.startMs > 0) {
        s = e.startMs;
        en = e.endMs !== undefined && e.endMs >= s ? e.endMs : s;
      } else if (sortedRows.length > 0) {
        const ai: number = Math.max(0, Math.min(sortedRows.length - 1, e.from - 1));
        const bi: number = Math.max(0, Math.min(sortedRows.length - 1, e.to - 1));
        s = sortedRows[ai].startMs;
        en = sortedRows[bi].startMs + sortedRows[bi].durMs;
      }
      evs.push({
        ev: e, index: i, startMs: s, endMs: en,
        starred: Stars.has(stars, day, e.from, e.to),
      });
    }
    evs.sort((a: DiaryEventRow, b: DiaryEventRow): number => a.startMs - b.startMs);
    out.events = evs;

    const todos: TodoItem[] = MemoryStore.listTodos(ctx, true);
    const st: TodoState = MemoryStore.loadState(ctx);
    const allItems: StoredItem[] = MemoryStore.loadItems(ctx);
    const g: DayDiaryGroups = DayDiary.groups(day, todos, st, allItems);
    out.mentioned = g.mentioned;
    out.due = g.due;
    out.done = g.done;
    out.notes = g.notes;
    return out;
  }

  /** 页面已读好 todo/state/items 时直接分组，口径与 load() 完全一致。 */
  static groups(day: string, allTodos: TodoItem[], st: TodoState, allItems: StoredItem[]): DayDiaryGroups {
    const mentioned: TodoItem[] = [];
    const due: TodoItem[] = [];
    const done: TodoItem[] = [];
    for (let i = 0; i < allTodos.length; i++) {
      const t: TodoItem = allTodos[i];
      if (isTaskCat(t.category) && t.day === day) {
        mentioned.push(t);
      }
      if (isTaskCat(t.category) && dueDayOf(t.due) === day) {
        due.push(t);
      }
      if (t.done && t.doneDay === day) {
        done.push(t);
      }
    }
    due.sort((a: TodoItem, b: TodoItem): number => a.due.localeCompare(b.due));
    done.sort((a: TodoItem, b: TodoItem): number => a.content.localeCompare(b.content));
    const notes: StoredItem[] = [];
    // #232 性能：hidden 是 string[]，逐条 indexOf 在归档变大后是 O(N×M)；转 Set 一次查。
    const hiddenSet: Set<string> = new Set<string>(st.hidden);
    for (let i = 0; i < allItems.length; i++) {
      const it: StoredItem = allItems[i];
      if (it.day !== day) {
        continue;
      }
      if (DIARY_NOTE_CATS.indexOf(it.category) < 0) {
        continue;
      }
      if (hiddenSet.has(it.id)) {
        continue;
      }
      notes.push(it);
    }
    return { mentioned: mentioned, due: due, done: done, notes: notes };
  }

  private static reviewMd(rv?: ReviewDoc): string {
    if (rv === undefined || !rv.ok || rv.sections.length === 0) {
      return '';
    }
    const blocks: string[] = [];
    for (let i = 0; i < rv.sections.length; i++) {
      const sec: ReviewSection = rv.sections[i];
      const texts: string[] = [];
      for (let j = 0; j < sec.lines.length; j++) {
        const ln: ReviewLine = sec.lines[j];
        if (ln.text.trim() !== '') {
          texts.push(ln.text.trim());
        }
      }
      if (texts.length === 0) {
        continue;
      }
      if (sec.title === '一句话') {
        blocks.push(texts.join('\n'));
      } else {
        const lines: string[] = [];
        for (let k = 0; k < texts.length; k++) {
          lines.push(`- ${texts[k]}`);
        }
        blocks.push(`**${sec.title}**\n${lines.join('\n')}`);
      }
    }
    let content: string = blocks.join('\n');
    if (content.trim() === '') {
      content = rv.brief.trim();
    }
    if (content === '') {
      return '';
    }
    return `## 回顾\n${content}`;
  }

  private static taskMd(t: TodoItem): string {
    const details: string[] = [];
    if (t.due.trim() !== '') {
      details.push(`截止 ${t.due.trim()}`);
    }
    if (t.who.trim() !== '') {
      details.push(`对方：${t.who.trim()}`);
    }
    const box: string = t.done ? 'x' : ' ';
    const tail: string = details.length === 0 ? '' : `（${details.join(' · ')}）`;
    return `- [${box}] ${t.content}${tail}`;
  }

  private static oneDayMd(d: DayDiaryData, includeLines: boolean): string {
    const sections: string[] = [];
    const rv: string = DayDiary.reviewMd(d.review);
    if (rv !== '') {
      sections.push(rv);
    }
    const evs: DiaryEventRow[] = d.events.slice().sort((a: DiaryEventRow, b: DiaryEventRow): number =>
      a.startMs - b.startMs);
    const evBlocks: string[] = [];
    for (let i = 0; i < evs.length; i++) {
      const row: DiaryEventRow = evs[i];
      const e: DigestEvent = row.ev;
      // 原版：媒体事件未标重点不进日记。
      if (e.scene === '媒体' && !row.starred) {
        continue;
      }
      const parts: string[] = [];
      parts.push(`### ${DayDiary.eventTime(row.startMs, row.endMs)} ${row.starred ? '★ ' : ''}${e.title}（${e.scene}）`);
      if (e.summary.trim() !== '') {
        parts.push(e.summary.trim());
      }
      for (let p = 0; p < e.points.length; p++) {
        const pt: string = e.points[p].trim();
        if (pt !== '') {
          parts.push(`- ${pt}`);
        }
      }
      const detail: string[] = [];
      if (e.people.length > 0) {
        detail.push(`人物：${e.people.join('、')}`);
      }
      const place: string = e.place !== undefined ? e.place.trim() : '';
      if (place !== '') {
        detail.push(`地点：${place}`);
      }
      if (detail.length > 0) {
        parts.push(detail.join(' · '));
      }
      evBlocks.push(parts.join('\n'));
    }
    if (evBlocks.length > 0) {
      sections.push(`## 时间线\n${evBlocks.join('\n\n')}`);
    }
    const taskBlocks: string[] = [];
    if (d.mentioned.length > 0) {
      taskBlocks.push(`**当天提到**\n${d.mentioned.map((t: TodoItem): string => DayDiary.taskMd(t)).join('\n')}`);
    }
    if (d.due.length > 0) {
      taskBlocks.push(`**当天到期**\n${d.due.map((t: TodoItem): string => DayDiary.taskMd(t)).join('\n')}`);
    }
    if (d.done.length > 0) {
      taskBlocks.push(`**当天完成**\n${d.done.map((t: TodoItem): string => DayDiary.taskMd(t)).join('\n')}`);
    }
    if (taskBlocks.length > 0) {
      sections.push(`## 待办\n${taskBlocks.join('\n')}`);
    }
    for (let c = 0; c < DIARY_NOTE_CATS.length; c++) {
      const cat: string = DIARY_NOTE_CATS[c];
      const rows: string[] = [];
      for (let i = 0; i < d.notes.length; i++) {
        if (d.notes[i].category === cat && d.notes[i].content.trim() !== '') {
          rows.push(`- ${d.notes[i].content.trim()}`);
        }
      }
      if (rows.length > 0) {
        sections.push(`## ${cat}\n${rows.join('\n')}`);
      }
    }
    if (includeLines && d.lines.length > 0) {
      const out: string[] = [];
      for (let i = 0; i < d.lines.length; i++) {
        const r: TranscriptRow = d.lines[i];
        if (r.text.trim() === '') {
          continue;
        }
        const who: string = r.spkName !== undefined && r.spkName.trim() !== '' ? r.spkName.trim() : '某人';
        out.push(`**${DayDiary.moment(r.startMs)} ${who}**：${r.text.trim()}`);
      }
      if (out.length > 0) {
        sections.push(`## 原话\n${out.join('\n')}`);
      }
    }
    if (sections.length === 0) {
      return '';
    }
    return `# ${DayDiary.dayTitle(d.day)}\n\n${sections.join('\n\n')}`;
  }

  /** from..to 含两端；没有内容的日子跳过；全都没有返回空串。 */
  static buildMarkdown(ctx: common.Context, from: string, to: string, includeLines: boolean): string {
    if (to < from) {
      return '';
    }
    const days: string[] = [];
    let d: string = from;
    let guard: number = 0;
    while (d <= to && guard < 400) {
      const data: DayDiaryData = DayDiary.load(ctx, d);
      const md: string = DayDiary.oneDayMd(data, includeLines);
      if (md !== '') {
        days.push(md);
      }
      d = addDay(d, 1);
      guard++;
    }
    return days.join('\n\n');
  }

  static exportName(from: string, to: string): string {
    return from === to ? `resound-diary_${from}.md` : `resound-diary_${from}至${to}.md`;
  }

  static writeFile(ctx: common.Context, from: string, to: string, includeLines: boolean): DiaryExportOut {
    const out: DiaryExportOut = { ok: false, path: '', name: DayDiary.exportName(from, to) };
    if (to < from) {
      return out;
    }
    const body: string = DayDiary.buildMarkdown(ctx, from, to, includeLines);
    if (body.trim() === '') {
      return out;
    }
    try {
      const dir: string = `${ctx.filesDir}/export/diary`;
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
      const path: string = `${dir}/${out.name}`;
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, body);
      fileIo.closeSync(f);
      out.ok = true;
      out.path = path;
      log('diary_export_write', `${out.name}:${body.length}`);
    } catch (e) {
      log('diary_export_error', `${e}`);
    }
    return out;
  }

  /** 导出并尽量调起系统分享；同时把全文放进剪贴板，系统里没有能接 Markdown 的应用时也能直接粘贴。 */
  static async shareOrCopy(ctx: common.UIAbilityContext, from: string, to: string, includeLines: boolean): Promise<string> {
    const r: DiaryExportOut = DayDiary.writeFile(ctx, from, to, includeLines);
    if (!r.ok) {
      const check: string = DayDiary.buildMarkdown(ctx, from, to, includeLines);
      return check.trim() === '' ? '这段时间没有内容' : '导出没成功：检查存储空间';
    }
    const body: string = DayDiary.buildMarkdown(ctx, from, to, includeLines);
    let copied: boolean = false;
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, body);
      await pasteboard.getSystemPasteboard().setData(data);
      copied = true;
    } catch (e) {
      log('diary_copy_error', `${e}`);
    }
    let uri: string = '';
    try {
      uri = fileUri.getUriFromPath(r.path);
    } catch (e) {
      uri = '';
    }
    if (uri !== '') {
      const want: Want = {
        action: 'ohos.want.action.sendData',
        type: 'text/markdown',
        parameters: {
          'ability.params.stream': [uri],
        },
      };
      try {
        await ctx.startAbility(want);
        if (copied) {
          return `已导出 ${r.name}，内容已复制到剪贴板（系统没有分享应用时直接粘贴）`;
        }
        return `已导出 ${r.name}，已调起分享`;
      } catch (e) {
        log('diary_share_error', `${e}`);
      }
    }
    if (copied) {
      return `已导出 ${r.name}，内容已复制到剪贴板`;
    }
    return `已导出 ${r.name}`;
  }

  /**
   * 每晚自动备份成功后调用：若 diaryCloudSync 开着，把昨天和今天的日记（不含原话）
   * 写到坚果云 Diary 根下「YYYY-MM-DD.md」。失败只记日志，绝不改备份成功状态。
   */
  static async syncCloud(ctx: common.Context, now: number = Date.now()): Promise<DiarySyncOut> {
    const out: DiarySyncOut = { tried: 0, ok: 0, failed: 0, skipped: true };
    if (!AppFlags.diaryCloudSync) {
      return out;
    }
    out.skipped = false;
    if (!Nutstore.load(ctx)) {
      out.failed = 2;
      log('diary_sync_no_nutstore', 1);
      return out;
    }
    const d: Date = new Date(now);
    const today: string = `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
    const days: string[] = [addDay(today, -1), today];
    for (let i = 0; i < days.length; i++) {
      const day: string = days[i];
      out.tried++;
      try {
        const md: string = DayDiary.buildMarkdown(ctx, day, day, false);
        const r: PutResult = await Nutstore.putDiary(day, md);
        if (r.ok) {
          out.ok++;
        } else {
          out.failed++;
        }
        log('diary_sync', `${day}:${r.code}:${r.ok ? 1 : 0}:${md.length}`);
      } catch (e) {
        out.failed++;
        log('diary_sync_error', `${day}:${e}`);
      }
    }
    return out;
  }
}
