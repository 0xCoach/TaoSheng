/**
 * 整理相邻事件兜底合并 —— 对齐原版 digest/core/DigestCoalesce.kt。
 *
 * 口径（照原版，不自创）：
 * 1. 模型（尤其轻量模型）常把一场连续对话切成好几段。相邻、间隔很短、场合相同的事件
 *    合成一件。本轮先落纯机械分组与拼接（原版失败/超次数时的退路）；模型重写回调位预留，
 *    默认不请模型。
 * 2. 合并守卫：间隔 <10 分钟；合并后跨度 ≤45 分钟；媒体/非媒体一致；两边都叫得出人却
 *    没有共同的人则不并；场景相同，或任一件是碎片（≤2 句或 <2 分钟）才并。
 * 3. 机械拼接：标题/场景取句数最多那件；要点按时间合并去重取前 6；摘要取前 3 条直接拼接；
 *    人员并集去重；地点取主件或首个非空。
 * 4. 缺起止时间戳的老事件保守不并，避免误并。
 */
import { DigestEvent, DigestItem } from './Digest';

/** 两件事之间停不到这么久，才可能是同一件事 */
const MAX_GAP_MS: number = 10 * 60_000;
/** 合并后一件事最长 45 分钟，避免整个下午并成一件 */
const MAX_SPAN_MS: number = 45 * 60_000;
/** 碎片句数上限 */
const FRAGMENT_LINES: number = 2;
/** 碎片时长上限 */
const FRAGMENT_MS: number = 2 * 60_000;
const MEDIA: string = '媒体';
const SELF: string = '我';

function lineCount(e: DigestEvent): number {
  return Math.max(1, e.to - e.from + 1);
}

function isFragment(e: DigestEvent): boolean {
  const start: number = e.startMs === undefined ? 0 : e.startMs;
  const end: number = e.endMs === undefined ? 0 : e.endMs;
  return lineCount(e) <= FRAGMENT_LINES || (end - start) < FRAGMENT_MS;
}

function otherPeople(e: DigestEvent): Set<string> {
  const s: Set<string> = new Set<string>();
  const list: string[] = e.people ? e.people : [];
  for (let i = 0; i < list.length; i++) {
    if (list[i] !== SELF) {
      s.add(list[i]);
    }
  }
  return s;
}

function joins(first: DigestEvent, prev: DigestEvent, next: DigestEvent): boolean {
  if (prev.startMs === undefined || prev.endMs === undefined ||
    next.startMs === undefined || next.endMs === undefined ||
    first.startMs === undefined || next.endMs === undefined) {
    return false;
  }
  if (next.startMs - prev.endMs >= MAX_GAP_MS) {
    return false;
  }
  if (next.endMs - first.startMs > MAX_SPAN_MS) {
    return false;
  }
  if ((prev.scene === MEDIA) !== (next.scene === MEDIA)) {
    return false;
  }
  const a: Set<string> = otherPeople(prev);
  const b: Set<string> = otherPeople(next);
  if (a.size > 0 && b.size > 0) {
    let common: boolean = false;
    a.forEach((v: string): void => {
      if (b.has(v)) {
        common = true;
      }
    });
    if (!common) {
      return false;
    }
  }
  return prev.scene === next.scene || isFragment(prev) || isFragment(next);
}

function pushUnique(list: string[], v: string): void {
  const t: string = v.trim();
  if (t !== '' && list.indexOf(t) < 0) {
    list.push(t);
  }
}

function mechanical(parts: DigestEvent[]): DigestEvent {
  let main: DigestEvent = parts[0];
  let mainN: number = lineCount(main);
  for (let i = 1; i < parts.length; i++) {
    const n: number = lineCount(parts[i]);
    if (n > mainN) {
      main = parts[i];
      mainN = n;
    }
  }
  const points: string[] = [];
  for (let i = 0; i < parts.length; i++) {
    const p: DigestEvent = parts[i];
    const src: string[] = p.points.length > 0 ? p.points : (p === main ? [] : [p.title]);
    for (let k = 0; k < src.length && points.length < 6; k++) {
      pushUnique(points, src[k]);
    }
  }
  const summaries: string[] = [];
  for (let i = 0; i < parts.length; i++) {
    const t: string = (parts[i].summary ? parts[i].summary : '').trim();
    if (t !== '' && summaries.indexOf(t) < 0 && summaries.length < 3) {
      summaries.push(t);
    }
  }
  const people: string[] = [];
  for (let i = 0; i < parts.length; i++) {
    const list: string[] = parts[i].people ? parts[i].people : [];
    for (let k = 0; k < list.length; k++) {
      pushUnique(people, list[k]);
    }
  }
  let place: string = main.place && main.place !== '' ? main.place : '';
  if (place === '') {
    for (let i = 0; i < parts.length; i++) {
      const rawPlace: string | undefined = parts[i].place;
      if (rawPlace !== undefined && rawPlace !== '') {
        place = rawPlace;
        break;
      }
    }
  }
  let from: number = parts[0].from;
  let to: number = parts[0].to;
  let endMs: number = parts[0].endMs === undefined ? 0 : parts[0].endMs;
  for (let i = 1; i < parts.length; i++) {
    if (parts[i].from < from) {
      from = parts[i].from;
    }
    if (parts[i].to > to) {
      to = parts[i].to;
    }
    const rawE: number | undefined = parts[i].endMs;
    const e: number = rawE === undefined ? 0 : rawE;
    if (e > endMs) {
      endMs = e;
    }
  }
  return {
    from: from,
    to: to,
    scene: main.scene,
    title: main.title,
    summary: summaries.join(''),
    points: points,
    people: people,
    place: place,
    startMs: parts[0].startMs,
    endMs: endMs,
  };
}

export interface Coalesced {
  events: DigestEvent[];
  items: DigestItem[];
}

export class Coalesce {
  /** 分组兜底合并；items 保持原列表（鸿蒙条目已在整理层按类别+内容去重）。 */
  static coalesce(events: DigestEvent[], items: DigestItem[]): Coalesced {
    const groups: DigestEvent[][] = [];
    for (let i = 0; i < events.length; i++) {
      const e: DigestEvent = events[i];
      const gi: number = groups.length - 1;
      if (gi >= 0 && joins(groups[gi][0], groups[gi][groups[gi].length - 1], e)) {
        groups[gi].push(e);
      } else {
        const g: DigestEvent[] = [];
        g.push(e);
        groups.push(g);
      }
    }
    const merged: DigestEvent[] = [];
    for (let i = 0; i < groups.length; i++) {
      const g: DigestEvent[] = groups[i];
      if (g.length === 1) {
        merged.push(g[0]);
      } else {
        merged.push(mechanical(g));
      }
    }
    return { events: merged, items: items };
  }
}
