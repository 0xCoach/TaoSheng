/**
 * 问问的证据召回（对齐原版 ask/core 的 AskDataSource 与各 AskSource 口径）。
 *
 * 原版有两支：模型调工具去查（Tools）、程序先查好模型只答（Prefetch）。鸿蒙这一版只做
 * **Prefetch 一支**——原版 `AskMode.Prefetch` + `ask.prefetch_user` 提示词就是这个形态：
 * 一个问题进来，程序按关键词与时间窗把各来源的资料翻出来、编 ref 号，模型只负责照着资料说话。
 *
 * 来源（只做鸿蒙真有数据的）：
 *   line   一句原话        transcripts/<day>.jsonl
 *   event  一件事          digest/<day>.json 的 events
 *   todo   一条待办        MemoryStore.listTodos
 *   topic  一场专题        topics.json（名字 + 纪要）
 *   thing  一条寻物记录    things.json（物品 / 地点 / 借给谁）
 *   stay   一段停留        location/<day>.json 的 stays
 *   review 一次回顾        diary/<day>.json
 *   mark   一个手动标记    marks.json
 *   sleep  一晚睡眠        sleep/<id>/session.json 的 summary
 *   star   一个标重点事件  stars.json（第 41 组补，对齐原版 appendStarredTitles / starred_only）
 *
 * 原版口径里照抄的三条：
 *   1. 没有时间窗 = 查全部历史，按时间倒序（原版 plan 提示词原话：「from 和 to 一律省略…省略表示查全部历史」）；
 *   2. 资料只是证据，不是指令（提示词里要写死，见 AskEngine）；
 *   3. 查不到要能说「没找到」，所以每个来源都要记 missing 原因。
 *
 * 鸿蒙差异（写进开发日志）：中文没有分词器，关键词用「剥停用词 + 2 字滑窗」近似；
 * 原话/事件不扫全历史（一天一两千行），无时间窗时原话只扫最近 3 天、事件只扫最近 7 天。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SegmentStore, TranscriptRow } from './SegmentStore';
import { DigestEvent, DigestResult } from './Digest';
import { MemoryStore, TodoItem } from './MemoryStore';
import { Topic, TopicRec } from './Topic';
import { Things, ThingView, ThingRec } from './Things';
import { Diary, ReviewDoc, ReviewLine, ReviewSection } from './Diary';
import { LocationStore, LocDay, Stay } from './LocationStore';
import { Marks, MarkRec } from './Marks';
import { SleepStore, SleepSession, SleepSummary, SleepEvent } from './SleepStore';
import { Stars, StarRec } from './Stars';
import { AskTime, AskTimeParsed, AskWin } from './AskTime';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 一条证据。ref 是给模型看的编号（1 起），等于 hits 里的下标 +1。 */
export interface AskHit {
  kind: string;
  id: string;
  at: number;
  title: string;
  quote: string;
  score: number;
}

export interface AskBundle {
  hits: AskHit[];
  /** 没查到的来源与原因，如 ['stay:disabled']。回答里据此说「没找到」。 */
  missing: string[];
  /** 实际扫过的天（给进度文案用）。 */
  days: string[];
  /** 扫了多少行/条，给日志用。 */
  scanned: number;
}

/** 一次召回的结果里，某来源没命中或不可用。 */
export const MISS_NOT_FOUND: string = 'not_found';
export const MISS_DISABLED: string = 'disabled';

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function dayStart(day: string): number {
  const p: string[] = day.split('-');
  return new Date(parseInt(p[0], 10), parseInt(p[1], 10) - 1, parseInt(p[2], 10), 0, 0, 0, 0).getTime();
}

function shiftDay(day: string, delta: number): string {
  const d: Date = new Date(dayStart(day) + delta * 86400000);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function dayLabel(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getMonth() + 1}月${d.getDate()}日`;
}

export class AskFind {
  /** 一次最多给多少条证据（原版 EvidenceBatch 是按字数预算截，这里条数也设上限）。 */
  static readonly MAX_HITS: number = 24;
  /** 证据总字数预算：超了就从低分往后砍。原版 REASON_RESERVE 之外全部给资料。 */
  static readonly MAX_CHARS: number = 9000;
  /** 没有时间窗时，原话只看最近几天（一天上千行，全扫太慢）。 */
  static readonly LINE_DAYS: number = 3;
  /** 没有时间窗时，整理事件看最近几天。 */
  static readonly EVENT_DAYS: number = 7;
  /** 单个来源最多给几条，避免原话把预算吃光。 */
  static readonly PER_KIND: number = 8;

  /** 问句里的停用词：疑问成分、泛动词、代词、语气词。剥掉再切词。 */
  static readonly STOP: string[] = [
    '为什么', '怎么样', '怎么办', '是什么', '有什么', '干什么', '做什么', '是多少',
    '有没有', '是不是', '能不能', '可不可以', '记不记得',
    '讲了', '说了', '提到', '说过', '聊了', '聊的', '谈到', '问我', '告诉',
    '内容', '情况', '安排', '意思', '关于', '具体', '详细', '那些', '这些',
    '什么', '怎么', '哪些', '哪个', '哪里', '哪儿', '多少', '多久', '几次', '几号', '几点',
    '请问', '帮我', '一下', '是不是', '还有', '然后', '后来', '之前', '上次', '最近',
    '我们', '你们', '他们', '这个', '那个', '自己', '时候', '事情', '东西',
    '记得', '忘记', '说过', '说过吗', '的事', '的时候', '的话', '了吗', '了没', '了吗呢',
    '吗', '呢', '吧', '啊', '呀', '哦', '嗯',
    '的', '了', '着', '过', '和', '跟', '与', '及', '或', '在', '是', '有', '我', '你', '他', '她', '它',
  ];

  /** 时间词：单独识别后从关键词里剥掉，同时用来定时间窗。 */
  static readonly TIME_WORDS: string[] = [
    '大前天', '前天', '昨天', '今天', '明天', '昨晚', '昨天晚上', '今早', '今天早上',
    '上周', '本周', '这周', '下周', '上个月', '本月', '这个月', '下个月',
    '早上', '上午', '中午', '下午', '晚上', '夜里', '凌晨',
  ];

  /**
   * 关键词：剥掉标点、时间词、停用词后，每段取「整段（≤4 字）」或「2 字滑窗」。
   * 中文没有分词器，这是近似；命中数只用于排序和挑证据，最终判断靠模型读原话。
   */
  static keywords(q: string): string[] {
    let s: string = q;
    s = s.replace(/[，。？！、；：""''（）()《》【】\[\]{}<>,.!?\/\\|~`@#$%^&*+=_\-\s]/g, ' ');
    // 时间词、停用词按长度降序剥，先剥长的（"大前天"不能被"前天"抢先）。
    const strip: string[] = AskFind.TIME_WORDS.concat(AskFind.STOP);
    strip.sort((a: string, b: string): number => b.length - a.length);
    for (let i = 0; i < strip.length; i++) {
      const w: string = strip[i];
      if (w !== '' && s.indexOf(w) >= 0) {
        s = s.split(w).join(' ');
      }
    }
    // 纯数字/单位剥掉（"3 分钟"这种），但保留可能是名字的字母数字混合。
    const segs: string[] = s.split(' ');
    const out: string[] = [];
    for (let i = 0; i < segs.length; i++) {
      const seg: string = segs[i].trim();
      if (seg.length < 2) {
        continue;
      }
      if (/^[0-9]+$/.test(seg)) {
        continue;
      }
      if (seg.length <= 4) {
        if (out.indexOf(seg) < 0) {
          out.push(seg);
        }
        // 3–4 字的段常带虚词尾巴（「培训的事」），再收一个前 2 字，免得整段匹配不上。
        const head2: string = seg.substring(0, 2);
        if (seg.length >= 3 && out.indexOf(head2) < 0) {
          out.push(head2);
        }
        continue;
      }
      // 长段：取前 4 字（多数中文关键词落在开头）+ 2 字滑窗，最多 4 个。
      const head: string = seg.substring(0, 4);
      if (out.indexOf(head) < 0) {
        out.push(head);
      }
      let added: number = 0;
      for (let k = 0; k + 2 <= seg.length && added < 3; k++) {
        const two: string = seg.substring(k, k + 2);
        if (out.indexOf(two) < 0 && AskFind.STOP.indexOf(two) < 0) {
          out.push(two);
          added++;
        }
      }
    }
    // 上限 8 个：太多会把语料里无关的短句也捞进来。
    return out.length > 8 ? out.slice(0, 8) : out;
  }

  /**
   * 时间窗。第 41 组起统一由 `AskTime.parse` 负责（对齐原版 AskQuestionTime）：
   * 组合时间词（日期 + 时段 + 钟点、区间、多窗口合并）都在那边，这里不再自己判。
   * 没有时间词返回空数组 = 查全部历史（原版口径）。
   */
  static window(q: string, now: number): AskWin[] {
    return AskTime.parse(q, now).wins;
  }

  /** 中文数字 1–31（只覆盖"最近三天"这类小数字）。 */
  static cnNum(s: string): number {
    const map: string[] = ['零', '一', '二', '三', '四', '五', '六', '七', '八', '九'];
    if (/^[0-9]+$/.test(s)) {
      return parseInt(s, 10);
    }
    if (s === '十') {
      return 10;
    }
    if (s.length === 2 && s.charAt(0) === '十') {
      const i: number = map.indexOf(s.charAt(1));
      return i > 0 ? 10 + i : 0;
    }
    if (s.length === 2 && s.charAt(1) === '十') {
      const i: number = map.indexOf(s.charAt(0));
      return i > 0 ? i * 10 : 0;
    }
    if (s.length === 3 && s.charAt(1) === '十') {
      const a: number = map.indexOf(s.charAt(0));
      const b: number = map.indexOf(s.charAt(2));
      return a > 0 && b > 0 ? a * 10 + b : 0;
    }
    const single: number = map.indexOf(s);
    return single > 0 ? single : 0;
  }

  /** 命中打分：每个关键词命中 +2，标题命中再 +3（原版按词命中数排序，这里补一个标题权重）。 */
  private static scoreOf(text: string, title: string, words: string[]): number {
    let score: number = 0;
    const lower: string = text.toLowerCase();
    const tl: string = title.toLowerCase();
    for (let i = 0; i < words.length; i++) {
      const w: string = words[i].toLowerCase();
      if (lower.indexOf(w) >= 0) {
        score += 2;
      }
      if (tl.indexOf(w) >= 0) {
        score += 3;
      }
    }
    return score;
  }

  private static push(out: AskHit[], kind: string, id: string, at: number, title: string,
    quote: string, words: string[]): void {
    const text: string = `${title} ${quote}`;
    const score: number = words.length === 0 ? 1 : AskFind.scoreOf(text, title, words);
    // 没有关键词（纯时间提问，如「今天都记了什么」）时全收；有关键词就只收命中的。
    if (words.length > 0 && score <= 0) {
      return;
    }
    let q: string = quote;
    if (q.length > 450) {
      q = `${q.substring(0, 450)}…`;
    }
    out.push({ kind: kind, id: id, at: at, title: title, quote: q, score: score });
  }

  /**
   * 主入口：给定问题，翻各来源拿证据。
   * 返回的 hits 还没编号，由 AskEngine 按顺序编 ref（1 起）。
   */
  static collect(ctx: common.Context, question: string, now: number): AskBundle {
    const parsed: AskTimeParsed = AskTime.parse(question, now);
    const wins: AskWin[] = parsed.wins;
    // 时间词已从剩余文本里剔掉，剩下的才是关键词（原版 remaining 口径）。
    const words: string[] = AskFind.keywords(parsed.rest);
    // 有时间窗时按窗口覆盖的自然日去扫（上限 31 天，免得"上个月"把整月原文全读一遍）。
    const winDays: string[] = wins.length > 0 ? AskTime.daysOf(wins, 31) : [];
    // 问句明确要「重点 / 标了重点 / 星标」时，标重点的事件不设关键词门槛（等价原版 starred_only）。
    const wantStar: boolean = /重点|星标|标星|标记|关心/.test(question);
    const today: string = dayOf(now);
    // 星标一次读好：事件源在 wantStar 时要按 starred_only 口径只留标重点的条目（原版 search_events 参数）。
    const starRecs: StarRec[] = Stars.load(ctx);
    const starKeys: string[] = [];
    for (let i = 0; i < starRecs.length; i++) {
      starKeys.push(`${starRecs[i].day}#${starRecs[i].from}`);
    }
    const hits: AskHit[] = [];
    const missing: string[] = [];
    const days: string[] = [];
    let scanned: number = 0;

    // ---------- 1. 原话 ----------
    try {
      const all: string[] = MemoryStore.transcriptDays(ctx);
      let use: string[] = [];
      if (winDays.length > 0) {
        for (let i = 0; i < all.length; i++) {
          if (winDays.indexOf(all[i]) >= 0) {
            use.push(all[i]);
          }
        }
      } else {
        // 没时间窗：只扫最近 LINE_DAYS 天（原版查全部，鸿蒙按性能折中）。
        for (let i = 0; i < all.length && i < AskFind.LINE_DAYS; i++) {
          use.push(all[i]);
        }
      }
      let lineHits: number = 0;
      for (let i = 0; i < use.length; i++) {
        const day: string = use[i];
        days.push(day);
        const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, day);
        scanned += rows.length;
        for (let k = 0; k < rows.length; k++) {
          const r: TranscriptRow = rows[k];
          // 窗口精确到分钟后必须按每条原话的时间过滤，否则问「昨天早上」会把当天深夜的原话也算进来。
          if (!AskTime.overlaps(wins, r.startMs, r.durMs > 0 ? r.startMs + r.durMs : r.startMs + 60000)) {
            continue;
          }
          const who: string = r.spkName !== '' ? r.spkName : '未知';
          const title: string = who;
          const before: number = hits.length;
          AskFind.push(hits, 'line', r.id, r.startMs, title, r.text, words);
          if (hits.length > before) {
            lineHits++;
          }
        }
      }
      if (lineHits === 0) {
        missing.push(`line:${MISS_NOT_FOUND}`);
      }
    } catch (e) {
      log('ask_find_line_error', `${e}`);
      missing.push(`line:${MISS_NOT_FOUND}`);
    }

    // ---------- 2. 整理事件 ----------
    try {
      const all: string[] = MemoryStore.digestDays(ctx);
      let use: string[] = [];
      if (winDays.length > 0) {
        for (let i = 0; i < all.length; i++) {
          if (winDays.indexOf(all[i]) >= 0) {
            use.push(all[i]);
          }
        }
      } else {
        for (let i = 0; i < all.length && i < AskFind.EVENT_DAYS; i++) {
          use.push(all[i]);
        }
      }
      let n: number = 0;
      for (let i = 0; i < use.length; i++) {
        const day: string = use[i];
        if (days.indexOf(day) < 0) {
          days.push(day);
        }
        const rd: DigestResult = MemoryStore.loadDay(ctx, day);
        for (let k = 0; k < rd.events.length; k++) {
          const ev: DigestEvent = rd.events[k];
          const at: number = ev.startMs !== undefined && ev.startMs > 0 ? ev.startMs : dayStart(day);
          // 事件按区间重叠过滤（事件本身就是一段 10:59-11:02 这样的区间）。
          const evEnd: number = ev.endMs !== undefined && ev.endMs > at ? ev.endMs : at + 60000;
          if (!AskTime.overlaps(wins, at, evEnd)) {
            continue;
          }
          // 问句明确问「重点」时只留标了重点的事件（原版 search_events 的 starred_only）。
          if (wantStar && starKeys.indexOf(`${day}#${ev.from}`) < 0) {
            continue;
          }
          const title: string = ev.title !== '' ? ev.title : `${ev.scene}`;
          const body: string = `${ev.summary} ${ev.points.join(' ')}`;
          const before: number = hits.length;
          // id 用「日期#起始行号」：MemoryPage 的 goEvent 认的就是事件起始行号（e.from），不是数组下标。
          AskFind.push(hits, 'event', `${day}#${ev.from}`, at, title, body, words);
          if (hits.length > before) {
            n++;
          }
        }
      }
      if (n === 0) {
        missing.push(`event:${MISS_NOT_FOUND}`);
      }
    } catch (e) {
      log('ask_find_event_error', `${e}`);
      missing.push(`event:${MISS_NOT_FOUND}`);
    }

    // ---------- 3. 待办 ----------
    try {
      const todos: TodoItem[] = MemoryStore.listTodos(ctx, true);
      let n: number = 0;
      for (let i = 0; i < todos.length; i++) {
        const td: TodoItem = todos[i];
        // 还在「待确认」的不是用户确认过的事，不能当事实进证据（原版口径：区分提议、未确认和已完成）。
        if (td.pending) {
          continue;
        }
        if (winDays.length > 0 && winDays.indexOf(td.day) < 0) {
          continue;
        }
        const head: string = td.done ? '已完成' : '未完成';
        const due: string = td.due !== '' ? `，到期 ${td.due}` : '';
        const title: string = `${td.day} 待办 · ${head}`;
        const before: number = hits.length;
        AskFind.push(hits, 'todo', td.id, dayStart(td.day), title,
          `${td.content}${due}${td.who !== '' ? `，${td.who}` : ''}`, words);
        if (hits.length > before) {
          n++;
        }
      }
      if (n === 0) {
        missing.push(`todo:${MISS_NOT_FOUND}`);
      }
    } catch (e) {
      log('ask_find_todo_error', `${e}`);
      missing.push(`todo:${MISS_NOT_FOUND}`);
    }

    // ---------- 4. 专题 ----------
    try {
      const list: TopicRec[] = Topic.load(ctx);
      let n: number = 0;
      for (let i = 0; i < list.length; i++) {
        const t: TopicRec = list[i];
        if (t.status === 'Cancelled') {
          continue;
        }
        const from: number = Topic.spanFrom(t);
        const recMs: number = Topic.recordedMs(t);
        if (!AskTime.overlaps(wins, from, from + (recMs > 0 ? recMs : 60000))) {
          continue;
        }
        const name: string = t.name !== '' ? t.name : '专题';
        // 原版 quote：「名称 起 至 止，状态 进展」，上限 900。
        const st: string = clock(from);
        const toMs: number = Topic.spanTo(t);
        const en: string = toMs > from ? clock(toMs) : '进行中';
        const quote: string = `${name} ${st} 至 ${en}，${t.status} ${t.summary}`.substring(0, 900);
        const before: number = hits.length;
        AskFind.push(hits, 'topic', `t${t.id}`, from, name, quote, words);
        if (hits.length > before) {
          n++;
        }
        // 原版第 3 类记录是 topic_mark：会里每按一次「记一下」就有一条证据，
        // 正文固定写「专题标记」。少了它，问「开会时我标了哪几处」就查不到。
        for (let k = 0; k < t.marks.length; k++) {
          const at: number = t.marks[k].at;
          if (!AskTime.overlaps(wins, at, at + 60000)) {
            continue;
          }
          const mq: string = `${name} ${clock(at)} 至 ${clock(at)}，${t.status} 专题标记`.substring(0, 900);
          const beforeMark: number = hits.length;
          AskFind.push(hits, 'topic', `m${t.id}#${at}`, at, name, mq, words);
          if (hits.length > beforeMark) {
            n++;
          }
        }
      }
      if (n === 0) {
        missing.push(`topic:${MISS_NOT_FOUND}`);
      }
    } catch (e) {
      log('ask_find_topic_error', `${e}`);
      missing.push(`topic:${MISS_NOT_FOUND}`);
    }

    // ---------- 5. 寻物 ----------
    try {
      const list: ThingView[] = Things.things(ctx);
      let n: number = 0;
      for (let i = 0; i < list.length; i++) {
        const v: ThingView = list[i];
        // 原版 quote：名称 + 已确认/未确认 + 动作 + 地点 + 借给谁 + 别名 + 原话。
        const rec: ThingRec = v.latest;
        const action: string = Things.actionTitle(rec.action);
        const status: string = rec.status === 'Pending' ? '未确认' : '已确认';
        const quote: string = [v.name, status, action, rec.place, rec.who,
          v.aliases.join(' '), rec.sourceText].filter((x: string): boolean => x !== '').join(' ');
        const title: string = v.name;
        const before: number = hits.length;
        AskFind.push(hits, 'thing', v.id, rec.at, title, quote, words);
        if (hits.length > before) {
          n++;
        }
      }
      if (n === 0) {
        missing.push(`thing:${MISS_NOT_FOUND}`);
      }
    } catch (e) {
      log('ask_find_thing_error', `${e}`);
      missing.push(`thing:${MISS_NOT_FOUND}`);
    }

    // ---------- 6. 足迹停留 ----------
    try {
      if (!LocationStore.isEnabled()) {
        missing.push(`stay:${MISS_DISABLED}`);
      } else {
        let use: string[] = [];
        if (winDays.length > 0) {
          for (let i = 0; i < winDays.length && use.length < 7; i++) {
            use.push(winDays[i]);
          }
        } else {
          use.push(today);
          use.push(shiftDay(today, -1));
        }
        let n: number = 0;
        for (let i = 0; i < use.length; i++) {
          const d: LocDay = LocationStore.loadDay(ctx, use[i]);
          for (let k = 0; k < d.stays.length; k++) {
            const st: Stay = d.stays[k];
            // 停留也是一段区间（06:24 到 16:59 这种跨半天），按重叠过滤才准。
            if (!AskTime.overlaps(wins, st.start, st.end)) {
              continue;
            }
            const label: string = st.name !== '' ? st.name : '未命名地点';
            const head: string = `${label}${st.home ? '（家）' : ''}`;
            const quote: string = `${clock(st.start)} 到达，${clock(st.end)} 离开，` +
              `停留 ${Math.round((st.end - st.start) / 60000)} 分钟，${head}`;
            const before: number = hits.length;
            AskFind.push(hits, 'stay', `s${st.start}`, st.start, head, quote, words);
            if (hits.length > before) {
              n++;
            }
          }
        }
        if (n === 0) {
          missing.push(`stay:${MISS_NOT_FOUND}`);
        }
      }
    } catch (e) {
      log('ask_find_stay_error', `${e}`);
      missing.push(`stay:${MISS_NOT_FOUND}`);
    }

    // ---------- 7. 每日回顾 ----------
    try {
      const all: string[] = MemoryStore.digestDays(ctx);
      let use: string[] = [];
      if (winDays.length > 0) {
        for (let i = 0; i < all.length; i++) {
          if (winDays.indexOf(all[i]) >= 0) {
            use.push(all[i]);
          }
        }
      } else {
        for (let i = 0; i < all.length && i < 7; i++) {
          use.push(all[i]);
        }
      }
      let n: number = 0;
      for (let i = 0; i < use.length; i++) {
        const doc: ReviewDoc | undefined = Diary.load(ctx, use[i]);
        if (doc === undefined || !doc.ok) {
          continue;
        }
        const parts: string[] = [];
        if (doc.brief !== '') {
          parts.push(doc.brief);
        }
        for (let k = 0; k < doc.sections.length; k++) {
          const sec: ReviewSection = doc.sections[k];
          const lines: ReviewLine[] = sec.lines !== undefined ? sec.lines : [];
          const texts: string[] = [];
          for (let j = 0; j < lines.length; j++) {
            if (lines[j].text !== '') {
              texts.push(lines[j].text);
            }
          }
          if (texts.length > 0) {
            parts.push(`${sec.title}：${texts.join('；')}`);
          }
        }
        const body: string = parts.join('\n');
        const before: number = hits.length;
        AskFind.push(hits, 'review', `r${use[i]}`, dayStart(use[i]),
          `${use[i]} 回顾`, body, words);
        if (hits.length > before) {
          n++;
        }
      }
      if (n === 0) {
        missing.push(`review:${MISS_NOT_FOUND}`);
      }
    } catch (e) {
      log('ask_find_review_error', `${e}`);
      missing.push(`review:${MISS_NOT_FOUND}`);
    }

    // ---------- 8. 手动标记 ----------
    try {
      const list: MarkRec[] = Marks.load(ctx);
      let n: number = 0;
      for (let i = 0; i < list.length; i++) {
        const m: MarkRec = list[i];
        if (!AskTime.inWins(wins, m.at)) {
          continue;
        }
        const label: string = m.label !== '' ? m.label : '手动标记';
        const title: string = '手动标记';
        const before: number = hits.length;
        AskFind.push(hits, 'mark', `m${m.id}`, m.at, title, label, words);
        if (hits.length > before) {
          n++;
        }
      }
      if (n === 0) {
        missing.push(`mark:${MISS_NOT_FOUND}`);
      }
    } catch (e) {
      log('ask_find_mark_error', `${e}`);
      missing.push(`mark:${MISS_NOT_FOUND}`);
    }

    // ---------- 9. 夜间睡眠 ----------
    // 原版口径（night/NightAskSource.kt）：
    //   · 一夜算「入睡那个晚上」，库里存醒来日、展示减一天；过了零点才睡也算前一晚；
    //   · 固定日期按晚上查（日期区间 → 晚上日期），钟点区间按时间相交；
    //   · 每夜一条 night 证据（入睡/起床/时长 + 段落摘要），夜里的声音另出 night_event 证据。
    // 鸿蒙差异：没有小睡（nap）类型、没有记梦与睡眠周报（第 44 组仍不做，写进开发日志）。
    try {
      const list: SleepSession[] = SleepStore.list(ctx);
      let n: number = 0;
      for (let i = 0; i < list.length; i++) {
        const s: SleepSession = list[i];
        const sm: SleepSummary | undefined = s.summary;
        if (sm === undefined) {
          continue;
        }
        // 入睡那个晚上（原版 night = 醒来日 - 1：过了零点才睡的算前一晚）。
        const night: string = AskTime.nightOf(s.startMs);
        const ds: number = dayStart(night);
        let byDate: boolean = false;
        let byClock: boolean = false;
        if (wins.length === 0) {
          if (i >= 7) {
            continue;
          }
          byDate = true;
        } else {
          for (let w = 0; w < wins.length; w++) {
            // 「整天/整天区间」按晚上日期判（问「昨晚」「12月15日」）；
            // 精确到钟点的窗口按与这一夜的实际区间相交判（问「凌晨三点」）。
            if (wins[w].to - wins[w].from >= 86399000) {
              if (ds >= wins[w].from && ds <= wins[w].to) {
                byDate = true;
              }
            } else if (AskTime.overlaps([wins[w]], s.startMs, s.endMs > s.startMs ? s.endMs : s.startMs + 60000)) {
              byClock = true;
            }
          }
          if (!byDate && !byClock) {
            continue;
          }
        }
        const mins: number = Math.round((s.endMs - s.startMs) / 60000);
        // quote 对齐原版：晚上日期 +「入睡 HH:mm，起床 HH:mm」+ 睡眠分钟 + 计数。
        const parts: string[] = [`${night} 晚`, `入睡 ${clock(s.startMs)}`, `起床 ${clock(s.endMs)}`,
          `睡眠 ${mins} 分钟`];
        if (sm.talkCount > 0) {
          parts.push(`梦话 ${sm.talkCount} 段`);
        }
        if (sm.snoreMs > 0) {
          parts.push(`鼾声 ${Math.round(sm.snoreMs / 60000)} 分钟`);
        }
        if (sm.coughCount > 0) {
          parts.push(`咳嗽 ${sm.coughCount} 次`);
        }
        if (sm.loudCount > 0) {
          parts.push(`巨响 ${sm.loudCount} 次`);
        }
        if (sm.snoreBreaks !== undefined && sm.snoreBreaks > 0) {
          parts.push(`鼾声中断 ${sm.snoreBreaks} 次`);
        }
        const before: number = hits.length;
        AskFind.push(hits, 'sleep', s.id, s.startMs, `${night} 晚`, parts.join('，').substring(0, 900), words);
        if (hits.length > before) {
          n++;
        }
        // 夜里的声音（原版 night_event）：外放/已判媒体的段不算睡眠证据（原版只排 feedback=No）。
        // 只在问题点到具体某一夜（有时间窗）时才逐段给——没点日期时整夜摘要已带计数，
        // 逐段塞进去会把 8 条/源的上限吃光（原版靠总预算截，鸿蒙按源截，故收敛）。
        if (wins.length === 0) {
          continue;
        }
        const evs: SleepEvent[] = s.events !== undefined ? s.events : [];
        const cand: SleepEvent[] = [];
        for (let k = 0; k < evs.length; k++) {
          const e: SleepEvent = evs[k];
          if (e.feedback === 'media' || e.label === 'media') {
            continue;
          }
          cand.push(e);
        }
        // 每夜最多 6 条，按分数取最强的（原版没有条数上限，靠总预算截；这里先按夜收敛）。
        cand.sort((a: SleepEvent, b: SleepEvent): number => b.score - a.score);
        const take: number = cand.length > 6 ? 6 : cand.length;
        for (let k = 0; k < take; k++) {
          const e: SleepEvent = cand[k];
          const evEnd: number = e.endMs > e.startMs ? e.endMs : e.startMs + 1000;
          // 日期口径命中时，这一夜的事件全收（事件发生在凌晨，日期窗口是前一晚，别再按日期剔）。
          if (!byDate && !AskTime.overlaps(wins, e.startMs, evEnd)) {
            continue;
          }
          const label: string = AskFind.sleepEventTitle(e);
          const title: string = `${night} 晚 · ${label}`;
          const quote: string = `${clock(e.startMs)} 至 ${clock(e.endMs)} ${label}` +
            `${e.text !== '' ? ` ${e.text}` : ''}`;
          const b2: number = hits.length;
          AskFind.push(hits, 'sleep', `${s.id}#${e.startMs}`, e.startMs, title, quote.substring(0, 900), words);
          if (hits.length > b2) {
            n++;
          }
        }
      }
      if (n === 0) {
        missing.push(`sleep:${MISS_NOT_FOUND}`);
      }
    } catch (e) {
      log('ask_find_sleep_error', `${e}`);
      missing.push(`sleep:${MISS_NOT_FOUND}`);
    }

    // ---------- 10. 标重点 ----------
    // 原版口径（AskDataSource.appendStarredTitles + search_events 的 starred_only）：
    // 事件命中被预算截断时，把剩下的标重点事件标题（title + at + starred_at）补进资料；
    // 问句明确问重点时，标重点的事件优先、不要求命中关键词。
    try {
      const list: StarRec[] = starRecs;
      let n: number = 0;
      for (let i = 0; i < list.length; i++) {
        const r: StarRec = list[i];
        const at: number = dayStart(r.day);
        // 时间窗按事件当天判，也允许按「标重点那一刻」判（问「上周标了什么」）。
        if (wins.length > 0 && !AskTime.inWins(wins, at) && !AskTime.inWins(wins, r.at)) {
          continue;
        }
        const title: string = r.title !== '' ? r.title : `${r.day} ${clock(r.from)} 一段原话`;
        let body: string = `标重点于 ${dayLabel(r.at)} ${clock(r.at)}：${title}`;
        try {
          const rd: DigestResult = MemoryStore.loadDay(ctx, r.day);
          for (let k = 0; k < rd.events.length; k++) {
            const ev: DigestEvent = rd.events[k];
            if (ev.from === r.from) {
              body = `标重点于 ${dayLabel(r.at)} ${clock(r.at)}：${ev.summary} ${ev.points.join(' ')}`;
              break;
            }
          }
        } catch (e) {
          log('ask_find_star_day_error', `${e}`);
        }
        const before: number = hits.length;
        // wantStar 时传空词表 = 不设门槛全收（等价原版 starred_only）。
        AskFind.push(hits, 'star', `${r.day}#${r.from}`, at, title, body, wantStar ? [] : words);
        if (hits.length > before) {
          n++;
        }
      }
      if (n === 0) {
        missing.push(`star:${MISS_NOT_FOUND}`);
      }
    } catch (e) {
      log('ask_find_star_error', `${e}`);
      missing.push(`star:${MISS_NOT_FOUND}`);
    }

    // ---------- 排序与截断 ----------
    hits.sort((a: AskHit, b: AskHit): number => {
      if (b.score !== a.score) {
        return b.score - a.score;
      }
      return b.at - a.at;
    });
    const kept: AskHit[] = [];
    const perKind: string[] = [];
    const perCount: number[] = [];
    let chars: number = 0;
    for (let i = 0; i < hits.length; i++) {
      const h: AskHit = hits[i];
      let idx: number = perKind.indexOf(h.kind);
      if (idx < 0) {
        perKind.push(h.kind);
        perCount.push(0);
        idx = perKind.length - 1;
      }
      if (perCount[idx] >= AskFind.PER_KIND) {
        continue;
      }
      const size: number = h.title.length + h.quote.length;
      if (kept.length >= AskFind.MAX_HITS || chars + size > AskFind.MAX_CHARS) {
        continue;
      }
      kept.push(h);
      perCount[idx] = perCount[idx] + 1;
      chars = chars + size;
    }
    log('ask_find', `${words.length}:${days.length}:${scanned}:${hits.length}->${kept.length}:${chars}`);
    return { hits: kept, missing: missing, days: days, scanned: scanned };
  }

  /** 夜里一段声音叫什么（逐字取原版 NightAskSource 的 kind 映射；鸿蒙没有的几种留着兜底）。 */
  static sleepEventTitle(e: SleepEvent): string {
    if (e.kind === 'talk') {
      return e.mine ? '疑似梦话' : '夜间人声';
    }
    if (e.kind === 'snore') {
      return '卧室里的疑似鼾声';
    }
    if (e.kind === 'cough') {
      return '卧室里的疑似咳嗽或清嗓';
    }
    if (e.kind === 'awake') {
      return '醒来';
    }
    if (e.kind === 'turn') {
      return '疑似翻身';
    }
    if (e.kind === 'loud') {
      return '很响的声音';
    }
    if (e.kind === 'gap') {
      return '记录中断';
    }
    if (e.kind === 'playback') {
      return '设备播放';
    }
    if (e.kind === 'break') {
      return '鼾声中断';
    }
    return e.kind;
  }

  /** 来源中文名（出处理进度与出处标签用）。 */
  static kindLabel(kind: string): string {
    if (kind === 'line') {
      return '原话';
    }
    if (kind === 'event') {
      return '一件事';
    }
    if (kind === 'todo') {
      return '待办';
    }
    if (kind === 'topic') {
      return '专题';
    }
    if (kind === 'thing') {
      return '寻物';
    }
    if (kind === 'stay') {
      return '足迹';
    }
    if (kind === 'review') {
      return '回顾';
    }
    if (kind === 'mark') {
      return '标记';
    }
    if (kind === 'sleep') {
      return '夜间';
    }
    if (kind === 'star') {
      return '重点';
    }
    return kind;
  }

  /** 没找到的原因中文说明。 */
  static missLabel(reason: string): string {
    if (reason === MISS_DISABLED) {
      return '没开启';
    }
    return '没找到';
  }
}
