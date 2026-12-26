/**
 * R2 导出：把一天的原文按 Markdown / JSON / CSV 落到 files/export/。
 * 分享优先走系统「发送数据」入口（ohos.want.action.sendData），不支持时退回剪贴板，
 * 保证在没装分享面板的设备上也拿得到内容。
 */
import { common, Want } from '@kit.AbilityKit';
import { fileIo, fileUri } from '@kit.CoreFileKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SegmentStore, TranscriptRow } from './SegmentStore';

const TAG: string = 'Export';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

export enum ExportFormat {
  Md = 0,
  Json = 1,
  Csv = 2,
}

export interface ExportRow {
  id: string;
  day: string;
  time: string;
  startMs: number;
  durMs: number;
  speaker: number;
  name: string;
  text: string;
  overlap: boolean;
}

export interface ExportResult {
  ok: boolean;
  path: string;
  name: string;
  rows: number;
}

/** 文字里放哪几节：摘要 → 待办 → 原话，和原版 ExportTextPart 同顺序。 */
export enum ExportTextPart {
  Summary = 0,
  Todos = 1,
  Lines = 2,
}

/** Txt 带 BOM（电脑直接打开不乱码）；Markdown 分级标题、待办用列表。 */
export enum ExportTextFormat {
  Txt = 0,
  Markdown = 1,
}

/** 渲染只需要这三样，不 import Digest，避免导出模块被整理链路拖着走。 */
export interface ExportEventLine {
  at: number;
  title: string;
  summary: string;
}

export interface ExportTodoLine {
  done: boolean;
  category: string;
  content: string;
  due: string;
}

export interface ExportRenderReq {
  title: string;
  day: string;
  /** ExportTextPart 的值数组；空 = 只出音频。 */
  parts: number[];
  format: ExportTextFormat;
  includeAudio: boolean;
  durationMs: number;
  /** 读不出来的段数：如实写进文件头，不假装完整。 */
  failed: number;
  people: string[];
  events: ExportEventLine[];
  todos: ExportTodoLine[];
  rows: TranscriptRow[];
  /** 每行在合成音频里的起点（毫秒）；不带音频时为空对象。 */
  positions: Record<string, number>;
}

export interface ExportRenderOut {
  text: string;
  srt: string;
}

/** 落盘结果：文字与字幕各一份，没出就是空串。 */
export interface ExportFiles {
  textPath: string;
  textName: string;
  srtPath: string;
  srtName: string;
}

export class Export {
  static dir(ctx: common.Context): string {
    const d: string = `${ctx.filesDir}/export`;
    try {
      if (!fileIo.accessSync(d)) {
        fileIo.mkdirSync(d, true);
      }
    } catch (e) {
      log('export_mkdir_error', `${e}`);
    }
    return d;
  }

  static ext(fmt: ExportFormat): string {
    if (fmt === ExportFormat.Json) {
      return 'json';
    }
    if (fmt === ExportFormat.Csv) {
      return 'csv';
    }
    return 'md';
  }

  static stamp(ms: number): string {
    const d: Date = new Date(ms);
    const p = (n: number): string => n < 10 ? `0${n}` : `${n}`;
    return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
  }

  static who(r: TranscriptRow): string {
    return r.spkName !== '' ? r.spkName : `说话人${r.speaker}`;
  }

  static csvCell(s: string): string {
    const v: string = s === undefined || s === null ? '' : s;
    return `"${v.split('"').join('""')}"`;
  }

  static buildMarkdown(day: string, rows: TranscriptRow[]): string {
    const out: string[] = [];
    out.push(`# ${day} 涛声原文`);
    out.push('');
    out.push(`共 ${rows.length} 行。时间 / 说话人 / 内容。`);
    out.push('');
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      const text: string = r.text !== '' ? r.text : '（空）';
      out.push(`- **${Export.stamp(r.startMs)}** ${Export.who(r)}：${text}`);
    }
    out.push('');
    return out.join('\n');
  }

  /**
   * 区间版 Markdown：旧口径（只列原话行）。音频导出已改走 render()，这里只留给一次性预览用。
   */
  static buildRangeMarkdown(day: string, rows: TranscriptRow[], fromMs: number, toMs: number): string {
    const out: string[] = [];
    out.push(`# ${day} ${Export.stamp(fromMs)}–${Export.stamp(toMs)} 涛声原文`);
    out.push('');
    out.push(`区间内 ${rows.length} 行，与同名音频逐段对应。时间 / 说话人 / 内容。`);
    out.push('');
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      const text: string = r.text !== '' ? r.text : '（空）';
      out.push(`- **${Export.stamp(r.startMs)}** ${Export.who(r)}：${text}`);
    }
    out.push('');
    return out.join('\n');
  }

  static buildJson(day: string, rows: TranscriptRow[]): string {
    const items: ExportRow[] = [];
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      const row: ExportRow = {
        id: r.id,
        day: day,
        time: Export.stamp(r.startMs),
        startMs: r.startMs,
        durMs: r.durMs,
        speaker: r.speaker,
        name: Export.who(r),
        text: r.text,
        overlap: r.overlap === true,
      };
      items.push(row);
    }
    return JSON.stringify({ day: day, exportedAt: Date.now(), rows: items }, null, 2);
  }

  static buildCsv(day: string, rows: TranscriptRow[]): string {
    const out: string[] = [];
    out.push('day,time,startMs,durMs,speaker,name,text,overlap');
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      out.push([
        Export.csvCell(day),
        Export.csvCell(Export.stamp(r.startMs)),
        `${r.startMs}`,
        `${r.durMs}`,
        `${r.speaker}`,
        Export.csvCell(Export.who(r)),
        Export.csvCell(r.text),
        r.overlap === true ? '1' : '0',
      ].join(','));
    }
    out.push('');
    return out.join('\n');
  }

  /** 毫秒 → mm:ss（列表里的位置，口径同原版 position()）。 */
  static position(ms: number): string {
    const m: number = Math.floor(ms / 60000);
    const s: number = Math.floor(ms / 1000) % 60;
    return `${m < 10 ? '0' : ''}${m}:${s < 10 ? '0' : ''}${s}`;
  }

  /** 毫秒 → HH:MM:SS,mmm（SRT 时间戳，逗号是规范要求，不能写成点）。 */
  static subtitle(ms: number): string {
    const v: number = Math.max(0, Math.floor(ms));
    const h: number = Math.floor(v / 3600000);
    const m: number = Math.floor(v / 60000) % 60;
    const s: number = Math.floor(v / 1000) % 60;
    const frac: number = v % 1000;
    const p2 = (n: number): string => n < 10 ? `0${n}` : `${n}`;
    const p3 = (n: number): string => n < 10 ? `00${n}` : (n < 100 ? `0${n}` : `${n}`);
    return `${p2(h)}:${p2(m)}:${p2(s)},${p3(frac)}`;
  }

  /** Markdown 里把原话当普通文字转义，避免原文中的标题/列表/HTML 改掉文档结构。 */
  static escapeMd(s: string): string {
    const marks: string = '\\`*_{}[]<>#!|.-+';
    let out: string = '';
    for (let i = 0; i < s.length; i++) {
      const ch: string = s.charAt(i);
      if (marks.indexOf(ch) >= 0) {
        out += '\\';
      }
      out += ch;
    }
    return out;
  }

  /**
   * 一次导出要的那份文字（TXT / Markdown）和字幕（SRT）。
   * 口径照原版 ExportText.render：头部写日期/时长/人名/失败段，分节按 摘要→待办→原话，
   * 原话行是「[位置] 当时时刻 说话人：内容」，SRT 时间轴对齐合成后的音频。
   */
  static render(req: ExportRenderReq): ExportRenderOut {
    const md: boolean = req.format === ExportTextFormat.Markdown;
    const plain = (v: string): string => v.replace(/[\r\n]+/g, ' ');
    const text = (v: string): string => md ? Export.escapeMd(plain(v)) : plain(v);
    const chunks: string[] = [];
    const line = (v: string): void => {
      chunks.push(md ? `${v}  \n` : `${v}\n`);
    };
    const blank = (): void => {
      chunks.push('\n');
    };
    const section = (name: string): void => {
      chunks.push(md ? `\n## ${name}\n\n` : `\n${name}\n\n`);
    };

    chunks.push(md ? `# ${text(req.title)}\n\n` : `${text(req.title)}\n`);
    line(`日期：${text(req.day)}`);
    if (req.includeAudio) {
      line(`总时长：${Export.position(req.durationMs)}`);
    }
    if (req.people.length > 0) {
      line(`人名：${text(req.people.join('、'))}`);
    }
    if (req.failed > 0) {
      line(`有 ${req.failed} 段录音读不出来，已跳过音频，原话保留`);
    }

    if (req.parts.indexOf(ExportTextPart.Summary) >= 0) {
      section('摘要');
      if (req.events.length === 0) {
        line('无摘要');
      }
      for (let i = 0; i < req.events.length; i++) {
        const e: ExportEventLine = req.events[i];
        chunks.push(md ? `### ${text(Export.stamp(e.at))} ${text(e.title)}\n\n` : `${text(Export.stamp(e.at))} ${text(e.title)}\n\n`);
        line(text(e.summary));
        blank();
      }
    }

    if (req.parts.indexOf(ExportTextPart.Todos) >= 0) {
      section('待办');
      if (req.todos.length === 0) {
        line('无待办与约定');
      }
      for (let i = 0; i < req.todos.length; i++) {
        const t: ExportTodoLine = req.todos[i];
        const due: string = t.due !== '' ? t.due : '未设置';
        const state: string = t.done ? '已完成' : '未完成';
        const body: string = `${state} · ${text(t.category)}：${text(t.content)} · 到期：${text(due)}`;
        line(md ? `${t.done ? '- [x] ' : '- [ ] '}${body}` : body);
      }
    }

    if (req.parts.indexOf(ExportTextPart.Lines) >= 0) {
      section('原话');
      for (let i = 0; i < req.rows.length; i++) {
        const r: TranscriptRow = req.rows[i];
        const body: string = r.text !== '' ? r.text : '（空）';
        const at: number = req.positions[r.id] === undefined ? -1 : req.positions[r.id];
        const where: string = req.includeAudio ? `[${at >= 0 ? Export.position(at) : '—'}] ` : '';
        line(`${where}${Export.stamp(r.startMs)} ${text(Export.who(r))}：${text(body)}`);
      }
      if (req.rows.length === 0) {
        line('无原话');
      }
    }

    let srt: string = '';
    if (req.includeAudio) {
      // 先算每条字幕的起止：结束时间不能越过下一条的起点，否则播放器会同时挂两句。
      const picked: TranscriptRow[] = [];
      const starts: number[] = [];
      const ends: number[] = [];
      for (let i = 0; i < req.rows.length; i++) {
        const r: TranscriptRow = req.rows[i];
        const at: number = req.positions[r.id] === undefined ? -1 : req.positions[r.id];
        if (at < 0) {
          continue;
        }
        const end: number = at + Math.max(0, r.durMs);
        if (end <= at) {
          continue;
        }
        picked.push(r);
        starts.push(at);
        ends.push(end);
      }
      for (let i = 0; i < ends.length - 1; i++) {
        if (ends[i] > starts[i + 1]) {
          ends[i] = starts[i + 1];
        }
      }
      let n: number = 0;
      for (let i = 0; i < starts.length; i++) {
        if (ends[i] <= starts[i]) {
          continue;
        }
        n++;
        srt += `${n}\n${Export.subtitle(starts[i])} --> ${Export.subtitle(ends[i])}\n`;
        srt += `${Export.who(picked[i])}：${plain(picked[i].text)}\n\n`;
      }
    }
    return { text: chunks.join(''), srt: srt };
  }

  /** 写文件：TXT 前面加 BOM，Windows 记事本打开中文不乱码（原版 ExportTextFormat 的约定）。 */
  static writeRender(dir: string, base: string, out: ExportRenderOut, markdown: boolean): ExportFiles {
    const res: ExportFiles = { textPath: '', textName: '', srtPath: '', srtName: '' };
    if (out.text !== '') {
      const name: string = `${base}.${markdown ? 'md' : 'txt'}`;
      const body: string = markdown ? out.text : `\uFEFF${out.text}`;
      Export.put(`${dir}/${name}`, body);
      res.textName = name;
      res.textPath = `${dir}/${name}`;
    }
    if (out.srt !== '') {
      const name: string = `${base}.srt`;
      // SRT 也带 BOM：部分播放器（含 Windows 自带）不带 BOM 会把中文首行当乱码。
      Export.put(`${dir}/${name}`, `\uFEFF${out.srt}`);
      res.srtName = name;
      res.srtPath = `${dir}/${name}`;
    }
    return res;
  }

  static put(path: string, body: string): void {
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    try {
      fileIo.writeSync(f.fd, body);
    } finally {
      fileIo.closeSync(f);
    }
  }

  static content(day: string, rows: TranscriptRow[], fmt: ExportFormat): string {
    if (fmt === ExportFormat.Json) {
      return Export.buildJson(day, rows);
    }
    if (fmt === ExportFormat.Csv) {
      return Export.buildCsv(day, rows);
    }
    return Export.buildMarkdown(day, rows);
  }

  /** 导出当天；文件落在 files/export/<day>.<ext>，同名覆盖。 */
  static write(ctx: common.Context, day: string, fmt: ExportFormat): ExportResult {
    const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
    const name: string = `${day}.${Export.ext(fmt)}`;
    const path: string = `${Export.dir(ctx)}/${name}`;
    const body: string = Export.content(day, rows, fmt);
    try {
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, body);
      fileIo.closeSync(f);
      log('export_write', `${name}:${rows.length}`);
      return { ok: true, path: path, name: name, rows: rows.length };
    } catch (e) {
      log('export_write_error', `${e}`);
      return { ok: false, path: '', name: name, rows: rows.length };
    }
  }

  /** 先试系统分享入口，失败退回剪贴板；返回给页面提示用的字符串。 */
  static async shareOrCopy(ctx: common.UIAbilityContext, day: string, fmt: ExportFormat): Promise<string> {
    const r: ExportResult = Export.write(ctx, day, fmt);
    if (!r.ok) {
      return '导出失败：检查存储空间';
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
        type: fmt === ExportFormat.Md ? 'text/markdown' :
          (fmt === ExportFormat.Json ? 'application/json' : 'text/comma-separated-values'),
        parameters: {
          'ability.params.stream': [uri],
        },
      };
      try {
        await ctx.startAbility(want);
        return `已导出 ${r.name}，已调起分享`;
      } catch (e) {
        log('export_share_error', `${e}`);
      }
    }
    const body: string = Export.content(day, SegmentStore.loadTranscripts(ctx, day), fmt);
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, body);
      await pasteboard.getSystemPasteboard().setData(data);
      return `已导出 ${r.name}，内容已复制到剪贴板`;
    } catch (e) {
      log('export_copy_error', `${e}`);
      return `已导出 ${r.name}`;
    }
  }
}
