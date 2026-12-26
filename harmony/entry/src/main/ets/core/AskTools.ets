/**
 * 问问 Tools 一支的工具层（对齐原版 ask/core/AskToolsCore.kt 的 `execute` 与 AskDefinitions.kt 的 schema）。
 *
 * 原版模型自己挑工具去查库，最多 MAX_TOOLS=6 次调用；每次调用的结果回填给模型（role=tool），
 * 模型再决定继续查还是作答。鸿蒙这一版工具集按「本机真有数据」收敛成 6 个：
 *
 *   search_lines   原话       keywords[] / from / to / speaker
 *   search_events  整理事件   keywords[] / from / to / starred_only
 *   list_items     条目       category / status / from / to / keywords[]
 *   get_day        某天概要   date
 *   find_things    寻物       query / place（第 44 组补，对齐 things/FindThingsTool.kt + FindThingRules）
 *   propose_change 待确认改动 operation / id / status / category / content / due / starred
 *
 * 原版另外两个工具没做（写进开发日志，不是漏）：
 *   semantic_search  要本地向量（bge-small-zh-v1.5 int8 ONNX），鸿蒙没有加载器；
 *   apps_during      鸿蒙没有屏幕时间采集。
 *
 * ref 的口径与原版一致：**同一轮所有工具共用一个出处表**，同一条记录重复出现时沿用旧编号
 * （原版 `sources.indexOf(source)`），这样正文里的 [^n] 不会因为多次调用而错位。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AskSrc } from './Ask';
import { AskQuery, AskRow, AskQResult } from './AskQuery';
import { AskAction, ActArgs, ActRow, AskActionApply, ACT_PENDING, OP_STATUS, OP_CREATE, OP_DUE, OP_STAR } from './AskAction';
import { Things, ThingsFile, ThingRec, ThingView, STATUS_PENDING, STATUS_ACCEPTED } from './Things';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function stamp(ms: number): string {
  if (ms <= 0) {
    return '';
  }
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

/** 模型给的参数（原版 JSONObject 读字段，这里按 schema 声明成可选字段）。 */
export interface ToolArgs {
  keywords?: string[];
  from?: string;
  to?: string;
  speaker?: string;
  starred_only?: boolean;
  category?: string;
  status?: string;
  date?: string;
  /** find_things：物品名称或别名。 */
  query?: string;
  /** find_things：位置（反向查「书柜里有什么」）。 */
  place?: string;
  operation?: string;
  id?: string | number;
  content?: string;
  due?: string | null;
  starred?: boolean;
}

export interface AskToolCall {
  id: string;
  name: string;
  arguments: string;
}

/** 一条工具结果里的行（给模型看的 JSON）。 */
interface ToolRow {
  kind: string;
  id: string;
  at: number;
  time: string;
  title: string;
  quote: string;
  ref: number;
}

interface ToolOut {
  results: ToolRow[];
  truncated: boolean;
  scope: string;
}

/** find_things 里的一条寻物记录（对齐 FindThingsTool.recordJson 的字段）。 */
interface ToolThingRec {
  id: string;
  action: string;
  place: string;
  who: string;
  status: string;
  at: number;
  time: string;
  sourceLineId: string;
  sourceText: string;
  /** 拿不准是不是已有的那样东西（原版 sameAsId 有值）。只在待确认里有意义。 */
  sameAsUncertain?: boolean;
  /** 原话在出处表里的编号（没有原话或原话已删就没有这个字段）。 */
  ref?: number;
}

/** find_things 的结果：一样东西（或一条还没归到东西上的待确认记录）。 */
interface ToolThing {
  /** 东西 id；还没归属的待确认记录给 thingId 或空串。 */
  id: string;
  name: string;
  aliases?: string[];
  status?: string;
  current?: ToolThingRec;
  lastPlace?: string;
  lastPlaceAt?: number;
  records?: ToolThingRec[];
  pending?: ToolThingRec[];
  pendingTruncated?: boolean;
  sameAsUncertain?: boolean;
  /** 这样东西整体在出处表里的编号（正文可引用；手打的记录没有原话也只能靠它）。 */
  ref?: number;
}

interface ToolThingOut {
  results: ToolThing[];
  truncated: boolean;
  scope: string;
}

export class AskTools {
  /** 原版 MAX_TOOLS：一次提问内最多真正查几次（不含 propose_change）。 */
  static readonly MAX_TOOLS: number = 6;
  /** 原版 MAX_ROUNDS：模型能来回几轮（含最终作答那一轮）。 */
  static readonly MAX_ROUNDS: number = 8;

  /**
   * 工具 schema。逐字取自原版 AskDefinitions.kt，去掉本机没有的 `place` 参数与未实现的三个工具；
   * 描述里的「最多 40 句 / 40 件」按原版 LIMIT 41 → take(40) 的口径写。
   */
  static definitions(): string {
    return `[
  {
    "type": "function",
    "function": {
      "name": "search_lines",
      "description": "查原话，最多40句；与时间、关键词等条件同时生效",
      "parameters": {
        "type": "object",
        "properties": {
          "keywords": {
            "type": "array",
            "items": { "type": "string" },
            "maxItems": 8,
            "description": "中文短关键词，多个词 OR；空数组表示不限关键词"
          },
          "from": { "type": "string", "description": "YYYY-MM-DD 或 YYYY-MM-DD HH:mm" },
          "to": { "type": "string", "description": "YYYY-MM-DD 或 YYYY-MM-DD HH:mm" },
          "speaker": { "type": "string", "description": "说话人名称或原始标签" }
        },
        "required": ["keywords"],
        "additionalProperties": false
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "search_events",
      "description": "查事件标题、摘要、要点，最多40件；与时间、关键词等条件同时生效",
      "parameters": {
        "type": "object",
        "properties": {
          "keywords": {
            "type": "array",
            "items": { "type": "string" },
            "maxItems": 8,
            "description": "中文短关键词，多个词 OR；空数组表示不限关键词"
          },
          "from": { "type": "string", "description": "YYYY-MM-DD 或 YYYY-MM-DD HH:mm" },
          "to": { "type": "string", "description": "YYYY-MM-DD 或 YYYY-MM-DD HH:mm" },
          "starred_only": { "type": "boolean", "description": "只查用户标的重点；没有关键词时按标重点时间倒序" }
        },
        "required": [],
        "additionalProperties": false
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "list_items",
      "description": "查提取项（待办、备忘、灵感等）",
      "parameters": {
        "type": "object",
        "properties": {
          "category": {
            "type": "string",
            "enum": ["待办", "约定", "备忘", "灵感", "关键信息", "决定", "知识"]
          },
          "status": {
            "type": "string",
            "enum": ["Pending", "Accepted", "Ignored", "Done"]
          },
          "from": { "type": "string", "description": "YYYY-MM-DD 或 YYYY-MM-DD HH:mm" },
          "to": { "type": "string", "description": "YYYY-MM-DD 或 YYYY-MM-DD HH:mm" },
          "keywords": {
            "type": "array",
            "items": { "type": "string" },
            "maxItems": 8,
            "description": "中文短关键词，多个词 OR；空数组表示不限关键词"
          }
        },
        "required": [],
        "additionalProperties": false
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "get_day",
      "description": "查某天事件概要，也含这一天的睡眠（入睡/起床/时长/鼾声梦话）",
      "parameters": {
        "type": "object",
        "properties": {
          "date": { "type": "string", "description": "YYYY-MM-DD" }
        },
        "required": ["date"],
        "additionalProperties": false
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "find_things",
      "description": "查物品当前状态、最后位置和最近5条已确认记录，同时返回未确认发现。query按物品名字、别名、位置、借给谁查；place按位置反向查。没有结果或只有很旧记录时继续search_lines查原话。",
      "parameters": {
        "type": "object",
        "properties": {
          "query": {
            "type": "string",
            "description": "物品名称或别名，可不填"
          },
          "place": {
            "type": "string",
            "description": "位置，例如书柜，可不填"
          }
        },
        "additionalProperties": false
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "propose_change",
      "description": "仅准备一个待确认改动，不会修改数据；已有记录必须先查到，id 用结果的 id，不用 ref。每条回答最多一次。",
      "parameters": {
        "type": "object",
        "properties": {
          "operation": {
            "type": "string",
            "enum": ["item_status", "create_item", "item_due", "event_star"]
          },
          "id": { "type": "string", "description": "已有条目或事件的 id（原样用结果里的 id）；新建不传" },
          "status": {
            "type": "string",
            "enum": ["Done", "Accepted", "Ignored"]
          },
          "category": {
            "type": "string",
            "enum": ["待办", "备忘"]
          },
          "content": { "type": "string" },
          "due": { "type": "string", "description": "YYYY-MM-DD 或 YYYY-MM-DD HH:mm；空字符串或 null 清除截止时间" },
          "starred": { "type": "boolean" }
        },
        "required": ["operation"],
        "additionalProperties": false
      }
    }
  }
]`;
  }

  /**
   * 执行一次工具调用，返回给模型看的 JSON 字符串。
   * `srcs` 是本轮共享出处表：命中已有 (kind,id) 沿用旧 ref，新记录追加并拿到 srcs.length+1。
   */
  static run(ctx: common.Context, name: string, argsJson: string, srcs: AskSrc[]): string {
    // find_things 的参数形状（query/place）与其它工具不同，自己解析、自己回结果。
    if (name === 'find_things') {
      return AskTools.findThings(ctx, argsJson, srcs);
    }
    let a: ToolArgs;
    try {
      a = JSON.parse(argsJson) as ToolArgs;
    } catch (e) {
      log('ask_tool_bad_args', `${name}:parse`);
      return `{"error":"参数无效，请检查日期与工具参数"}`;
    }
    const words: string[] = AskQuery.terms(a.keywords);
    if (name === 'search_lines' && (a.keywords === undefined || a.keywords === null)) {
      return `{"error":"参数无效，请检查日期与工具参数"}`;
    }
    const fromMs: number = AskQuery.ts(a.from, false);
    const toMs: number = AskQuery.ts(a.to, true);
    if (fromMs >= 0 && toMs >= 0 && fromMs >= toMs) {
      // 原版 require(from < to)：先拦住，免得模型以为「查了但没结果」。
      return `{"error":"开始时间要早于结束时间"}`;
    }
    let out: AskQResult;
    if (name === 'search_lines') {
      out = AskQuery.lines(ctx, words, fromMs, toMs, a.speaker ? `${a.speaker}`.trim() : '');
    } else if (name === 'search_events') {
      const star: boolean = a.starred_only !== undefined && a.starred_only !== null ? a.starred_only as boolean : false;
      out = AskQuery.events(ctx, words, fromMs, toMs, star);
    } else if (name === 'list_items') {
      out = AskQuery.items(ctx, words, a.category ? `${a.category}`.trim() : '',
        a.status ? `${a.status}`.trim() : '', fromMs, toMs);
    } else if (name === 'get_day') {
      if (a.date === undefined || a.date === null || `${a.date}`.length < 10) {
        return `{"error":"参数无效，请检查日期与工具参数"}`;
      }
      out = AskQuery.day(ctx, `${a.date}`);
    } else {
      log('ask_tool_unknown', name);
      return `{"error":"没有这个工具"}`;
    }
    const rows: ToolRow[] = [];
    for (let i = 0; i < out.rows.length; i++) {
      const r: AskRow = out.rows[i];
      let ref: number = -1;
      for (let k = 0; k < srcs.length; k++) {
        if (srcs[k].kind === r.kind && srcs[k].id === r.id) {
          ref = k + 1;
          break;
        }
      }
      if (ref < 0) {
        srcs.push({ kind: r.kind, id: r.id, at: r.at, title: r.title, quote: r.quote, ref: srcs.length + 1 });
        ref = srcs.length;
      }
      rows.push({
        kind: r.kind, id: r.id, at: r.at, time: stamp(r.at),
        title: r.title, quote: r.quote, ref: ref,
      });
    }
    const res: ToolOut = { results: rows, truncated: out.truncated, scope: out.scope };
    log('ask_tool_run', `${name}:${words.length}:${rows.length}:${srcs.length}:${out.truncated ? 1 : 0}`);
    return JSON.stringify(res);
  }

  /**
   * find_things：查物品当前状态、最后位置、最近 5 条已确认记录，同时返回未确认发现。
   * 口径逐条对齐原版 `things/FindThingsTool.kt` + `things/FindThingRules.kt`：
   *   - query 按 名字 / 别名 / 最新那条的位置 / 最后放的位置 / 借给谁 / 挂着的待确认（名字、位置、借给谁）模糊匹配；
   *   - place 按 最新位置 / 最后位置 / 待确认位置 反向匹配，两个参数都空 = 全部；
   *   - 一样东西先出，再出不归属于任何东西的待确认记录；
   *   - 每样东西的 records 只给最近 5 条**已确认**的，pending 最多 40 条并标 pendingTruncated；
   *   - 结果封顶 40 条，超了给 truncated；
   *   - 每条记录带原话出处：sourceLineId 有值就进本轮共享出处表，ref 指它（原版 AskSource("line", …)）。
   * 有意差异：原版 pending 里的 `sameAsUncertain` 是「拿不准是不是那样东西」，鸿蒙 sameAsId 语义相同，照给。
   */
  static findThings(ctx: common.Context, argsJson: string, srcs: AskSrc[]): string {
    let q: string = '';
    let place: string = '';
    try {
      const a: ToolArgs = JSON.parse(argsJson) as ToolArgs;
      q = a.query !== undefined && a.query !== null ? `${a.query}`.trim() : '';
      place = a.place !== undefined && a.place !== null ? `${a.place}`.trim() : '';
    } catch (e) {
      log('ask_tool_find_bad', `parse`);
      return `{"error":"参数无效，请检查日期与工具参数"}`;
    }
    if (q.length > 100 || place.length > 100) {
      return `{"error":"参数无效，请检查日期与工具参数"}`;
    }
    const out: ToolThingOut = {
      results: [], truncated: false,
      scope: '寻物记录全量（物品、别名、位置、借给谁；含待确认）',
    };
    try {
      const f: ThingsFile = Things.load(ctx);
      const views: ThingView[] = Things.catalog(f);
      const attached: string[] = [];
      for (let i = 0; i < views.length; i++) {
        const v: ThingView = views[i];
        const pend: ThingRec[] = [];
        for (let j = 0; j < f.records.length; j++) {
          const r: ThingRec = f.records[j];
          if (r.status === STATUS_PENDING && (r.thingId === v.id || r.sameAsId === v.id)) {
            pend.push(r);
          }
        }
        const qFields: string[] = [v.name, v.latest.place, v.lastPlace, v.latest.who];
        for (let k = 0; k < v.aliases.length; k++) {
          qFields.push(v.aliases[k]);
        }
        for (let k = 0; k < pend.length; k++) {
          qFields.push(pend[k].name);
          qFields.push(pend[k].place);
          qFields.push(pend[k].who);
        }
        const pFields: string[] = [v.latest.place, v.lastPlace];
        for (let k = 0; k < pend.length; k++) {
          pFields.push(pend[k].place);
        }
        if (!AskTools.anyMatch(qFields, q) || !AskTools.anyMatch(pFields, place)) {
          continue;
        }
        if (out.results.length >= 40) {
          out.truncated = true;
          break;
        }
        for (let k = 0; k < pend.length; k++) {
          attached.push(pend[k].id);
        }
        // 已确认记录新的在前，只取最近 5 条（原版 take(5)）。
        const n0: number = srcs.length;
        const his: ThingRec[] = Things.history(ctx, v.id);
        const recs: ToolThingRec[] = [];
        for (let k = 0; k < his.length && k < 5; k++) {
          recs.push(AskTools.thingRecJson(his[k], srcs));
        }
        const pends: ToolThingRec[] = [];
        for (let k = 0; k < pend.length && k < 40; k++) {
          const pj: ToolThingRec = AskTools.thingRecJson(pend[k], srcs);
          pj.sameAsUncertain = pend[k].sameAsId !== '';
          pends.push(pj);
        }
        // 这样东西整体也作为一条证据进出处表（kind=thing，点开跳寻物页）。
        // 只有在一条原话级出处都没拿到时才补：手打/语音添加的记录没有原话行，
        // 光有逐条记录正文一句都引不了，出处校验会把它判成 0 出处、逼模型改口
        // 说没找到（真机踩过，护照那条就是）。已有原话时就不重复加，免得
        // 出处表里出现两条内容一样的条目。
        let tRef: number = 0;
        if (srcs.length > n0) {
          for (let k = 0; k < recs.length && tRef === 0; k++) {
            if (recs[k].ref !== undefined && (recs[k].ref as number) > 0) {
              tRef = recs[k].ref as number;
            }
          }
          for (let k = 0; k < pends.length && tRef === 0; k++) {
            if (pends[k].ref !== undefined && (pends[k].ref as number) > 0) {
              tRef = pends[k].ref as number;
            }
          }
        }
        if (tRef === 0) {
          tRef = AskTools.pushSrcOnce(srcs, 'thing', v.id, v.latest.at, v.name, AskTools.thingQuote(v));
        }
        out.results.push({
          id: v.id, name: v.name, aliases: v.aliases,
          current: recs.length > 0 ? recs[0] : undefined,
          lastPlace: v.lastPlace, lastPlaceAt: v.lastPlaceAt,
          records: recs, pending: pends, pendingTruncated: pend.length > 40,
          ref: tRef,
        });
      }
      // 还没归到任何一样东西上的待确认记录：原版单独出一条（status 未确认、current 空）。
      for (let j = 0; j < f.records.length; j++) {
        const r: ThingRec = f.records[j];
        if (r.status !== STATUS_PENDING || attached.indexOf(r.id) >= 0) {
          continue;
        }
        if (!AskTools.anyMatch([r.name, r.place, r.who], q) || !AskTools.anyMatch([r.place], place)) {
          continue;
        }
        if (out.results.length >= 40) {
          out.truncated = true;
          break;
        }
        const rj: ToolThingRec = AskTools.thingRecJson(r, srcs);
        rj.sameAsUncertain = r.sameAsId !== '';
        // 还没归属的待确认也作为一条证据（点开跳寻物页，用户在那儿确认）。
        const pRef: number = AskTools.pushSrcOnce(srcs, 'thing', r.id, r.at, r.name,
          AskTools.recQuote(r, '未确认'));
        out.results.push({
          id: r.thingId, name: r.name, status: '未确认', current: undefined,
          records: [rj], pending: [], ref: pRef,
        });
      }
    } catch (e) {
      log('ask_tool_find_error', `${e}`);
      return `{"error":"寻物记录读不出来"}`;
    }
    log('ask_tool_find', `${q.length}:${place.length}:${out.results.length}:${srcs.length}:${out.truncated ? 1 : 0}`);
    return JSON.stringify(out);
  }

  /**
   * 按 kind+id 去重后放进出处表，返回它在表里的编号（1 起）。
   * 同一轮里模型可能连着调两次工具，不去重就会在正文下面出现两条一模一样的出处（真机踩过）。
   */
  private static pushSrcOnce(srcs: AskSrc[], kind: string, id: string, at: number,
    title: string, quote: string): number {
    for (let k = 0; k < srcs.length; k++) {
      if (srcs[k].kind === kind && srcs[k].id === id) {
        return k + 1;
      }
    }
    srcs.push({ kind: kind, id: id, at: at, title: title, quote: quote, ref: srcs.length + 1 });
    return srcs.length;
  }

  /**
   * 一样东西整体的一句话（对齐原版 ThingAskSource 的 quote：名称 状态 动作 地点 借给谁 别名 原话）。
   * 上限 900，与原版一致。
   */
  private static thingQuote(v: ThingView): string {
    const rec: ThingRec = v.latest;
    const parts: string[] = [v.name, '已确认', Things.actionTitle(rec.action), rec.place, rec.who];
    for (let i = 0; i < v.aliases.length; i++) {
      parts.push(v.aliases[i]);
    }
    if (v.lastPlace !== '' && v.lastPlace !== rec.place) {
      parts.push(`最后放在${v.lastPlace}`);
    }
    parts.push(rec.sourceText);
    const out: string[] = [];
    for (let i = 0; i < parts.length; i++) {
      const t: string = parts[i] !== undefined && parts[i] !== null ? `${parts[i]}`.trim() : '';
      if (t !== '') {
        out.push(t);
      }
    }
    return out.join(' ').substring(0, 900);
  }

  /** 单条记录的说法（没归属的待确认用）。 */
  private static recQuote(r: ThingRec, status: string): string {
    const parts: string[] = [r.name, status, Things.actionTitle(r.action), r.place, r.who, r.sourceText];
    const out: string[] = [];
    for (let i = 0; i < parts.length; i++) {
      const t: string = parts[i] !== undefined && parts[i] !== null ? `${parts[i]}`.trim() : '';
      if (t !== '') {
        out.push(t);
      }
    }
    return out.join(' ').substring(0, 900);
  }

  /** 一条寻物记录给模型看的形状（动作/状态翻成中文，原话进出处表拿 ref）。 */
  private static thingRecJson(r: ThingRec, srcs: AskSrc[]): ToolThingRec {
    const j: ToolThingRec = {
      id: r.id, action: Things.actionTitle(r.action), place: r.place, who: r.who,
      status: r.status === STATUS_PENDING ? '未确认' : '已确认',
      at: r.at, time: stamp(r.at), sourceLineId: r.sourceLineId, sourceText: r.sourceText,
    };
    if (r.sourceLineId !== '') {
      let ref: number = -1;
      for (let k = 0; k < srcs.length; k++) {
        if (srcs[k].kind === 'line' && srcs[k].id === r.sourceLineId) {
          ref = k + 1;
          break;
        }
      }
      if (ref < 0) {
        srcs.push({
          kind: 'line', id: r.sourceLineId, at: r.at,
          title: r.name, quote: r.sourceText, ref: srcs.length + 1,
        });
        ref = srcs.length;
      }
      j.ref = ref;
    }
    return j;
  }

  /** 任一字段包含 filter（不分大小写）；filter 为空视为不过滤。 */
  private static anyMatch(fields: string[], filter: string): boolean {
    if (filter === '') {
      return true;
    }
    const f: string = filter.toLowerCase();
    for (let i = 0; i < fields.length; i++) {
      const v: string = fields[i] !== undefined && fields[i] !== null ? `${fields[i]}` : '';
      if (v !== '' && v.toLowerCase().indexOf(f) >= 0) {
        return true;
      }
    }
    return false;
  }

  /** 进度文案（原版 AskEngineCore.progress 逐字，缺的参数按本机口径兜底）。 */
  static progressOf(name: string, argsJson: string): string {
    let a: ToolArgs = {};
    try {
      a = JSON.parse(argsJson) as ToolArgs;
    } catch (e) {
      a = {};
    }
    if (name === 'propose_change') {
      return '已准备确认卡片，等待你确认';
    }
    if (name === 'find_things') {
      const q: string = a.query !== undefined && a.query !== null ? `${a.query}`.trim() : '';
      const p: string = a.place !== undefined && a.place !== null ? `${a.place}`.trim() : '';
      if (q !== '') {
        return `正在找「${q.substring(0, 12)}」放哪了…`;
      }
      if (p !== '') {
        return `正在看${p.substring(0, 12)}里有什么…`;
      }
      return '正在翻寻物记录…';
    }
    let keyword: string = '';
    if (a.keywords !== undefined && a.keywords !== null && a.keywords.length > 0) {
      keyword = `${a.keywords[0]}`.substring(0, 16);
    }
    if (name === 'get_day') {
      return `正在翻 ${a.date ? `${a.date}`.substring(0, 10) : ''} 的记录…`;
    }
    if (keyword !== '') {
      return `正在找关于‘${keyword}’的${name === 'search_lines' ? '原话' : '事'}…`;
    }
    if (name === 'search_lines') {
      return `正在翻${a.from ? `${a.from}`.substring(0, 16) : ''}的原话…`;
    }
    if (name === 'list_items') {
      const cat: string = a.category ? `${a.category}`.trim() : '';
      return `正在查${cat !== '' ? cat.substring(0, 12) : '待办和提取项'}…`;
    }
    return '正在查找相关事件…';
  }

  /** 把 propose_change 的参数做成一张待确认卡片（不落库）。id 用结果里的 id，不用 ref。 */
  static propose(ctx: common.Context, argsJson: string, srcs: AskSrc[]): AskAction {
    let a: ActArgs;
    try {
      a = JSON.parse(argsJson) as ActArgs;
    } catch (e) {
      throw new Error('参数无效');
    }
    let op: string = a.operation ? `${a.operation}`.trim() : '';
    // 模型偶发把操作名写短（due / star / status）或写中文，先归一到四个标准值，
    // 别让它因为一个词形把整张卡作废（真机踩过：改截止被答成「这类改动不支持」）。
    if (op === 'due' || op === 'change_due' || op === '改截止') {
      op = OP_DUE;
    } else if (op === 'star' || op === 'event_starred' || op === '标重点') {
      op = OP_STAR;
    } else if (op === 'status' || op === 'item_state' || op === '改状态') {
      op = OP_STATUS;
    } else if (op === 'create' || op === 'create_todo' || op === '新建') {
      op = OP_CREATE;
    }
    if (op !== OP_STATUS && op !== OP_CREATE && op !== OP_DUE && op !== OP_STAR) {
      log('ask_proposal_op', `${op.length}:${op.substring(0, 20)}`);
      throw new Error('这类改动不支持，operation 只能是 item_status / create_item / item_due / event_star' +
        '（改截止时间用 item_due 且 due 给 YYYY-MM-DD HH:mm，标重点用 event_star 且 id 用事件的 id）');
    }
    // 改已有记录必须给 id，且这个 id 得是**本轮查到的**（防模型凭空编一个 id 去改）。
    if (op !== OP_CREATE) {
      const id: string = a.id === undefined || a.id === null ? '' : `${a.id}`.trim();
      if (id === '') {
        throw new Error('没给 id');
      }
      let seen: boolean = false;
      for (let i = 0; i < srcs.length; i++) {
        if (srcs[i].id === id) {
          seen = true;
          break;
        }
      }
      if (!seen) {
        throw new Error('id 不在本轮结果里');
      }
      // 条目类改动还必须是「真待办」：未接受的候选先让用户接受，别开一张改不动的卡。
      if (op === OP_STATUS || op === OP_DUE) {
        const blocked: string = AskActionApply.blockReason(ctx, id);
        if (blocked !== '') {
          throw new Error(blocked);
        }
      }
    }
    if (op === OP_CREATE && (a.content === undefined || a.content === null || `${a.content}`.trim() === '')) {
      throw new Error('没有内容');
    }
    const rows: ActRow[] = [];
    for (let i = 0; i < srcs.length; i++) {
      rows.push({ id: srcs[i].id, title: srcs[i].title });
    }
    const summary: string = AskActionApply.summaryOf(a, rows);
    const detail: string = AskActionApply.detailOf(a, ctx, rows);
    log('ask_propose', `${op}:${summary.length}`);
    return { summary: summary, detail: detail, op: op, args: argsJson, state: ACT_PENDING };
  }
}
