/**
 * D1 每日回顾（日日记）：对齐原版 review.md 口径。
 * 输入只给已整理的事件 + 提取项（不给原话），输出 JSON：brief + 分栏 lines（每条带 eventId）。
 * 落盘 files/diary/<day>.json；推送 daily 时把回顾插进 <!-- resound:reviews --> 那一区。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { DigestEvent, DigestItem, Digest, AskReply } from './Digest';
import { MemoryStore, TodoItem } from './MemoryStore';
import { Prompts, promptStamp } from './Prompts';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
}

function writeText(path: string, text: string): void {
  const f: fileIo.File = fileIo.openSync(path,
    fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(f.fd, text);
  fileIo.closeSync(f);
}

export interface ReviewLine {
  text: string;
  eventId: number;
}

export interface ReviewSection {
  title: string;
  lines: ReviewLine[];
}

export interface ReviewDoc {
  day: string;
  at: number;
  ok: boolean;
  brief: string;
  sections: ReviewSection[];
  promptStamp: string;
  /** 实际出结果的模型（主模型被截断时会切备用，写清楚免得对不上）。 */
  model?: string;
  err: string;
}

interface RawLine {
  text?: string;
  eventId?: number;
}

interface RawSection {
  title?: string;
  lines?: RawLine[];
}

interface RawReview {
  brief?: string;
  sections?: RawSection[];
}

/** 原版固定栏目顺序：模型乱序或自造栏目都在这里被收拢，界面和文档才不会一会一个样。 */
const ORDER: string[] = ['一句话', '发生了什么', '待办', '值得留意', '灵感', '心力'];

export class Diary {
  private static dir(ctx: common.Context): string {
    const p: string = `${ctx.filesDir}/diary`;
    if (!fileIo.accessSync(p)) {
      fileIo.mkdirSync(p, true);
    }
    return p;
  }

  static path(ctx: common.Context, day: string): string {
    return `${Diary.dir(ctx)}/${day}.json`;
  }

  static load(ctx: common.Context, day: string): ReviewDoc | undefined {
    const p: string = Diary.path(ctx, day);
    if (!fileIo.accessSync(p)) {
      return undefined;
    }
    try {
      return JSON.parse(readText(p)) as ReviewDoc;
    } catch (e) {
      log('diary_load_error', `${day}:${e}`);
      return undefined;
    }
  }

  static markdown(doc: ReviewDoc): string {
    if (!doc.ok || doc.sections.length === 0) {
      return '';
    }
    let s: string = `## 每日回顾\n`;
    if (doc.brief !== '') {
      s += `> ${doc.brief}\n\n`;
    }
    for (let i = 0; i < doc.sections.length; i++) {
      const sec: ReviewSection = doc.sections[i];
      s += `### ${sec.title}\n`;
      for (let j = 0; j < sec.lines.length; j++) {
        const ln: ReviewLine = sec.lines[j];
        s += `- ${ln.text}`;
        if (ln.eventId > 0) {
          s += ` <a href="#E${ln.eventId}">E${ln.eventId}</a>`;
        }
        s += '\n';
      }
    }
    return s;
  }

  private static input(day: string, rows: number, events: DigestEvent[], items: DigestItem[],
    todos: TodoItem[]): string {
    const evs: string[] = [];
    for (let i = 0; i < events.length; i++) {
      const e: DigestEvent = events[i];
      const ppl: string = e.people.length > 0 ? e.people.join('、') : '未知';
      const place: string = e.place && e.place !== '' ? e.place : '';
      evs.push(`{id:${i + 1},scene:"${e.scene}",people:[${ppl === '未知' ? '' : `"${ppl}"`}],` +
        `place:"${place}",title:"${e.title}",summary:"${e.summary}"}`);
    }
    const its: string[] = [];
    for (let i = 0; i < items.length; i++) {
      const it: DigestItem = items[i];
      let state: string = 'open';
      const hit: TodoItem | undefined = todos.find((t: TodoItem) => t.content === it.content);
      if (hit && hit.done) {
        state = 'done';
      }
      its.push(`{category:"${it.category}",content:"${it.content}",due:"${it.due}",state:"${state}"}`);
    }
    return `{"date":"${day}","timeWindow":"${day} 00:00-24:00","rows":${rows},` +
      `"events":[${evs.join(',')}],"items":[${its.join(',')}]}`;
  }

  static async generate(ctx: common.Context, day: string): Promise<ReviewDoc> {
    const now: number = Date.now();
    const tpl: string = Prompts.text(ctx, 'review').replace('{{APP_NAME}}', '涛声');
    const stamp: string = promptStamp(tpl);
    const fail = (err: string): ReviewDoc => {
      const d: ReviewDoc = {
        day: day, at: now, ok: false, brief: '', sections: [], promptStamp: stamp, err: err,
      };
      log('diary_fail', `${day}:${err}`);
      return d;
    };
    if (!Digest.load(ctx)) {
      return fail('整理模型未配置');
    }
    const rows: number = MemoryStore.transcripts(ctx, day).length;
    if (rows === 0) {
      return fail('这一天还没有转写内容');
    }
    const pack = MemoryStore.loadDay(ctx, day);
    const items: DigestItem[] = MemoryStore.itemsOfDay(ctx, day);
    if (pack.events.length === 0) {
      return fail('这一天还没有整理出事件，先整理再生成回顾');
    }
    const todos: TodoItem[] = MemoryStore.listTodos(ctx, true);
    const user: string = Diary.input(day, rows, pack.events, items, todos);
    let reply: AskReply;
    try {
      reply = await Digest.ask(ctx, tpl, user, '回顾');
    } catch (e) {
      const msg: string = (e as Error).message ? (e as Error).message : `${e}`;
      return fail(msg);
    }
    const doc: ReviewDoc = Diary.parse(day, reply.content, stamp);
    doc.model = reply.provider;
    if (!doc.ok) {
      return doc;
    }
    try {
      writeText(Diary.path(ctx, day), JSON.stringify(doc));
    } catch (e) {
      log('diary_save_error', `${day}:${e}`);
    }
    log('diary_done', `${day}:${doc.sections.length}栏/${doc.brief.length}字/${reply.provider}`);
    return doc;
  }

  static parse(day: string, content: string, stamp: string): ReviewDoc {
    const at: number = Date.now();
    let body: string = content.trim();
    if (body.startsWith('```')) {
      const nl: number = body.indexOf('\n');
      body = nl >= 0 ? body.substring(nl + 1) : body;
      if (body.endsWith('```')) {
        body = body.substring(0, body.length - 3);
      }
    }
    const l: number = body.indexOf('{');
    const r: number = body.lastIndexOf('}');
    if (l >= 0 && r > l) {
      body = body.substring(l, r + 1);
    }
    let raw: RawReview;
    try {
      raw = JSON.parse(body) as RawReview;
    } catch (e) {
      return {
        day: day, at: at, ok: false, brief: '', sections: [], promptStamp: stamp,
        err: '返回格式不是 JSON，已保留上一次回顾',
      };
    }
    const secs: ReviewSection[] = [];
    const rawSecs: RawSection[] = raw.sections ? raw.sections : [];
    for (let i = 0; i < ORDER.length; i++) {
      const name: string = ORDER[i];
      for (let j = 0; j < rawSecs.length; j++) {
        const rs: RawSection = rawSecs[j];
        if (!rs.title || rs.title.trim() !== name) {
          continue;
        }
        const lines: ReviewLine[] = [];
        const rl: RawLine[] = rs.lines ? rs.lines : [];
        for (let k = 0; k < rl.length; k++) {
          const t: string = rl[k].text ? rl[k].text as string : '';
          if (t.trim() === '') {
            continue;
          }
          const id: number = Number(rl[k].eventId);
          lines.push({ text: t.trim(), eventId: Number.isNaN(id) ? 0 : id });
        }
        if (lines.length > 0) {
          secs.push({ title: name, lines: lines });
        }
      }
    }
    const brief: string = raw.brief ? raw.brief.trim() : '';
    if (secs.length === 0) {
      return {
        day: day, at: at, ok: false, brief: brief, sections: [], promptStamp: stamp,
        err: '回顾没有可用栏目，已保留上一次回顾',
      };
    }
    return { day: day, at: at, ok: true, brief: brief, sections: secs, promptStamp: stamp, err: '' };
  }

  static timeText(ms: number): string {
    return clock(ms);
  }
}
