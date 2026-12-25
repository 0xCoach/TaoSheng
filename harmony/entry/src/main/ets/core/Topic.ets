/**
 * 专题（Topic）数据层：对齐原版 shared/.../topic 的口径。
 *
 * 原版专题不是「文本聚类」，而是**一段有始有终的录音会话**：
 *   - 五种类型 Meeting 会议 / Training 培训 / Call 通话·访谈 / Script 口播稿 / Normal 普通；
 *   - 八种状态 Scheduled 已排期 / Running 进行中 / Paused 已暂停 / Ended 已结束 /
 *     Summarizing 整理中 / Done 完成 / Failed 失败 / Cancelled 已取消；
 *   - 一个专题有若干时段 topic_spans（[startAt, endAt)，暂停再继续就多一段），
 *     一句原话只归一个专题（按时间落在哪个时段判断）；
 *   - 会中可以「★ 记一下」打点（topic_marks），整理时作为「用户标记的重点」信号；
 *   - 开启时回看最近 2 分钟（LOOK_BACK），一次最长 4 小时（MAX_DURATION）。
 *
 * 存储（没有 Room，落文件）：
 *   files/topics.json — { seq, list: [TopicRec] }
 * 时段与打点直接内嵌在专题里，和原版两张从表等价（专题删了从表跟着走）。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { TranscriptRow } from './SegmentStore';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

export function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

export function clockOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

/* ── 类型与状态（原版字面量，落盘不翻译） ───────────────────────── */

export const KIND_MEETING: string = 'Meeting';
export const KIND_TRAINING: string = 'Training';
export const KIND_CALL: string = 'Call';
export const KIND_SCRIPT: string = 'Script';
export const KIND_NORMAL: string = 'Normal';
export const KINDS: string[] = [KIND_MEETING, KIND_TRAINING, KIND_CALL, KIND_SCRIPT, KIND_NORMAL];

export const ST_SCHEDULED: string = 'Scheduled';
export const ST_RUNNING: string = 'Running';
export const ST_PAUSED: string = 'Paused';
export const ST_ENDED: string = 'Ended';
export const ST_SUMMARIZING: string = 'Summarizing';
export const ST_DONE: string = 'Done';
export const ST_FAILED: string = 'Failed';
export const ST_CANCELLED: string = 'Cancelled';

/** 原版 TopicPolicy 的三个常量，一个字不改。 */
export const LOOK_BACK_MS: number = 120000;
export const MAX_DURATION_MS: number = 4 * 60 * 60000;
export const QUIET_MS: number = 15 * 60000;

export function kindTitle(kind: string): string {
  if (kind === KIND_MEETING) {
    return '会议';
  }
  if (kind === KIND_TRAINING) {
    return '培训';
  }
  if (kind === KIND_CALL) {
    return '通话 / 访谈';
  }
  if (kind === KIND_SCRIPT) {
    return '口播稿';
  }
  return '普通';
}

/** 类型说明（原版开始弹层里每种的副标题，逐字）。 */
export function kindDesc(kind: string): string {
  if (kind === KIND_MEETING) {
    return '多人讨论，结束后出会议纪要';
  }
  if (kind === KIND_TRAINING) {
    return '一人主讲，不区分说话人，出培训笔记';
  }
  if (kind === KIND_CALL) {
    return '两人一来一回，出通话记录';
  }
  if (kind === KIND_SCRIPT) {
    return '对着手机口述，出整理版和原话版两份稿子';
  }
  return '合成一件事，不出纪要';
}

export function statusTitle(st: string): string {
  if (st === ST_RUNNING) {
    return '正在录';
  }
  if (st === ST_PAUSED) {
    return '已暂停';
  }
  if (st === ST_SCHEDULED) {
    return '已预约';
  }
  if (st === ST_SUMMARIZING) {
    return '整理中';
  }
  if (st === ST_DONE) {
    return '已结束';
  }
  if (st === ST_FAILED) {
    return '生成失败';
  }
  if (st === ST_CANCELLED) {
    return '已取消';
  }
  return '已结束';
}

/* ── 记录结构 ─────────────────────────────────────────────── */

/** 一个时段 [startAt, endAt)；endAt 为 0 表示还开着（进行中）。 */
export interface TopicSpan {
  startAt: number;
  endAt: number;
}

/** 会中打点（原版 topic_marks 只有时刻，label 恒空）。 */
export interface TopicMark {
  at: number;
}

/**
 * 纪要里的一段。原版每个类型有自己的字段表（assets/skills/*.json），
 * 这里把字段表照抄成段落：key/label 与原版一致，kind 决定怎么渲染。
 */
export interface TopicSection {
  key: string;
  label: string;
  /** text 一段话 / bullets 分条 / check 勾选清单 */
  kind: string;
  text: string;
  items: string[];
  /** 必填段为空时这张纪要算不合格（原版 required）。 */
  required: boolean;
}

export interface TopicRec {
  id: number;
  kind: string;
  /** 名字可以为空（原版允许不填，界面显示类型名）。 */
  name: string;
  status: string;
  createdAt: number;
  /** 计划结束的分钟数：0 = 我来结束。 */
  plannedMinutes: number;
  /** 预约的开始时刻（0 = 不是预约）。原版 plannedStartAt。 */
  plannedStartAt: number;
  /** 计划结束时刻（0 = 没定；预约一定有）。原版 plannedEndAt，deadline 拿它优先。 */
  plannedEndAt: number;
  /** 重复的星期位掩码：bit0 周一 … bit6 周日；0 = 只这一次。原版 repeatRule。 */
  repeatMask: number;
  /** 已经提醒过「还有 5 分钟结束」的那个 deadline（防同一条提醒刷屏）。原版 endingNotifiedAt。 */
  endingNotifiedAt: number;
  /** 已经提醒过「15 分钟没人说话」的那次最后说话时刻（新的说话会再提醒一次）。原版 quietNotifiedAfter。 */
  quietNotifiedAfter: number;
  spans: TopicSpan[];
  marks: TopicMark[];
  /** 纪要全文（Normal/Script 之外的类型都写这里）。 */
  summary: string;
  /** 纪要分段（按类型的字段表，原版成卡时用的就是这几项）。 */
  sections: TopicSection[];
  /** 要点列表（纪要用的分条）。 */
  points: string[];
  /** 口播稿两版。 */
  organized: string;
  verbatim: string;
  /** 这段专题合成的那件事落在哪一天、哪条事件（打开能跳过去）。 */
  eventDay: string;
  eventId: string;
  provider: string;
  error: string;
  revision: number;
  starred: boolean;
  /**
   * 上次出纪要时，这场一共吃进了多少句原话（原版 checkpoint 里的 inputKey 指纹）。
   * 之后如果这场里又冒出更多原话（离线补转写、整理晚到），说明纪要有东西没吃到，
   * 由 TopicDigest.lateIds 找出来重跑一次。
   */
  digestCount: number;
  /** 上次补整理尝试的时刻：失败也记，10 分钟内不再重试，别拿模型反复烧。 */
  lateTryAt: number;
  /**
   * 「补一场过去的」选定的区间。纪要真生成成功后才按这个区间把已整理的事摘掉；
   * 生成失败就原样留着，用户的事和重点都不会凭空消失。
   */
  pickStart?: number;
  pickEnd?: number;
}

interface TopicFile {
  seq: number;
  list: TopicRec[];
}

/** 预约结果：失败带原版那句可展示文案，界面直接显示。 */
export interface TopicScheduleResult {
  ok: boolean;
  id: number;
  error: string;
}

/** 一次 tick 的产出，调用方据此提示用户、补跑纪要。 */
export interface TopicTick {
  /** 预约到点、刚刚自动开始的专题。 */
  started: number[];
  /** 到点自动结束（转整理中）的专题，要出纪要。 */
  ended: number[];
  /** 还有 5 分钟结束。 */
  ending: number[];
  /** 15 分钟没人说话。 */
  quiet: number[];
}

export class Topic {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/topics.json`;
  }

  static load(ctx: common.Context): TopicRec[] {
    try {
      const p: string = Topic.path(ctx);
      if (!fileIo.accessSync(p)) {
        return [];
      }
      const rd = JSON.parse(readText(p)) as TopicFile;
      if (rd === null || rd === undefined || rd.list === null || rd.list === undefined) {
        return [];
      }
      const out: TopicRec[] = [];
      for (let i = 0; i < rd.list.length; i++) {
        const r: TopicRec | null = Topic.normalize(rd.list[i]);
        if (r !== null) {
          out.push(r);
        }
      }
      out.sort((a: TopicRec, b: TopicRec): number => b.createdAt - a.createdAt);
      return out;
    } catch (e) {
      log('topic_load_error', `${e}`);
      return [];
    }
  }

  /** 老数据/手写数据的兜底：缺字段补默认，状态不认识按已结束。 */
  static normalize(r: TopicRec): TopicRec | null {
    if (r === null || r === undefined || !(r.id > 0)) {
      return null;
    }
    const spans: TopicSpan[] = [];
    const rawSpans: TopicSpan[] = r.spans ? r.spans : [];
    for (let i = 0; i < rawSpans.length; i++) {
      const s: TopicSpan = rawSpans[i];
      if (s !== null && s !== undefined && s.startAt > 0) {
        spans.push({ startAt: s.startAt, endAt: s.endAt ? s.endAt : 0 });
      }
    }
    spans.sort((a: TopicSpan, b: TopicSpan): number => a.startAt - b.startAt);
    const marks: TopicMark[] = [];
    const rawMarks: TopicMark[] = r.marks ? r.marks : [];
    for (let i = 0; i < rawMarks.length; i++) {
      if (rawMarks[i] !== null && rawMarks[i] !== undefined && rawMarks[i].at > 0) {
        marks.push({ at: rawMarks[i].at });
      }
    }
    marks.sort((a: TopicMark, b: TopicMark): number => a.at - b.at);
    const out: TopicRec = {
      id: r.id,
      kind: KINDS.indexOf(r.kind) >= 0 ? r.kind : KIND_NORMAL,
      name: r.name ? r.name : '',
      status: r.status ? r.status : ST_DONE,
      createdAt: r.createdAt ? r.createdAt : (spans.length > 0 ? spans[0].startAt : 0),
      plannedMinutes: r.plannedMinutes ? r.plannedMinutes : 0,
      plannedStartAt: r.plannedStartAt ? r.plannedStartAt : 0,
      plannedEndAt: r.plannedEndAt ? r.plannedEndAt : 0,
      repeatMask: r.repeatMask ? r.repeatMask : 0,
      endingNotifiedAt: r.endingNotifiedAt ? r.endingNotifiedAt : 0,
      quietNotifiedAfter: r.quietNotifiedAfter ? r.quietNotifiedAfter : 0,
      spans: spans,
      marks: marks,
      summary: r.summary ? r.summary : '',
      sections: Topic.sectionsOf(r),
      points: r.points ? r.points : [],
      organized: r.organized ? r.organized : '',
      verbatim: r.verbatim ? r.verbatim : '',
      eventDay: r.eventDay ? r.eventDay : '',
      eventId: r.eventId ? r.eventId : '',
      provider: r.provider ? r.provider : '',
      error: r.error ? r.error : '',
      revision: r.revision ? r.revision : 0,
      starred: r.starred === true,
      digestCount: r.digestCount ? r.digestCount : 0,
      lateTryAt: r.lateTryAt ? r.lateTryAt : 0,
      pickStart: r.pickStart ? r.pickStart : 0,
      pickEnd: r.pickEnd ? r.pickEnd : 0,
    };
    return out;
  }

  /** 纪要分段：缺字段补默认，坏条目丢掉。 */
  static sectionsOf(r: TopicRec): TopicSection[] {
    const out: TopicSection[] = [];
    const raw: TopicSection[] = r.sections ? r.sections : [];
    for (let i = 0; i < raw.length; i++) {
      const s: TopicSection = raw[i];
      if (s === null || s === undefined || !s.key) {
        continue;
      }
      out.push({
        key: s.key,
        label: s.label ? s.label : s.key,
        kind: s.kind === 'bullets' || s.kind === 'check' ? s.kind : 'text',
        text: s.text ? s.text : '',
        items: s.items ? s.items : [],
        required: s.required === true,
      });
    }
    return out;
  }

  /**
   * 文件里记的自增水位。原版主键单调递增、删了也不回头复用；鸿蒙这边要是只看
   * 「现有最大 id」，删掉最后一场再补一场就会拿到同一个 id，而整理结果里可能
   * 还留着那个 id 的事件（历史孤儿），新建的专题会把它当成自己的，删也删不干净。
   */
  private static seqOf(ctx: common.Context): number {
    try {
      const p: string = Topic.path(ctx);
      if (!fileIo.accessSync(p)) {
        return 0;
      }
      const rd = JSON.parse(readText(p)) as TopicFile;
      if (rd === null || rd === undefined) {
        return 0;
      }
      return rd.seq > 0 ? rd.seq : 0;
    } catch (e) {
      return 0;
    }
  }

  /** 下一个 id = max(文件水位, 现有最大 id) + 1。 */
  private static nextId(ctx: common.Context, list: TopicRec[]): number {
    let seq: number = Topic.seqOf(ctx);
    for (let i = 0; i < list.length; i++) {
      if (list[i].id > seq) {
        seq = list[i].id;
      }
    }
    return seq + 1;
  }

  private static save(ctx: common.Context, list: TopicRec[]): void {
    try {
      let seq: number = Topic.seqOf(ctx);
      for (let i = 0; i < list.length; i++) {
        if (list[i].id > seq) {
          seq = list[i].id;
        }
      }
      const data: TopicFile = { seq: seq, list: list };
      const f: fileIo.File = fileIo.openSync(Topic.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(data));
      fileIo.closeSync(f);
    } catch (e) {
      log('topic_save_error', `${e}`);
    }
  }

  /** 当前专题：原版是 `status IN (Running, Paused) ORDER BY createdAt, id LIMIT 1`。 */
  static current(ctx: common.Context): TopicRec | null {
    const list: TopicRec[] = Topic.load(ctx);
    let hit: TopicRec | null = null;
    for (let i = 0; i < list.length; i++) {
      const t: TopicRec = list[i];
      if (t.status !== ST_RUNNING && t.status !== ST_PAUSED) {
        continue;
      }
      if (hit === null || t.createdAt < hit.createdAt) {
        hit = t;
      }
    }
    return hit;
  }

  static byId(ctx: common.Context, id: number): TopicRec | null {
    const list: TopicRec[] = Topic.load(ctx);
    for (let i = 0; i < list.length; i++) {
      if (list[i].id === id) {
        return list[i];
      }
    }
    return null;
  }

  static update(ctx: common.Context, rec: TopicRec): void {
    const list: TopicRec[] = Topic.load(ctx);
    let hit: boolean = false;
    for (let i = 0; i < list.length; i++) {
      if (list[i].id === rec.id) {
        list[i] = rec;
        hit = true;
        break;
      }
    }
    if (!hit) {
      list.push(rec);
    }
    Topic.save(ctx, list);
  }

  /**
   * 开始一场专题：回看最近 2 分钟（原版 LOOK_BACK），状态 Running。
   * 返回落盘后的记录；已有进行中的专题就不重复开（原版 current 唯一）。
   */
  static start(ctx: common.Context, kind: string, name: string, plannedMinutes: number,
    now: number = Date.now()): TopicRec | null {
    const cur: TopicRec | null = Topic.current(ctx);
    if (cur !== null) {
      log('topic_start_busy', `${cur.id}`);
      return cur;
    }
    const list: TopicRec[] = Topic.load(ctx);
    const rec: TopicRec = {
      id: Topic.nextId(ctx, list),
      kind: KINDS.indexOf(kind) >= 0 ? kind : KIND_NORMAL,
      name: name ? name.trim() : '',
      status: ST_RUNNING,
      createdAt: now,
      plannedMinutes: plannedMinutes > 0 ? plannedMinutes : 0,
      plannedStartAt: 0,
      plannedEndAt: plannedMinutes > 0 ? now + plannedMinutes * 60000 : 0,
      repeatMask: 0,
      endingNotifiedAt: 0,
      quietNotifiedAfter: 0,
      spans: [{ startAt: now - LOOK_BACK_MS, endAt: 0 }],
      marks: [],
      summary: '',
      sections: [],
      points: [],
      organized: '',
      verbatim: '',
      eventDay: '',
      eventId: '',
      provider: '',
      error: '',
      revision: 0,
      starred: false,
      digestCount: 0,
      lateTryAt: 0,
    };
    list.push(rec);
    Topic.save(ctx, list);
    log('topic_start', `${rec.id}:${rec.kind}:${rec.name.length}:${rec.plannedMinutes}`);
    return rec;
  }

  /**
   * 从过去的一段区间补一场专题（原版 TopicRulesRepository.createFromRange）。
   * 建完状态是 Summarizing，调用方接着跑 TopicDigest.run 出纪要。
   */
  static fromRange(ctx: common.Context, kind: string, name: string, startAt: number, endAt: number,
    starred: boolean, now: number = Date.now()): TopicRec | null {
    if (!(startAt < endAt) || endAt > now) {
      return null;
    }
    const list: TopicRec[] = Topic.load(ctx);
    const rec: TopicRec = {
      id: Topic.nextId(ctx, list),
      kind: KINDS.indexOf(kind) >= 0 ? kind : KIND_NORMAL,
      name: name ? name.trim() : '',
      status: ST_SUMMARIZING,
      createdAt: now,
      plannedMinutes: Math.round((endAt - startAt) / 60000),
      plannedStartAt: 0,
      plannedEndAt: 0,
      repeatMask: 0,
      endingNotifiedAt: 0,
      quietNotifiedAfter: 0,
      spans: [{ startAt: startAt, endAt: endAt }],
      marks: [],
      summary: '',
      sections: [],
      points: [],
      organized: '',
      verbatim: '',
      eventDay: '',
      eventId: '',
      provider: '',
      error: '',
      revision: 0,
      starred: starred,
      digestCount: 0,
      lateTryAt: 0,
      pickStart: startAt,
      pickEnd: endAt,
    };
    list.push(rec);
    Topic.save(ctx, list);
    log('topic_from_range', `${rec.id}:${startAt}:${endAt}:${starred ? 1 : 0}`);
    return rec;
  }

  /** 暂停：关掉当前时段，状态 Paused（暂停期间说的话不算进专题）。 */
  static pause(ctx: common.Context, id: number, now: number = Date.now()): boolean {
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null || t.status !== ST_RUNNING) {
      return false;
    }
    const span: TopicSpan | null = Topic.openSpan(t);
    if (span !== null) {
      span.endAt = now;
    }
    t.status = ST_PAUSED;
    Topic.update(ctx, t);
    log('topic_pause', `${id}:${now}`);
    return true;
  }

  /** 继续：新开一段（结束时间不顺延，是按计划/结束时刻算）。 */
  static resume(ctx: common.Context, id: number, now: number = Date.now()): boolean {
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null || t.status !== ST_PAUSED) {
      return false;
    }
    t.spans.push({ startAt: now, endAt: 0 });
    t.status = ST_RUNNING;
    Topic.update(ctx, t);
    log('topic_resume', `${id}:${now}`);
    return true;
  }

  /** 结束：关掉当前时段，转「整理中」，由 TopicDigest 接着出纪要。 */
  static finish(ctx: common.Context, id: number, now: number = Date.now()): TopicRec | null {
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null) {
      return null;
    }
    if (t.status !== ST_RUNNING && t.status !== ST_PAUSED && t.status !== ST_SCHEDULED) {
      return t;
    }
    const span: TopicSpan | null = Topic.openSpan(t);
    if (span !== null) {
      span.endAt = now;
    }
    t.status = ST_SUMMARIZING;
    Topic.update(ctx, t);
    log('topic_finish', `${id}:${now}:${t.spans.length}`);
    return t;
  }

  /** 取消：这段原话回到平常整理（专题本身留痕，状态 Cancelled）。 */
  static cancel(ctx: common.Context, id: number, now: number = Date.now()): boolean {
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null) {
      return false;
    }
    const span: TopicSpan | null = Topic.openSpan(t);
    if (span !== null) {
      span.endAt = now;
    }
    t.status = ST_CANCELLED;
    Topic.update(ctx, t);
    log('topic_cancel', id);
    return true;
  }

  static remove(ctx: common.Context, id: number): boolean {
    const list: TopicRec[] = Topic.load(ctx);
    for (let i = 0; i < list.length; i++) {
      if (list[i].id === id) {
        list.splice(i, 1);
        Topic.save(ctx, list);
        log('topic_delete', id);
        return true;
      }
    }
    return false;
  }

  /** 会中「★ 记一下」：记一刻（原版 topic_marks 只有时间点）。 */
  static mark(ctx: common.Context, id: number, at: number = Date.now()): boolean {
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null) {
      return false;
    }
    t.marks.push({ at: at });
    t.marks.sort((a: TopicMark, b: TopicMark): number => a.at - b.at);
    Topic.update(ctx, t);
    log('topic_mark', `${id}:${at}:${t.marks.length}`);
    return true;
  }

  static unmark(ctx: common.Context, id: number, at: number): boolean {
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null) {
      return false;
    }
    for (let i = 0; i < t.marks.length; i++) {
      if (t.marks[i].at === at) {
        t.marks.splice(i, 1);
        Topic.update(ctx, t);
        log('topic_unmark', `${id}:${at}`);
        return true;
      }
    }
    return false;
  }

  /** 还开着的那个时段（进行中才有）。 */
  static openSpan(t: TopicRec): TopicSpan | null {
    for (let i = t.spans.length - 1; i >= 0; i--) {
      if (!(t.spans[i].endAt > 0)) {
        return t.spans[i];
      }
    }
    return null;
  }

  /** 整场时间跨度：第一段开始到最晚一段结束（还开着的算到现在）。 */
  static spanFrom(t: TopicRec): number {
    return t.spans.length > 0 ? t.spans[0].startAt : t.createdAt;
  }

  static spanTo(t: TopicRec, now: number = Date.now()): number {
    // 有录制段时，结束时间不能从 createdAt 起算：补一场过去的专题是「先有过去的一段、
    // 现在才建」，createdAt 比整段都晚，从它起算会把结束时间撑成建场时刻。
    let to: number = t.spans.length > 0 ? t.spans[0].startAt : t.createdAt;
    for (let i = 0; i < t.spans.length; i++) {
      const s: TopicSpan = t.spans[i];
      const e: number = s.endAt > 0 ? s.endAt : now;
      if (e > to) {
        to = e;
      }
    }
    return to;
  }

  /** 实际录进来的总时长：各段相加（暂停那段不算，对齐「暂停期间不算进专题」）。 */
  static recordedMs(t: TopicRec, now: number = Date.now()): number {
    let sum: number = 0;
    for (let i = 0; i < t.spans.length; i++) {
      const s: TopicSpan = t.spans[i];
      const e: number = s.endAt > 0 ? s.endAt : now;
      if (e > s.startAt) {
        sum += e - s.startAt;
      }
    }
    return sum;
  }

  /** 某个时刻是否落在这场的时段里（左闭右开）。 */
  static covers(t: TopicRec, at: number): boolean {
    for (let i = 0; i < t.spans.length; i++) {
      const s: TopicSpan = t.spans[i];
      if (s.startAt <= at && (s.endAt <= 0 || at < s.endAt)) {
        return true;
      }
    }
    return false;
  }

  /** 原版 database.topics()::trainingAt：某个时刻是否落在“培训”专题里（培训期间自动不区分说话人）。 */
  static trainingAt(ctx: common.Context, at: number): boolean {
    const list: TopicRec[] = Topic.load(ctx);
    for (let i = 0; i < list.length; i++) {
      if (list[i].kind === KIND_TRAINING && Topic.covers(list[i], at)) {
        return true;
      }
    }
    return false;
  }

  /** 原版 TopicPolicy.activeAt：还在进行/暂停，且没超过 4 小时上限。 */
  static activeAt(t: TopicRec | null, at: number): boolean {
    if (t === null || (t.status !== ST_RUNNING && t.status !== ST_PAUSED)) {
      return false;
    }
    return at < Topic.spanFrom(t) + MAX_DURATION_MS;
  }

  /** 专题期间照常录音（对齐原版 overridesQuiet）。 */
  static overridesQuiet(t: TopicRec | null, at: number): boolean {
    if (t === null || !Topic.activeAt(t, at) || t.status !== ST_RUNNING) {
      return false;
    }
    const s: TopicSpan | null = Topic.openSpan(t);
    return s !== null && s.startAt <= at;
  }

  /** 「12 分」「1 小时 5 分」这种时长文案（原版 minutesText 的分支）。 */
  static minutesText(ms: number): string {
    // 不足 1 分钟按秒显示：一场只录了十几秒的专题不该写“0 分钟”。
    if (ms > 0 && ms < 60000) {
      return `${Math.max(1, Math.round(ms / 1000))} 秒`;
    }
    const m: number = Math.max(0, Math.floor(ms / 60000));
    if (m < 60) {
      return `${m} 分钟`;
    }
    const h: number = Math.floor(m / 60);
    const rest: number = m % 60;
    return rest === 0 ? `${h} 小时` : `${h} 小时 ${rest} 分`;
  }

  /** 清单/详情标题：名字优先，没有就用类型名。 */
  static titleOf(t: TopicRec): string {
    return t.name !== '' ? t.name : kindTitle(t.kind);
  }

  /** 这一场落在哪些天（跨午夜会多于一天）。 */
  static daysOf(t: TopicRec, now: number = Date.now()): string[] {
    const out: string[] = [];
    const from: number = Topic.spanFrom(t);
    const to: number = Topic.spanTo(t, now);
    let cur: number = new Date(from).setHours(0, 0, 0, 0);
    while (cur <= to && out.length < 8) {
      const d: string = dayOf(cur);
      if (out.indexOf(d) < 0) {
        out.push(d);
      }
      cur = cur + 86400000;
    }
    return out;
  }

  /** 可进行中的专题（首页条用）：Running/Paused。 */
  static live(ctx: common.Context, now: number = Date.now()): TopicRec | null {
    return Topic.current(ctx);
  }

  /**
   * 原版 OUTSIDE_TOPICS：一句原话只归一个专题，已经进专题的不再按平常整理重复出现；
   * 取消掉的专题不算（那段原话回到平常整理）。
   * 传入的 rows 原样返回一个新数组，调用方不用管顺序。
   */
  /**
   * 补整理重试间隔（原版 TopicEngine 里「已完成且指纹没变就跳过」的那层防抖）。
   * 失败也算一次尝试：10 分钟内不再试，避免模型挂了的时候每 8 秒烧一次请求。
   */
  static readonly LATE_RETRY_MS: number = 10 * 60000;

  /**
   * 认领一次补整理：状态转「整理中」并记下这次尝试的时刻。
   * 先落盘再跑模型——App 中途被杀也不会每次都从头重试同一场。
   */
  static lateClaim(ctx: common.Context, id: number, now: number = Date.now()): boolean {
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null) {
      return false;
    }
    // 卡在「整理中」的（补整理跑到一半 App 被杀）也允许重新认领，接着跑完
    if (t.status !== ST_DONE && t.status !== ST_SUMMARIZING) {
      return false;
    }
    t.status = ST_SUMMARIZING;
    t.lateTryAt = now;
    Topic.update(ctx, t);
    log('topic_late_claim', `${id}:${t.digestCount}`);
    return true;
  }

  static outside(ctx: common.Context, rows: TranscriptRow[]): TranscriptRow[] {
    const list: TopicRec[] = Topic.load(ctx);
    const spans: TopicRec[] = [];
    for (let i = 0; i < list.length; i++) {
      if (list[i].status !== ST_CANCELLED && list[i].spans.length > 0) {
        spans.push(list[i]);
      }
    }
    if (spans.length === 0) {
      return rows;
    }
    const out: TranscriptRow[] = [];
    for (let i = 0; i < rows.length; i++) {
      let inside: boolean = false;
      for (let k = 0; k < spans.length; k++) {
        if (Topic.covers(spans[k], rows[i].startMs)) {
          inside = true;
          break;
        }
      }
      if (!inside) {
        out.push(rows[i]);
      }
    }
    if (out.length !== rows.length) {
      log('topic_outside', `${rows.length}->${out.length}`);
    }
    return out;
  }

  /* ── 排期与重复（第 38 组，对齐原版 TopicPolicy.next/conflicts + tick） ───────── */

  /** 原版 TopicPolicy.CONFLICT，用户看到的必须是这一句。 */
  static readonly CONFLICT: string = '与已有专题时段重叠，请调整时间';

  /** 一个时刻是周几（ISO：1 周一 … 7 周日；JS 的 0 是周日，这里换过来）。 */
  static isoDay(ms: number): number {
    const d: number = new Date(ms).getDay();
    return d === 0 ? 7 : d;
  }

  /** 星期几集合 → 位掩码（原版 TopicPolicy.mask，位 = isoDay-1）。 */
  static maskOf(days: number[]): number {
    let m: number = 0;
    for (let i = 0; i < days.length; i++) {
      const d: number = days[i];
      if (d >= 1 && d <= 7) {
        m = m | (1 << (d - 1));
      }
    }
    return m;
  }

  /** 位掩码 → 星期几数组（升序）。 */
  static daysOfMask(mask: number): number[] {
    const out: number[] = [];
    for (let d = 1; d <= 7; d++) {
      if ((mask & (1 << (d - 1))) !== 0) {
        out.push(d);
      }
    }
    return out;
  }

  static weekName(day: number): string {
    if (day === 1) {
      return '周一';
    }
    if (day === 2) {
      return '周二';
    }
    if (day === 3) {
      return '周三';
    }
    if (day === 4) {
      return '周四';
    }
    if (day === 5) {
      return '周五';
    }
    if (day === 6) {
      return '周六';
    }
    return '周日';
  }

  /**
   * 原版 TopicPolicy.next：以 start 的「时刻」为模板，找既 > start 又 > after 的下一次；
   * 最多看 9 天（一周内必有一次，9 天是原版留的跨周余量）。0 = 没有。
   */
  static nextAt(start: number, mask: number, after: number): number {
    if (mask === 0) {
      return 0;
    }
    const base: Date = new Date(start);
    const h: number = base.getHours();
    const mi: number = base.getMinutes();
    const se: number = base.getSeconds();
    const ms: number = base.getMilliseconds();
    const cur: Date = new Date(Math.max(start, after));
    cur.setHours(0, 0, 0, 0);
    for (let i = 0; i < 9; i++) {
      const cand: Date = new Date(cur.getTime());
      cand.setHours(h, mi, se, ms);
      const at: number = cand.getTime();
      if ((mask & (1 << (Topic.isoDay(at) - 1))) !== 0 && at > start && at > after) {
        return at;
      }
      cur.setTime(cur.getTime() + 86400000);
    }
    return 0;
  }

  /** 原版 TopicPolicy.overlaps：左闭右开。 */
  static overlaps(a: number, b: number, c: number, d: number): boolean {
    return a < d && c < b;
  }

  /**
   * 一场专题在 around 附近的所有发生（[start, end] 列表）。
   * 不重复的只有一次；重复的按原版口径展开：以双方较晚的起点为锚，前后各覆盖一到两周。
   */
  static occurrences(t: TopicRec, around: number): number[][] {
    const out: number[][] = [];
    const from: number = Topic.spanFrom(t);
    const to: number = t.plannedEndAt > 0 ? t.plannedEndAt : Topic.spanTo(t, around);
    const dur: number = to - from;
    out.push([from, to]);
    if (t.status !== ST_SCHEDULED || t.repeatMask === 0 || dur <= 0) {
      return out;
    }
    const lower: number = around - dur - 8 * 86400000;
    const upper: number = Math.max(from, around) + dur + 15 * 86400000;
    let cur: number = Topic.nextAt(from, t.repeatMask, from);
    while (cur > 0 && cur < upper && out.length < 400) {
      if (cur + dur > lower) {
        out.push([cur, cur + dur]);
      }
      cur = Topic.nextAt(from, t.repeatMask, cur);
    }
    return out;
  }

  /** 在已读出的清单里判冲突（原版 conflicts）：除自己、已取消的之外，任一发生重叠即冲突。 */
  static conflictIn(list: TopicRec[], start: number, end: number, mask: number, exceptId: number,
    around: number): boolean {
    const mine: number[][] = [[start, end]];
    if (mask !== 0) {
      const dur: number = end - start;
      const upper: number = around + dur + 15 * 86400000;
      let cur: number = Topic.nextAt(start, mask, start);
      while (cur > 0 && cur < upper && mine.length < 400) {
        mine.push([cur, cur + dur]);
        cur = Topic.nextAt(start, mask, cur);
      }
    }
    for (let i = 0; i < list.length; i++) {
      const t: TopicRec = list[i];
      if (t.id === exceptId || t.status === ST_CANCELLED) {
        continue;
      }
      const theirs: number[][] = Topic.occurrences(t, Math.max(start, around));
      for (let a = 0; a < mine.length; a++) {
        for (let b = 0; b < theirs.length; b++) {
          if (Topic.overlaps(mine[a][0], mine[a][1], theirs[b][0], theirs[b][1])) {
            return true;
          }
        }
      }
    }
    return false;
  }

  static conflictsWith(ctx: common.Context, start: number, end: number, mask: number,
    exceptId: number, now: number = Date.now()): boolean {
    return Topic.conflictIn(Topic.load(ctx), start, end, mask, exceptId, now);
  }

  /**
   * 原版 schedule 里的 repeat(8) 校验：每个相邻两次的间隔不能短于时长，
   * 否则「每周一 09:00–10:00」没问题，但「每周一 09:00–下周一 08:00」这种会自己压自己。
   */
  static repeatSelfOverlap(start: number, end: number, mask: number): boolean {
    if (mask === 0) {
      return false;
    }
    const dur: number = end - start;
    let occ: number = start;
    for (let i = 0; i < 8; i++) {
      const next: number = Topic.nextAt(start, mask, occ);
      if (next <= 0) {
        return false;
      }
      if (dur > next - occ) {
        return true;
      }
      occ = next;
    }
    return false;
  }

  /** 预约一场：只落一条 Scheduled，不动录音（到点由 tick 自动开始）。 */
  static schedule(ctx: common.Context, kind: string, name: string, startAt: number, endAt: number,
    mask: number, now: number = Date.now()): TopicScheduleResult {
    if (!(startAt > now)) {
      return { ok: false, id: 0, error: '预约的开始时间要晚于现在' };
    }
    if (!(endAt > startAt)) {
      return { ok: false, id: 0, error: '结束时间要晚于开始' };
    }
    if (endAt - startAt > MAX_DURATION_MS) {
      return { ok: false, id: 0, error: '一次最长 4 小时' };
    }
    if (Topic.repeatSelfOverlap(startAt, endAt, mask) || Topic.conflictsWith(ctx, startAt, endAt, mask, 0, now)) {
      return { ok: false, id: 0, error: Topic.CONFLICT };
    }
    const list: TopicRec[] = Topic.load(ctx);
    const rec: TopicRec = {
      id: Topic.nextId(ctx, list),
      kind: KINDS.indexOf(kind) >= 0 ? kind : KIND_NORMAL,
      name: name ? name.trim() : '',
      status: ST_SCHEDULED,
      createdAt: now,
      plannedMinutes: Math.round((endAt - startAt) / 60000),
      plannedStartAt: startAt,
      plannedEndAt: endAt,
      repeatMask: mask,
      spans: [{ startAt: startAt, endAt: endAt }],
      marks: [],
      summary: '',
      sections: [],
      points: [],
      organized: '',
      verbatim: '',
      eventDay: '',
      eventId: '',
      provider: '',
      error: '',
      revision: 0,
      starred: false,
      digestCount: 0,
      lateTryAt: 0,
      endingNotifiedAt: 0,
      quietNotifiedAfter: 0,
    };
    list.push(rec);
    Topic.save(ctx, list);
    log('topic_schedule', `${rec.id}:${rec.kind}:${mask}:${startAt}:${endAt}`);
    return { ok: true, id: rec.id, error: '' };
  }

  /** 取消预约：只有还没到点的 Scheduled 能取消（到点后要在专题里结束/取消）。 */
  static cancelSchedule(ctx: common.Context, id: number): boolean {
    const t: TopicRec | null = Topic.byId(ctx, id);
    if (t === null || t.status !== ST_SCHEDULED) {
      return false;
    }
    t.status = ST_CANCELLED;
    Topic.update(ctx, t);
    log('topic_schedule_cancel', id);
    return true;
  }

  /** 还没到点的预约，按开始时间升序。 */
  static scheduled(ctx: common.Context): TopicRec[] {
    const list: TopicRec[] = Topic.load(ctx);
    const out: TopicRec[] = [];
    for (let i = 0; i < list.length; i++) {
      if (list[i].status === ST_SCHEDULED && list[i].plannedStartAt > 0) {
        out.push(list[i]);
      }
    }
    out.sort((a: TopicRec, b: TopicRec): number => a.plannedStartAt - b.plannedStartAt);
    return out;
  }

  /** deadline：预约/定过分钟数都按它算，都没有就是「开始 + 4 小时」（原版同）。 */
  static deadline(t: TopicRec): number {
    if (t.plannedEndAt > 0) {
      return t.plannedEndAt;
    }
    if (t.plannedMinutes > 0) {
      return Topic.spanFrom(t) + t.plannedMinutes * 60000;
    }
    return Topic.spanFrom(t) + MAX_DURATION_MS;
  }

  /**
   * 分钟巡检（原版 TopicRulesRepository.tick），闹钟/启动恢复/定时器共用：
   * ① 预约到点 → 转进行中（已经过完就记已结束）；
   * ② 重复的到点后滚动排下一次；
   * ③ 到 deadline → 收起这一段转「整理中」，由调用方出纪要；
   * ④ deadline 前 5 分钟 → 提醒一次；
   * ⑤ 进行中连续 15 分钟没有新原话 → 提醒一次（新的说话会重置）。
   * 全部改动一次 load 一次 save，失败就整轮不落盘，不留半截状态。
   */
  static tick(ctx: common.Context, now: number = Date.now(), lastVoiceAt: number = 0): TopicTick {
    const out: TopicTick = { started: [], ended: [], ending: [], quiet: [] };
    const list: TopicRec[] = Topic.load(ctx);
    const add: TopicRec[] = [];
    let dirty: boolean = false;
    let seq: number = Topic.seqOf(ctx);
    for (let i = 0; i < list.length; i++) {
      if (list[i].id > seq) {
        seq = list[i].id;
      }
    }
    for (let i = 0; i < list.length; i++) {
      const t: TopicRec = list[i];
      if (t.status === ST_SCHEDULED) {
        if (!(t.plannedStartAt > 0) || t.plannedStartAt > now) {
          continue;
        }
        const start: number = t.plannedStartAt;
        const end: number = t.plannedEndAt > 0 ? t.plannedEndAt : start + MAX_DURATION_MS;
        // 原版在这里换掉占位时段：真开起来以后，只覆盖真正过去的那一段。
        t.spans = [{ startAt: start, endAt: end <= now ? end : 0 }];
        t.status = end <= now ? ST_ENDED : ST_RUNNING;
        t.revision = t.revision + 1;
        if (end <= now) {
          out.ended.push(t.id);
        } else {
          out.started.push(t.id);
        }
        dirty = true;
        log('topic_tick_start', `${t.id}:${t.status}:${start}`);
        // 重复：开完这一场就把下一次排上（原版同样在这里 insertSchedule）。
        if (t.repeatMask !== 0) {
          const next: number = Topic.nextAt(start, t.repeatMask, Math.max(now, start));
          const dur: number = end - start;
          if (next > 0 && !Topic.conflictIn(list, next, next + dur, t.repeatMask, t.id, now)) {
            seq += 1;
            const again: TopicRec = {
              id: seq,
              kind: t.kind,
              name: t.name,
              status: ST_SCHEDULED,
              createdAt: now,
              plannedMinutes: t.plannedMinutes,
              plannedStartAt: next,
              plannedEndAt: next + dur,
              repeatMask: t.repeatMask,
              spans: [{ startAt: next, endAt: next + dur }],
              marks: [],
              summary: '',
              sections: [],
              points: [],
              organized: '',
              verbatim: '',
              eventDay: '',
              eventId: '',
              provider: '',
              error: '',
              revision: 0,
              starred: false,
      digestCount: 0,
      lateTryAt: 0,
              endingNotifiedAt: 0,
              quietNotifiedAfter: 0,
            };
            add.push(again);
            log('topic_tick_next', `${t.id}->${again.id}:${next}`);
          }
        }
        continue;
      }
      if (t.status !== ST_RUNNING && t.status !== ST_PAUSED) {
        continue;
      }
      const deadline: number = Topic.deadline(t);
      if (now >= deadline) {
        const span: TopicSpan | null = Topic.openSpan(t);
        if (span !== null) {
          span.endAt = deadline;
        }
        t.status = ST_SUMMARIZING;
        t.revision = t.revision + 1;
        out.ended.push(t.id);
        dirty = true;
        log('topic_tick_due', `${t.id}:${deadline}`);
        continue;
      }
      if (t.plannedEndAt > 0 && now >= deadline - 5 * 60000 && t.endingNotifiedAt !== deadline) {
        t.endingNotifiedAt = deadline;
        out.ending.push(t.id);
        dirty = true;
        log('topic_tick_ending', `${t.id}:${deadline}`);
      }
      if (t.status === ST_RUNNING) {
        const span: TopicSpan | null = Topic.openSpan(t);
        if (span !== null) {
          let last: number = Math.max(span.startAt, t.createdAt);
          if (lastVoiceAt > last && lastVoiceAt <= now) {
            last = lastVoiceAt;
          }
          if (now - last >= QUIET_MS && (t.quietNotifiedAfter === 0 || t.quietNotifiedAfter < last)) {
            t.quietNotifiedAfter = last;
            out.quiet.push(t.id);
            dirty = true;
            log('topic_tick_quiet', `${t.id}:${last}`);
          }
        }
      }
    }
    for (let i = 0; i < add.length; i++) {
      list.push(add[i]);
    }
    if (dirty) {
      Topic.save(ctx, list);
    }
    return out;
  }
}
