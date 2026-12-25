/**
 * 停录时段（免打扰规则）——对齐原版 QuietRules.kt / QuietScheduleContract.kt。
 *
 * 口径（照原版，不自创）：
 * 1. 一条规则 = 名字 + 起止分钟 + 星期集合 + 开关；`endMinute <= startMinute` 表示跨午夜，
 *    星期按**开始那天**算；`startMinute === endMinute` 就是全天。
 * 2. 先按天展开成区间、再合并重叠/相接的段，然后才判边界——不能逐条规则分别判，
 *    否则「23:00–07:00 睡眠」和「00:00–06:00 周末」相邻那晚会判错。
 * 3. 首次安装预置一条 id=sleep 的「睡眠 23:00–07:00」，**默认关闭**：鸿蒙版是整夜录音做
 *    睡眠分析的，默认开停录会直接废掉夜间能力。
 * 4. 时段内手动开始录音 = 只跳过本段（原版「现在恢复」同义），本段结束后照旧停录。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 一天里的分钟数 0..1439 */
export interface QuietRule {
  id: string;
  name: string;
  startMinute: number;
  endMinute: number;
  /** bit0=周一 … bit6=周日，127 = 每天 */
  days: number;
  enabled: boolean;
}

/** 当前正处在的停录时段 */
export interface QuietWindow {
  rule: QuietRule;
  /** 这一段结束、自动恢复录音的时间（毫秒时间戳） */
  endsAt: number;
}

interface QuietSpan {
  start: number;
  end: number;
  rule: QuietRule;
}

interface QuietFile {
  rules: QuietRule[];
  overrideUntil: number;
}

const DAY_MS: number = 24 * 3600 * 1000;
const FILE_NAME: string = 'quiet.json';
/** 7 天都选 */
export const ALL_DAYS: number = 0x7f;
export const WORKDAYS: number = 0x1f;
export const WEEKEND: number = 0x60;
/** 周期内没有间隙时，下一次离开边界不存在，用这个值表示"不会自动恢复" */
const NO_END: number = 8640000000000000;

export class Quiet {
  static readonly SLEEP_ID: string = 'sleep';
  /** 卡 331：预置停录时段名。旧名「睡眠」容易和夜间睡眠记录混淆，0.8.11 起改「夜间停录」。 */
  static readonly SLEEP_NAME: string = '夜间停录';
  /** 旧版本预置名，仅用于一次性迁移；用户自己起的同名规则若 id 不是 sleep 则不动。 */
  private static readonly LEGACY_SLEEP_NAME: string = '睡眠';

  private static rules: QuietRule[] = [];
  private static overrideUntil: number = 0;
  private static loaded: boolean = false;
  private static path: string = '';

  static defaultRules(): QuietRule[] {
    const sleep: QuietRule = {
      id: Quiet.SLEEP_ID, name: Quiet.SLEEP_NAME, startMinute: 23 * 60, endMinute: 7 * 60,
      days: ALL_DAYS, enabled: false
    };
    return [sleep];
  }

  /**
   * 卡 331 改名迁移：只把内置 sleep 项仍叫旧默认名「睡眠」的改成「夜间停录」；
   * 用户自定义过的名字（哪怕 id=sleep 但已不是旧名）一律保留。对齐 AndroidQuietSchedule。
   */
  static migrateLegacyNames(rules: QuietRule[]): QuietRule[] {
    for (let i = 0; i < rules.length; i++) {
      if (rules[i].id === Quiet.SLEEP_ID && rules[i].name === Quiet.LEGACY_SLEEP_NAME) {
        rules[i].name = Quiet.SLEEP_NAME;
      }
    }
    return rules;
  }

  static load(ctx: common.Context): void {
    Quiet.path = `${ctx.filesDir}/${FILE_NAME}`;
    Quiet.rules = Quiet.defaultRules();
    Quiet.overrideUntil = 0;
    Quiet.loaded = true;
    if (!fileIo.accessSync(Quiet.path)) {
      return;
    }
    try {
      const txt: string = Quiet.readText(Quiet.path);
      if (txt.trim() === '') {
        return;
      }
      const data: QuietFile = JSON.parse(txt) as QuietFile;
      const list: QuietRule[] = data.rules !== undefined && data.rules !== null ? data.rules : [];
      const cleaned: QuietRule[] = [];
      for (let i = 0; i < list.length; i++) {
        const r: QuietRule | null = Quiet.clean(list[i]);
        if (r !== null) {
          cleaned.push(r);
        }
      }
      if (cleaned.length > 0) {
        Quiet.rules = Quiet.migrateLegacyNames(cleaned);
      }
      Quiet.overrideUntil = typeof data.overrideUntil === 'number' ? data.overrideUntil : 0;
      log('quiet_loaded', `${Quiet.rules.length}:${Quiet.overrideUntil}`);
    } catch (e) {
      // 文件坏了就回到默认（一条关闭的睡眠），不带着半截规则跑
      log('quiet_load_error', `${e}`);
      Quiet.rules = Quiet.defaultRules();
      Quiet.overrideUntil = 0;
    }
  }

  static loadedOk(): boolean {
    return Quiet.loaded;
  }

  static all(): QuietRule[] {
    return Quiet.rules;
  }

  static byId(id: string): QuietRule | null {
    for (let i = 0; i < Quiet.rules.length; i++) {
      if (Quiet.rules[i].id === id) {
        return Quiet.rules[i];
      }
    }
    return null;
  }

  /** 按 id 新增或替换，立刻落盘并重判当前是否该停录 */
  static save(ctx: common.Context, rule: QuietRule): void {
    const clean: QuietRule | null = Quiet.clean(rule);
    if (clean === null) {
      return;
    }
    let hit: boolean = false;
    for (let i = 0; i < Quiet.rules.length; i++) {
      if (Quiet.rules[i].id === clean.id) {
        Quiet.rules[i] = clean;
        hit = true;
        break;
      }
    }
    if (!hit) {
      Quiet.rules.push(clean);
    }
    // 规则内容变了，之前的"本段跳过"可能已经不成立
    Quiet.overrideUntil = 0;
    Quiet.persist(ctx);
    log('quiet_save', `${clean.id}:${clean.enabled ? 1 : 0}:${clean.startMinute}-${clean.endMinute}:${clean.days}`);
  }

  static remove(ctx: common.Context, id: string): void {
    const next: QuietRule[] = [];
    for (let i = 0; i < Quiet.rules.length; i++) {
      if (Quiet.rules[i].id !== id) {
        next.push(Quiet.rules[i]);
      }
    }
    Quiet.rules = next;
    Quiet.overrideUntil = 0;
    Quiet.persist(ctx);
    log('quiet_remove', id);
  }

  /** 时段内用户点了"现在开始录音"：只跳过当前这一段 */
  static skipCurrent(ctx: common.Context, now: number): void {
    const w: QuietWindow | null = Quiet.windowAt(Quiet.rules, now);
    if (w === null) {
      return;
    }
    Quiet.overrideUntil = w.endsAt;
    Quiet.persist(ctx);
    log('quiet_skip_current', `${w.rule.id}:${w.endsAt}`);
  }

  private static persist(ctx: common.Context): void {
    if (Quiet.path === '') {
      Quiet.path = `${ctx.filesDir}/${FILE_NAME}`;
    }
    const data: QuietFile = { rules: Quiet.rules, overrideUntil: Quiet.overrideUntil };
    try {
      Quiet.writeText(Quiet.path, JSON.stringify(data));
    } catch (e) {
      log('quiet_persist_error', `${e}`);
    }
  }

  // ---- 判定 ----

  /** 当前生效的停录段；不在任何启用时段、或本段已被手动跳过，返回 null */
  static active(now: number): QuietWindow | null {
    const w: QuietWindow | null = Quiet.windowAt(Quiet.rules, now);
    if (w === null) {
      return null;
    }
    if (Quiet.overrideUntil > 0 && Quiet.overrideUntil >= w.endsAt) {
      return null;
    }
    return w;
  }

  /** 客观是否落在某条启用时段的窗口里（**不看**手动跳过）：用于区分“到点出窗”和“本段被跳过” */
  static inWindow(now: number): boolean {
    return Quiet.windowAt(Quiet.rules, now) !== null;
  }

  static windowAt(rules: QuietRule[], now: number): QuietWindow | null {
    const spans: QuietSpan[] = Quiet.spansAround(rules, now);
    for (let i = 0; i < spans.length; i++) {
      if (now >= spans[i].start && now < spans[i].end) {
        return { rule: spans[i].rule, endsAt: spans[i].end };
      }
    }
    return null;
  }

  /** 下一次状态变化（开始停录或恢复录音）的时间戳；没有规则时返回 0 */
  static nextChange(now: number): number {
    const spans: QuietSpan[] = Quiet.spansAround(Quiet.rules, now);
    for (let i = 0; i < spans.length; i++) {
      const s: QuietSpan = spans[i];
      if (now < s.start) {
        return s.start;
      }
      if (now < s.end) {
        return s.end >= NO_END ? 0 : s.end;
      }
    }
    return 0;
  }

  /** 取 now 前后各一段范围的合并区间（原版 -8/+15 天，够覆盖跨年夜与整周规则） */
  static spansAround(rules: QuietRule[], now: number): QuietSpan[] {
    const today: number = Quiet.dayStart(now);
    const first: number = Quiet.addDays(today, -8);
    const last: number = Quiet.addDays(today, 15);
    // 周期内无间隙（每天都停录且首尾相接）时，把 end 抬到 NO_END，避免算出假的恢复点
    const weekAgo: number = Quiet.addDays(today, -7);
    const weekAhead: number = Quiet.addDays(today, 8);
    const merged: QuietSpan[] = Quiet.spans(rules, first, last);
    for (let i = 0; i < merged.length; i++) {
      if (merged[i].start <= weekAgo && merged[i].end >= weekAhead) {
        merged[i].end = NO_END;
      }
    }
    return merged;
  }

  /** 展开 + 合并：星期按开始那天算，重叠/相接合成一段 */
  static spans(rules: QuietRule[], firstDay: number, lastDay: number): QuietSpan[] {
    const raw: QuietSpan[] = [];
    let day: number = firstDay;
    let guard: number = 0;
    while (day <= lastDay && guard < 400) {
      const idx: number = Quiet.dayIndex(day);
      for (let i = 0; i < rules.length; i++) {
        const r: QuietRule = rules[i];
        if (!r.enabled || (r.days & (1 << idx)) === 0) {
          continue;
        }
        const start: number = day + r.startMinute * 60000;
        const endDay: number = r.endMinute <= r.startMinute ? Quiet.addDays(day, 1) : day;
        const end: number = endDay + r.endMinute * 60000;
        if (end > start) {
          raw.push({ start: start, end: end, rule: r });
        }
      }
      day = Quiet.addDays(day, 1);
      guard += 1;
    }
    raw.sort((a: QuietSpan, b: QuietSpan) => a.start - b.start);
    const merged: QuietSpan[] = [];
    for (let i = 0; i < raw.length; i++) {
      const cur: QuietSpan = raw[i];
      const prev: QuietSpan | null = merged.length > 0 ? merged[merged.length - 1] : null;
      if (prev !== null && cur.start <= prev.end) {
        if (cur.end > prev.end) {
          prev.end = cur.end;
        }
      } else {
        merged.push({ start: cur.start, end: cur.end, rule: cur.rule });
      }
    }
    return merged;
  }

  /**
   * 恢复录音时只把"本来该录音"的缺口算漏录：扣掉计划停录段与手动暂停段。
   * 本机暂时没有"被杀漏录"统计，接口先就位，避免下次又各自写一套。
   */
  static recordingGaps(from: number, until: number, manualUntil: number): number[][] {
    const out: number[][] = [];
    let cursor: number = Math.max(from, manualUntil);
    if (cursor >= until) {
      return out;
    }
    const first: number = Quiet.addDays(Quiet.dayStart(cursor), -1);
    const last: number = Quiet.dayStart(until);
    const spans: QuietSpan[] = Quiet.spans(Quiet.rules, first, last);
    for (let i = 0; i < spans.length; i++) {
      const s: QuietSpan = spans[i];
      if (s.end <= cursor) {
        continue;
      }
      if (s.start > cursor) {
        out.push([cursor, Math.min(s.start, until)]);
      }
      cursor = Math.max(cursor, s.end);
      if (cursor >= until) {
        break;
      }
    }
    if (cursor < until) {
      out.push([cursor, until]);
    }
    return out;
  }

  // ---- 文案与时间工具 ----

  static dayStart(ms: number): number {
    const d: Date = new Date(ms);
    return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  }

  static addDays(ms: number, n: number): number {
    const d: Date = new Date(ms);
    return new Date(d.getFullYear(), d.getMonth(), d.getDate() + n).getTime();
  }

  /** 周一=0 … 周日=6（原版按 isoDayNumber 排） */
  static dayIndex(ms: number): number {
    return (new Date(ms).getDay() + 6) % 7;
  }

  static clock(ms: number): string {
    const d: Date = new Date(ms);
    const h: number = d.getHours();
    const m: number = d.getMinutes();
    return `${h < 10 ? '0' : ''}${h}:${m < 10 ? '0' : ''}${m}`;
  }

  static minuteClock(minute: number): string {
    const m: number = ((minute % 1440) + 1440) % 1440;
    const h: number = Math.floor(m / 60);
    const mm: number = m % 60;
    return `${h < 10 ? '0' : ''}${h}:${mm < 10 ? '0' : ''}${mm}`;
  }

  /** 「23:00 – 次日 07:00」；开始等于结束 = 全天 */
  static spanText(start: number, end: number): string {
    if (start === end) {
      return '全天';
    }
    const s: string = Quiet.minuteClock(start);
    const e: string = Quiet.minuteClock(end);
    return end < start ? `${s} – 次日 ${e}` : `${s} – ${e}`;
  }

  static durationText(start: number, end: number): string {
    const m: number = (((end - start) % 1440) + 1440) % 1440;
    if (m === 0) {
      return '全天';
    }
    if (m % 60 === 0) {
      return `${m / 60} 小时`;
    }
    if (m < 60) {
      return `${m} 分`;
    }
    return `${Math.floor(m / 60)} 小时 ${m % 60} 分`;
  }

  static dayNames(): string[] {
    return ['一', '二', '三', '四', '五', '六', '日'];
  }

  static daysText(days: number): string {
    if (days === ALL_DAYS) {
      return '每天';
    }
    if (days === WORKDAYS) {
      return '工作日';
    }
    if (days === WEEKEND) {
      return '周末';
    }
    const names: string[] = Quiet.dayNames();
    const picked: string[] = [];
    for (let i = 0; i < 7; i++) {
      if ((days & (1 << i)) !== 0) {
        picked.push(names[i]);
      }
    }
    return picked.length === 0 ? '不定' : `周${picked.join('、')}`;
  }

  static clean(raw: QuietRule): QuietRule | null {
    if (raw === null || raw === undefined) {
      return null;
    }
    const id: string = typeof raw.id === 'string' && raw.id !== '' ? raw.id : `q${Date.now()}`;
    const name: string = typeof raw.name === 'string' && raw.name.trim() !== '' ? raw.name.trim().slice(0, 8) : '停录';
    const start: number = Quiet.clampMinute(raw.startMinute);
    const end: number = Quiet.clampMinute(raw.endMinute);
    const days: number = typeof raw.days === 'number' && (raw.days & ALL_DAYS) !== 0 ? (raw.days & ALL_DAYS) : ALL_DAYS;
    return { id: id, name: name, startMinute: start, endMinute: end, days: days, enabled: raw.enabled === true };
  }

  private static clampMinute(v: number): number {
    if (typeof v !== 'number' || isNaN(v)) {
      return 0;
    }
    const n: number = Math.round(v);
    if (n < 0) {
      return 0;
    }
    return n > 1439 ? 1439 : n;
  }

  private static writeText(path: string, text: string): void {
    const f: fileIo.File = fileIo.openSync(path,
      fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
    fileIo.writeSync(f.fd, text);
    fileIo.closeSync(f);
  }

  private static readText(path: string): string {
    if (!fileIo.accessSync(path)) {
      return '';
    }
    // 必须按 UTF-8 解码：逐字节 String.fromCharCode 会把中文名解成乱码（ç ¡ç¢）
    return fileIo.readTextSync(path);
  }
}
