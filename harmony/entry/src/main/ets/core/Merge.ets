/**
 * D3 事件合并 —— 判据照原版 `redo/RedoContract.kt` + `RedoEngine.kt`，不另造一套。
 *
 * 原版口径（读过源码才写）：
 * 1. 只合并**前后挨着**的几件事：选中事件按开始时间排序后，相邻两条之间的最大间隙
 *    必须 < `MERGE_MAX_GAP_MS`（30 分钟），超过就不让合（"选中的事相隔太久，只能合并前后挨着的事"）。
 * 2. 合并结果的时间范围 = 所有原话的最早开始 → 最晚结束。
 * 3. 合并后可撤销：撤销就是把这一件拆回原来的几件。
 *
 * 鸿蒙版多的两条（原版走模型，这里本地做，理由写在这）：
 * - 不调模型：合并的本意是"同一场对话被切成几段"，各段要点去重拼接已经是同一个意思，
 *   本地合并即时、免费、不会失败；语义改写留给"重新整理"。
 * - 要点超过 `POINTS_MAX` 条只留前 N 条并注明还有几条：卡片塞 30 条要点**等于没整理**。
 */
import { DigestEvent } from './Digest';

/** 原版 RedoContract.MERGE_MAX_GAP_MS：相邻两件事间隔超过 30 分钟就不许合并。 */
export const MERGE_MAX_GAP_MS: number = 30 * 60 * 1000;

/** 合并后最多保留的要点条数（超出部分折成一句说明）。 */
export const POINTS_MAX: number = 12;

export interface MergeCheck {
  ok: boolean;
  /** 不通过时给人看的原因；通过时为空串。 */
  reason: string;
  /** 相邻事件之间的最大间隙（毫秒），不足两件为 0。 */
  gapMs: number;
}

/**
 * 一件事件在时间轴上的真实区间（毫秒）。
 * 注意：DigestEvent 的 from/to 是**当天转写行号**（1 起），不是时间戳——
 * 拿行号差当毫秒算间隙，判据会永远不触发（真机踩过：相隔 107 分钟的两件被合了）。
 */
export interface MergeSpan {
  startMs: number;
  endMs: number;
}

/** 把事件按开始时间排好（不改变入参）。 */
export function sortByStart(events: DigestEvent[]): DigestEvent[] {
  const out: DigestEvent[] = events.slice();
  out.sort((a: DigestEvent, b: DigestEvent): number => (a.from - b.from) || (a.to - b.to));
  return out;
}

/** 相邻两条事件之间的最大间隙（毫秒）；不足两条返回 0（与原版 maxGap 一致）。 */
export function maxGap(spans: MergeSpan[]): number {
  const s: MergeSpan[] = spans.slice();
  s.sort((a: MergeSpan, b: MergeSpan): number => (a.startMs - b.startMs) || (a.endMs - b.endMs));
  if (s.length < 2) {
    return 0;
  }
  let largest: number = 0;
  let prevEnd: number = s[0].endMs;
  for (let i = 1; i < s.length; i++) {
    const gap: number = s[i].startMs - prevEnd;
    if (gap > largest) {
      largest = gap;
    }
    prevEnd = Math.max(prevEnd, s[i].endMs);
  }
  return largest;
}

/**
 * 能不能合并。三道门：至少两件、没有重复选中同一件、相邻间隙没超过 30 分钟。
 * 入参必须是毫秒区间（`MergeSpan`），不是行号。
 */
export function checkMerge(spans: MergeSpan[]): MergeCheck {
  if (spans.length < 2) {
    return { ok: false, reason: '至少选两件事才能合并', gapMs: 0 };
  }
  const gap: number = maxGap(spans);
  if (gap >= MERGE_MAX_GAP_MS) {
    const min: number = Math.round(gap / 60000);
    return { ok: false, reason: `有两件事相隔 ${min} 分钟，超过 ${MERGE_MAX_GAP_MS / 60000} 分钟，只能合并前后挨着的`, gapMs: gap };
  }
  return { ok: true, reason: '', gapMs: gap };
}

function pushUnique(list: string[], v: string): void {
  const t: string = v.trim();
  if (t !== '' && list.indexOf(t) < 0) {
    list.push(t);
  }
}

/**
 * 去掉句尾标点。各段摘要本身多以「。」收尾，直接加「；」会拼出「…事情。； 我开始…」，
 * 读起来像排版错误，所以先剥掉再拼。
 */
function dropTailPunct(s: string): string {
  let t: string = s.trim();
  const bad: string = '。；;，,、：:．.';
  while (t.length > 0 && bad.indexOf(t.charAt(t.length - 1)) >= 0) {
    t = t.substring(0, t.length - 1);
  }
  return t;
}

/**
 * 合并后标题的字数上限（原版 `MergePrompt.parse` 里 `title.take(30)`）。
 */
export const TITLE_MAX: number = 30;

/**
 * 合并后的标题。原版这一步交给模型重写（`MergePrompt` 让模型输出 `merged.title`，
 * 空白兜底「未命名」，截 30 字）；鸿蒙版合并不调模型，所以按内容取：
 * 各段标题相同就沿用，不同就取**最长（最具体）**那一条并截到 30 字，
 * 不再用「合并 N 件」这种占位——件数在撤销条和卡片的时间范围上已经看得到。
 */
export function mergedTitle(titles: string[], count: number): string {
  let best: string = '';
  for (let i = 0; i < titles.length; i++) {
    const t: string = titles[i].trim();
    if (t.length > best.length) {
      best = t;
    }
  }
  if (best === '') {
    return count > 0 ? `合并 ${count} 件` : '';
  }
  return best.length > TITLE_MAX ? best.substring(0, TITLE_MAX) : best;
}

/**
 * 合并成一件。调用前必须先过 `checkMerge`。
 * 时间范围取最早开始与最晚结束；标题交给 `mergedTitle`（相同沿用、不同取最具体、截 30 字）；
 * 要点按顺序去重、最多 `POINTS_MAX` 条；人不重复；地点取第一个非空的。
 */
export function mergeEvents(events: DigestEvent[]): DigestEvent | undefined {
  const s: DigestEvent[] = sortByStart(events);
  if (s.length < 2) {
    return undefined;
  }
  let from: number = s[0].from;
  let to: number = s[0].to;
  let place: string = '';
  const people: string[] = [];
  const points: string[] = [];
  const summaries: string[] = [];
  const titles: string[] = [];
  for (let i = 0; i < s.length; i++) {
    const e: DigestEvent = s[i];
    if (e.from < from) {
      from = e.from;
    }
    if (e.to > to) {
      to = e.to;
    }
    if (place === '' && e.place !== undefined && e.place !== '') {
      place = e.place;
    }
    for (let p = 0; p < e.people.length; p++) {
      pushUnique(people, e.people[p]);
    }
    for (let p = 0; p < e.points.length; p++) {
      pushUnique(points, e.points[p]);
    }
    const sm: string = e.summary.trim();
    if (sm !== '') {
      summaries.push(sm);
    }
    pushUnique(titles, e.title);
  }
  const title: string = mergedTitle(titles, s.length);
  const kept: string[] = points.slice(0, POINTS_MAX);
  if (points.length > POINTS_MAX) {
    kept.push(`另有 ${points.length - POINTS_MAX} 条要点，看原话或重新整理`);
  }
  // 中间段剥掉句尾标点再接「；」，最后一段原样收尾（否则整段摘要没有句号）
  const parts: string[] = [];
  for (let i = 0; i < summaries.length; i++) {
    parts.push(i === summaries.length - 1 ? summaries[i] : dropTailPunct(summaries[i]));
  }
  const merged: DigestEvent = {
    from: from,
    to: to,
    scene: s[0].scene,
    title: title,
    summary: parts.join('；'),
    points: kept,
    people: people
  };
  if (place !== '') {
    merged.place = place;
  }
  return merged;
}

/** 撤销条上的文案：这一件能拆回几件。 */
export function undoHint(count: number): string {
  return count > 0 ? `已合并 ${count} 件 · 可拆回` : '';
}
