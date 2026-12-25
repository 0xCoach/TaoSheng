/**
 * 问句时间解析：对齐原版 `shared/.../ask/core/AskQuestionTime.kt`（204 行）。
 *
 * 原版能认的组合比鸿蒙第 40 组那版（十类粗词）细得多，最常用的几组：
 *   「昨天早上」「前天下午3点」「昨晚」「上周三」「本周」「上个月」「最近三天」
 *   「早上10点」「3点半」「下午3点到5点」「M月D日」「2026-12-15」「12/15」
 * 而且会把这个时间段从问句里剔掉，剩下的才是关键词——否则「昨天早上的培训」
 * 会把「昨天」「早上」当关键词去撞原文，命中一堆不相干的句子。
 *
 * 移植时保留原版口径：
 *   - 时段表照抄（凌晨 0–5 / 半夜 0–2 / 早上 6–8 / 上午 6–11 / 中午 11–13 /
 *     下午 12–17 / 傍晚 17–18 / 晚上 18–23 / 夜里 18–23 / 深夜 23）；
 *   - 「昨晚」= 昨天的「晚上」；
 *   - 12 点在晚上/夜里/深夜算次日 0 点，在凌晨/半夜算当天 0 点；
 *   - 1–11 点在下午/傍晚/晚上/夜里语境补 12 小时，中午 1–2 点也补；
 *   - 「多」到该小时末，「左右/前后」前后各 5 分钟；
 *   - 「A 到 B」按区间合并，重叠窗口合并；
 *   - 没时间词 = 不限时间（返回空数组，调用方按全历史口径处理）。
 *
 * 有意简化的两处（不影响常用问法）：
 *   1. 原版 `weekday` 正则用了一串否定环视来排除「周一共有」「今天天气」「周五之前」这类误判，
 *      这里改成「周X 后面若跟 次/个/件/份/种/项/条/小时/分钟 就不算星期」的简易版；
 *   2. 原版支持「昨天哪天早上」这种 withinPeriod 预处理，这里只在日期后允许夹「的」。
 */
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 一个时间窗，毫秒，左闭右开。 */
export interface AskWin {
  from: number;
  to: number;
  /** 覆盖的自然日数，日志与预算用。 */
  days: number;
}

export interface AskTimeParsed {
  /** 空数组 = 问句里没有时间词，调用方按「不限时间」处理（原版口径）。 */
  wins: AskWin[];
  /** 去掉时间词之后的剩余文本，给关键词用。 */
  rest: string;
  /** 人话标签，日志里看（「昨天 06:00-08:59」）。 */
  label: string;
}

/** 时段 → 小时闭区间（原版 AskQuestionTime.hours）。 */
const PART_START: number[] = [0, 0, 6, 6, 11, 12, 17, 18, 18, 23];
const PART_END: number[] = [5, 2, 8, 11, 13, 17, 18, 23, 23, 23];
const PARTS: string[] = ['凌晨', '半夜', '早上', '上午', '中午', '下午', '傍晚', '晚上', '夜里', '深夜'];
const WD: string = '一二三四五六日天';

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayStartOf(y: number, mo: number, d: number): number {
  return new Date(y, mo, d).getTime();
}

function addDays(ms: number, n: number): number {
  const d: Date = new Date(ms);
  return new Date(d.getFullYear(), d.getMonth(), d.getDate() + n).getTime();
}

function startOfDay(ms: number): number {
  const d: Date = new Date(ms);
  return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
}

function dayLabelOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getMonth() + 1}-${pad2(d.getDate())}`;
}

/** 中文数字（原版 numeral 的子集：0–99，够「最近三天」「十一点」用）。 */
export function cnNum(text: string): number {
  if (/^[0-9]+$/.test(text)) {
    return parseInt(text, 10);
  }
  const s: string = text.replace(/两/g, '二').replace(/〇/g, '零');
  const map: string = '零一二三四五六七八九';
  const isDigits: boolean = s.length > 0 && s.split('').every((c: string): boolean => map.indexOf(c) >= 0);
  if (s.indexOf('十') < 0) {
    if (!isDigits) {
      return -1;
    }
    let v: number = 0;
    for (let i = 0; i < s.length; i++) {
      v = v * 10 + map.indexOf(s.charAt(i));
    }
    return v;
  }
  const parts: string[] = s.split('十');
  if (parts.length !== 2) {
    return -1;
  }
  let ten: number = 1;
  if (parts[0] !== '') {
    if (parts[0].length !== 1 || map.indexOf(parts[0]) <= 0) {
      return -1;
    }
    ten = map.indexOf(parts[0]);
  }
  const one: number = parts[1] === '' ? 0 : map.indexOf(parts[1]);
  if (one < 0) {
    return -1;
  }
  return ten * 10 + one;
}

/** 日期词 → [起, 止) 两个日界（毫秒）。认不出返回空数组。 */
function datesOf(text: string, todayStart: number): number[] {
  const d: Date = new Date(todayStart);
  const y: number = d.getFullYear();
  const mo: number = d.getMonth();
  const dd: number = d.getDate();
  const dow: number = (d.getDay() + 6) % 7; // 周一 = 0
  const monday: number = addDays(todayStart, -dow);

  if (text === '上周' || text === '本周' || text === '这周') {
    const start: number = text === '上周' ? addDays(monday, -7) : monday;
    return [start, addDays(start, 7)];
  }
  // 周X / 上周X / 本周X / 这周X
  const wm = text.match(/^(上周|本周|这周|周)([一二三四五六日天])$/);
  if (wm !== null) {
    const idx: number = WD.indexOf(wm[2]);
    let start: number = addDays(monday, idx);
    if (wm[1] === '上周') {
      start = addDays(start, -7);
    }
    return [start, addDays(start, 1)];
  }
  if (text === '这个月' || text === '本月' || text === '上个月' || text === '上月') {
    const first: number = new Date(y, mo, 1).getTime();
    if (text === '上个月' || text === '上月') {
      return [new Date(y, mo - 1, 1).getTime(), first];
    }
    return [first, new Date(y, mo + 1, 1).getTime()];
  }
  const recent = text.match(/^(?:最近|近)([0-9一二三四五六七八九十]+)(天|周)$/);
  if (recent !== null) {
    const n: number = cnNum(recent[1]);
    if (n <= 0) {
      return [];
    }
    const days: number = n * (recent[2] === '周' ? 7 : 1);
    return [addDays(todayStart, 1 - days), addDays(todayStart, 1)];
  }
  if (text === '大前天') {
    return [addDays(todayStart, -3), addDays(todayStart, -2)];
  }
  if (text === '前天') {
    return [addDays(todayStart, -2), addDays(todayStart, -1)];
  }
  if (text === '昨天') {
    return [addDays(todayStart, -1), todayStart];
  }
  if (text === '今天') {
    return [todayStart, addDays(todayStart, 1)];
  }
  // 2026-12-15 / 2026年12月15日 / 12月15日 / 12/15
  const iso = text.match(/^([0-9]{4})-([0-9]{2})-([0-9]{2})$/);
  if (iso !== null) {
    const s: number = dayStartOf(parseInt(iso[1], 10), parseInt(iso[2], 10) - 1, parseInt(iso[3], 10));
    return [s, addDays(s, 1)];
  }
  const cn = text.match(/^(?:([0-9]{4})年)?([0-9]{1,2})月([0-9]{1,2})[日号]$/);
  if (cn !== null) {
    const yy: number = cn[1] !== undefined ? parseInt(cn[1], 10) : y;
    const s: number = dayStartOf(yy, parseInt(cn[2], 10) - 1, parseInt(cn[3], 10));
    return [s, addDays(s, 1)];
  }
  const short = text.match(/^([0-9]{1,2})\/([0-9]{1,2})$/);
  if (short !== null) {
    const s: number = dayStartOf(y, parseInt(short[1], 10) - 1, parseInt(short[2], 10));
    return [s, addDays(s, 1)];
  }
  return [];
}

/** 时段 + 钟点 → 当天分钟区间 [a, b]（a 可能 >1440，表示落到了次日）。 */
function minutesOf(part: string, clock: string): number[] {
  let spanA: number = 0;
  let spanB: number = 23 * 60 + 59;
  const pi: number = PARTS.indexOf(part);
  if (pi >= 0) {
    spanA = PART_START[pi] * 60;
    spanB = PART_END[pi] * 60 + 59;
  }
  if (clock === '') {
    return [spanA, spanB];
  }
  const cm = clock.match(/^([0-9零〇一二两三四五六七八九十]{1,3})(?:点|时|[:：])?(半|([0-9零〇一二两三四五六七八九十]{1,3})分?)?(多|左右|前后)?$/);
  if (cm === null) {
    return [];
  }
  let hour: number = cnNum(cm[1]);
  if (hour < 0 || hour > 24) {
    return [];
  }
  let minute: number = 0;
  if (cm[2] !== undefined && cm[2] === '半') {
    minute = 30;
  } else if (cm[3] !== undefined) {
    minute = cnNum(cm[3]);
    if (minute < 0 || minute > 59) {
      return [];
    }
  }
  if (hour === 12 && (part === '晚上' || part === '夜里' || part === '深夜')) {
    hour = 24;
  } else if (hour === 12 && (part === '凌晨' || part === '半夜')) {
    hour = 0;
  } else if (hour >= 1 && hour <= 11 && (spanA >= 12 * 60 || (part === '中午' && (hour === 1 || hour === 2)))) {
    hour = hour + 12;
  }
  const center: number = hour * 60 + minute;
  if (hour === 24) {
    // 24 点 = 次日 0 点；「多」到次日 0 点 59 分。
    if (cm[4] === '多') {
      return [center, center + 59];
    }
    if (cm[4] === '左右' || cm[4] === '前后') {
      return [center - 5, center + 5];
    }
    return [center, center];
  }
  if (cm[4] === '多') {
    return [center, hour * 60 + 59];
  }
  if (cm[4] === '左右' || cm[4] === '前后') {
    return [center - 5, center + 5];
  }
  return [center, center];
}

/** 从某天 0 点起算 offset 分钟（可跨天），返回时间戳。 */
function atMinute(dayStart: number, offset: number): number {
  if (offset >= 0 && offset < 1440) {
    return dayStart + offset * 60000;
  }
  return addDays(dayStart, Math.floor(offset / 1440)) + (offset % 1440 + 1440) % 1440 * 60000;
}

const DATE_RE: string = '(?:昨晚|大前天|前天|昨天|今天|上周[一二三四五六日天]|本周[一二三四五六日天]|' +
  '这周[一二三四五六日天]|周[一二三四五六日天]|上周|本周|这周|这个月|本月|上个月|上月|' +
  '(?:最近|近)[0-9一二三四五六七八九十]+(?:天|周)|[0-9]{4}-[0-9]{2}-[0-9]{2}|' +
  '(?:[0-9]{4}年)?[0-9]{1,2}月[0-9]{1,2}[日号]|[0-9]{1,2}\\/[0-9]{1,2})';
const PART_RE: string = '(?:凌晨|半夜|早上|上午|中午|下午|傍晚|晚上|夜里|深夜)';
const CLOCK_RE: string = '(?:[0-9零〇一二两三四五六七八九十]{1,3}(?:点|时)(?:半|[0-9零〇一二两三四五六七八九十]{1,3}分?)?' +
  '|[0-9]{1,2}[:：][0-9]{2})(?:多|左右|前后)?';

/**
 * 一次扫描：日期[的][时段][钟点] / [时段][钟点] / [钟点] 三种形态。
 * 命中段从 rest 里剔掉（原版 remaining 的做法）。
 */
export class AskTime {
  /**
   * 一场睡眠算「哪一个晚上」（原版口径 night = 醒来日 - 1）。
   * 中午 12 点前开始的那场算前一天晚上——过了零点才睡也算前一晚；
   * 12 点之后开始的算当天晚上。返回 YYYY-MM-DD。
   */
  static nightOf(startMs: number): string {
    const d: Date = new Date(startMs);
    let base: number = startMs;
    if (d.getHours() < 12) {
      base = addDays(startMs, -1);
    }
    const b: Date = new Date(base);
    return `${b.getFullYear()}-${pad2(b.getMonth() + 1)}-${pad2(b.getDate())}`;
  }

  static parse(q: string, now: number): AskTimeParsed {
    const todayStart: number = startOfDay(now);
    // 原版 withinPeriod：「昨天哪天早上」先规整成「昨天早上」，否则日期后面的时段认不出来。
    const qn: string = q.replace(
      new RegExp(`(${DATE_RE})(?:里|内|中)?[，,、\\s]*(?:哪天|哪一天|每天|每日|的)(${PART_RE})`, 'g'),
      '$1$2');
    const wins: AskWin[] = [];
    const labels: string[] = [];
    let rest: string = qn;
    let anyDate: boolean = false;

    const re = new RegExp(`(${DATE_RE})(?:的)?\\s*(${PART_RE})?\\s*(${CLOCK_RE})?`, 'g');
    const consumed: string[] = [];
    let m = re.exec(qn);
    while (m !== null) {
      const dateText: string = m[1] !== undefined ? m[1] : '';
      const part: string = m[2] !== undefined ? m[2] : '';
      const clock: string = m[3] !== undefined ? m[3] : '';
      const mi: number = m.index !== undefined ? m.index : 0;
      // 「周末之前」这类误判：日期后紧跟「次/个/件…」说明是量词，不是星期几。
      const after: string = qn.substring(mi + m[0].length);
      const isWeekday: boolean = /^(周|上周|本周|这周)[一二三四五六日天]$/.test(dateText);
      if (isWeekday && /^\s*(次|个|件|份|种|项|条|小时|分钟)/.test(after)) {
        m = re.exec(q);
        continue;
      }
      let baseDate: string = dateText;
      let partUse: string = part;
      if (dateText === '昨晚') {
        baseDate = '昨天';
        partUse = '晚上';
      }
      const dr: number[] = datesOf(baseDate, todayStart);
      if (dr.length !== 2) {
        m = re.exec(q);
        continue;
      }
      let span: number[] = minutesOf(partUse, clock);
      if (span.length !== 2) {
        m = re.exec(q);
        continue;
      }
      // 「3点到5点」「3点到50分」：上界换成后面那一段（原版 connectors 合并 + minuteEnd）。
      let tail: number = mi + m[0].length;
      const endMatch = qn.substring(tail).match(
        /^\s*(?:到|至|[-～~])\s*([0-9零〇一二两三四五六七八九十]{1,3})(点|时|[:：])?(半)?(分)?/);
      if (clock !== '' && endMatch !== null) {
        const num: number = cnNum(endMatch[1]);
        const hasHourMark: boolean = endMatch[2] !== undefined;
        const isHalf: boolean = endMatch[3] !== undefined;
        let endMin: number = -1;
        if (num >= 0 && !hasHourMark && !isHalf && endMatch[4] !== undefined) {
          // 「3点到50分」= 3:00 到 3:50（原版 span.first..span.first - span.first%60 + minute）。
          if (num >= span[0] % 60 && num <= 59) {
            endMin = span[0] - span[0] % 60 + num;
          }
        } else if (num >= 0 && (hasHourMark || isHalf)) {
          let h: number = num;
          if (h < 12 && span[0] >= 12 * 60) {
            h = h + 12;
          }
          endMin = h * 60 + (isHalf ? 30 : 0);
        }
        if (endMin >= span[0]) {
          span = [span[0], endMin];
          tail = tail + endMatch[0].length;
        }
      }
      const firstDay: number = dr[0];
      const lastDay: number = addDays(dr[1], -1);
      const from: number = atMinute(firstDay, span[0]);
      const to: number = atMinute(lastDay, span[1]);
      wins.push({ from: from, to: to > from ? to : from + 60000, days: 0 });
      labels.push(`${dayLabelOf(firstDay)} ${pad2(Math.floor(span[0] % 1440 / 60))}:${pad2(span[0] % 60)}`);
      consumed.push(qn.substring(mi, tail));
      anyDate = true;
      re.lastIndex = tail;
      m = re.exec(qn);
    }

    // 没有日期但有「时段/钟点」（「早上10点干了什么」）：按今天算。
    if (!anyDate) {
      const re2 = new RegExp(`(${PART_RE})?\\s*(${CLOCK_RE})`, 'g');
      let m2 = re2.exec(qn);
      while (m2 !== null) {
        const part: string = m2[1] !== undefined ? m2[1] : '';
        const clock: string = m2[2] !== undefined ? m2[2] : '';
        if (part === '' && clock === '') {
          m2 = re2.exec(qn);
          continue;
        }
        const span: number[] = minutesOf(part, clock);
        if (span.length === 2) {
          const from: number = atMinute(todayStart, span[0]);
          const to: number = atMinute(todayStart, span[1]);
          wins.push({ from: from, to: to > from ? to : from + 60000, days: 0 });
          labels.push(`今天 ${pad2(Math.floor(span[0] % 1440 / 60))}:${pad2(span[0] % 60)}`);
          consumed.push(m2[0]);
        }
        m2 = re2.exec(qn);
      }
    }

    // 把命中的词从 rest 里剔掉（同段只剔一次，避免"昨天"被剔两遍影响位置）。
    for (let i = 0; i < consumed.length; i++) {
      const c: string = consumed[i];
      if (c !== '' && rest.indexOf(c) >= 0) {
        rest = rest.replace(c, ' ');
      }
    }

    // 合并重叠/相邻窗口（原版 sortedBy + merge）。
    wins.sort((a: AskWin, b: AskWin): number => a.from - b.from);
    const merged: AskWin[] = [];
    for (let i = 0; i < wins.length; i++) {
      const w: AskWin = wins[i];
      if (merged.length === 0) {
        merged.push(w);
        continue;
      }
      const last: AskWin = merged[merged.length - 1];
      if (w.from <= last.to) {
        if (w.to > last.to) {
          last.to = w.to;
        }
      } else {
        merged.push(w);
      }
    }
    for (let i = 0; i < merged.length; i++) {
      merged[i].days = Math.max(1, Math.round((merged[i].to - merged[i].from) / 86400000));
    }
    if (merged.length > 0) {
      log('ask_time', `${q.length}:${merged.length}:${labels.join('|')}`);
    }
    return { wins: merged, rest: rest, label: labels.join('|') };
  }

  /** 时间戳是否落在任一窗口里；窗口为空表示不限时间 → 恒 true。 */
  static inWins(wins: AskWin[], ms: number): boolean {
    if (wins.length === 0) {
      return true;
    }
    for (let i = 0; i < wins.length; i++) {
      if (ms >= wins[i].from && ms < wins[i].to) {
        return true;
      }
    }
    return false;
  }

  /**
   * 一段 [from, to) 是否与任一窗口重叠。
   * 时间窗精确到分钟后，原话/事件/专题必须按条目时间过滤：第 41 组真机第一版只按「哪一天」过滤，
   * 问「昨天早上」却答出 22:32 的原话（那天整天都被算进去了），所以补这个。
   */
  static overlaps(wins: AskWin[], from: number, to: number): boolean {
    if (wins.length === 0) {
      return true;
    }
    const end: number = to > from ? to : from + 60000;
    for (let i = 0; i < wins.length; i++) {
      if (from < wins[i].to && end > wins[i].from) {
        return true;
      }
    }
    return false;
  }

  /** 窗口覆盖到的自然日列表（最多 limit 天，按时间正序）。 */
  static daysOf(wins: AskWin[], limit: number): string[] {
    const out: string[] = [];
    for (let i = 0; i < wins.length && out.length < limit; i++) {
      let cur: number = startOfDay(wins[i].from);
      const end: number = wins[i].to;
      while (cur < end && out.length < limit) {
        const d: Date = new Date(cur);
        out.push(`${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`);
        cur = addDays(cur, 1);
      }
    }
    return out;
  }
}
