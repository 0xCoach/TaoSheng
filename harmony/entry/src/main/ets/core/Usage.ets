/**
 * 整理用量统计（P7）。
 *
 * 原版有 `LlmBalance` 余额条，但它依赖各家非公开的计费接口，拿不到就只能编一个数字，
 * 那比不显示更糟。这里换成能拿到的事实：这个月整理了多少次、成了多少次、
 * 每次大概多慢、最近一次失败是什么原因。排障真正缺的是这些。
 *
 * 存储：files/usage/YYYY-MM.jsonl，一行一次调用，只追加不改写。
 * 为什么要落文件而不是只放内存：整理是常驻后台跑的，进程随时可能被杀，
 * 内存里的计数活不过一次回收；月度文件按月切，天然不会无限长。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 一次模型调用的结果。chars 是喂进去的原话字数，用来判断是不是批太大导致慢。 */
export interface UsageRow {
  at: number;
  provider: string;
  ok: boolean;
  ms: number;
  chars: number;
  events: number;
  items: number;
  failKind: string;
  /** #246 对齐原版 UsageViews：调用用途 + 模型返回的 token 用量（旧记录缺省）。 */
  purpose?: string;
  promptTokens?: number;
  completionTokens?: number;
}

/** 某一时间窗口的 token 用量（今天 / 本周 / 近 30 天）。 */
export interface UsageWindow {
  tokens: number;
  prompt: number;
  completion: number;
  calls: number;
  purposes: UsagePurpose[];
}

export interface UsagePurpose {
  name: string;
  tokens: number;
  calls: number;
}

export interface UsageStats {
  today: UsageWindow;
  week: UsageWindow;
  days30: UsageWindow;
  /** 近 30 天每日总 token（索引 0=29 天前，最后一个=今天），用于柱状图。 */
  last30: number[];
}

export interface ProviderUsage {
  name: string;
  ok: number;
  fail: number;
  avgMs: number;
  lastFail: string;
  lastFailAt: number;
}

export interface UsageSummary {
  month: string;
  total: number;
  ok: number;
  fail: number;
  avgMs: number;
  events: number;
  items: number;
  providers: ProviderUsage[];
  lastFail: string;
  lastFailAt: number;
  /** 每日调用数，索引 0 = 1 号。没有调用的日子是 0，用来画柱。 */
  daily: number[];
}

function monthKey(at: number): string {
  const d: Date = new Date(at);
  const m: number = d.getMonth() + 1;
  return `${d.getFullYear()}-${m < 10 ? '0' : ''}${m}`;
}

function usageDir(ctx: common.Context): string {
  return `${ctx.filesDir}/usage`;
}

function usagePath(ctx: common.Context, month: string): string {
  return `${usageDir(ctx)}/${month}.jsonl`;
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const n: number = fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf.slice(0, n)));
}

export class Usage {
  /** 追加一行；失败不影响主链路（统计不能反过来把整理搞崩）。 */
  static record(ctx: common.Context, row: UsageRow): void {
    try {
      const dir: string = usageDir(ctx);
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir);
      }
      const p: string = usagePath(ctx, monthKey(row.at));
      const f: fileIo.File = fileIo.openSync(p,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.APPEND);
      fileIo.writeSync(f.fd, `${JSON.stringify(row)}\n`);
      fileIo.closeSync(f);
    } catch (e) {
      log('usage_write_error', `${e}`);
    }
  }

  static readMonth(ctx: common.Context, at: number): UsageRow[] {
    const out: UsageRow[] = [];
    const p: string = usagePath(ctx, monthKey(at));
    try {
      if (!fileIo.accessSync(p)) {
        return out;
      }
      const text: string = readText(p);
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const line: string = lines[i].trim();
        if (line === '') {
          continue;
        }
        try {
          out.push(JSON.parse(line) as UsageRow);
        } catch (e) {
          // 半行（进程在写的时候被杀）跳过，不该让整月统计作废。
        }
      }
    } catch (e) {
      log('usage_read_error', `${e}`);
    }
    return out;
  }

  static summary(ctx: common.Context, at: number): UsageSummary {
    const rows: UsageRow[] = Usage.readMonth(ctx, at);
    const d: Date = new Date(at);
    const days: number = new Date(d.getFullYear(), d.getMonth() + 1, 0).getDate();
    const daily: number[] = [];
    for (let i = 0; i < days; i++) {
      daily.push(0);
    }
    const sum: UsageSummary = {
      month: monthKey(at), total: rows.length, ok: 0, fail: 0, avgMs: 0,
      events: 0, items: 0, providers: [], lastFail: '', lastFailAt: 0, daily: daily,
    };
    const names: string[] = [];
    const okN: number[] = [];
    const failN: number[] = [];
    const msSum: number[] = [];
    const failMsg: string[] = [];
    const failAt: number[] = [];
    let msAll: number = 0;
    for (let i = 0; i < rows.length; i++) {
      const r: UsageRow = rows[i];
      let idx: number = names.indexOf(r.provider);
      if (idx < 0) {
        names.push(r.provider);
        okN.push(0);
        failN.push(0);
        msSum.push(0);
        failMsg.push('');
        failAt.push(0);
        idx = names.length - 1;
      }
      const day: number = new Date(r.at).getDate();
      if (day >= 1 && day <= days) {
        daily[day - 1] = daily[day - 1] + 1;
      }
      msSum[idx] = msSum[idx] + r.ms;
      msAll += r.ms;
      if (r.ok) {
        sum.ok = sum.ok + 1;
        okN[idx] = okN[idx] + 1;
        sum.events = sum.events + r.events;
        sum.items = sum.items + r.items;
      } else {
        sum.fail = sum.fail + 1;
        failN[idx] = failN[idx] + 1;
        failMsg[idx] = r.failKind;
        failAt[idx] = r.at;
        if (r.at >= sum.lastFailAt) {
          sum.lastFailAt = r.at;
          sum.lastFail = `${r.provider} · ${Usage.failText(r.failKind)}`;
        }
      }
    }
    sum.avgMs = rows.length > 0 ? Math.round(msAll / rows.length) : 0;
    for (let i = 0; i < names.length; i++) {
      const n: number = okN[i] + failN[i];
      sum.providers.push({
        name: names[i], ok: okN[i], fail: failN[i],
        avgMs: n > 0 ? Math.round(msSum[i] / n) : 0,
        lastFail: failMsg[i], lastFailAt: failAt[i],
      });
    }
    return sum;
  }

  static failText(kind: string): string {
    if (kind === 'quota') {
      return '额度用尽';
    }
    if (kind === 'format') {
      return '返回格式不对';
    }
    if (kind === 'net') {
      return '网络不通';
    }
    if (kind === 'auth') {
      return 'Key 无效';
    }
    if (kind === 'timeout') {
      return '超时';
    }
    return kind === '' ? '未知' : kind;
  }

  /** 某一天的调用数，用于“今天整理了几次”这种即时展示。 */
  static today(ctx: common.Context): number {
    const now: number = Date.now();
    const rows: UsageRow[] = Usage.readMonth(ctx, now);
    const d: number = new Date(now).getDate();
    let n: number = 0;
    for (let i = 0; i < rows.length; i++) {
      if (new Date(rows[i].at).getDate() === d) {
        n = n + 1;
      }
    }
    return n;
  }

  private static dayStart(ms: number): number {
    const d: Date = new Date(ms);
    d.setHours(0, 0, 0, 0);
    return d.getTime();
  }

  /** 跨月读取 [start, end] 内的全部调用记录（旧 jsonl 行自然兼容，缺省字段按 0/整理）。 */
  private static rowsBetween(ctx: common.Context, start: number, end: number): UsageRow[] {
    const out: UsageRow[] = [];
    const sd: Date = new Date(start);
    const ed: Date = new Date(end);
    let k: number = sd.getFullYear() * 12 + sd.getMonth();
    const last: number = ed.getFullYear() * 12 + ed.getMonth();
    while (k <= last) {
      const y: number = Math.floor(k / 12);
      const m: number = k % 12;
      const rows: UsageRow[] = Usage.readMonth(ctx, new Date(y, m, 1, 12, 0, 0).getTime());
      for (let i = 0; i < rows.length; i++) {
        const r: UsageRow = rows[i];
        if (r.at >= start && r.at <= end) {
          out.push(r);
        }
      }
      k++;
    }
    return out;
  }

  private static windowOf(rows: UsageRow[], start: number, end: number): UsageWindow {
    const win: UsageWindow = { tokens: 0, prompt: 0, completion: 0, calls: 0, purposes: [] };
    const order: string[] = Usage.purposeOrder();
    const names: string[] = [];
    const tk: number[] = [];
    const cs: number[] = [];
    for (let i = 0; i < rows.length; i++) {
      const r: UsageRow = rows[i];
      if (r.at < start || r.at > end) {
        continue;
      }
      win.calls = win.calls + 1;
      const pt: number = Usage.num(r.promptTokens);
      const ct: number = Usage.num(r.completionTokens);
      const total: number = pt + ct;
      win.prompt = win.prompt + pt;
      win.completion = win.completion + ct;
      win.tokens = win.tokens + total;
      const name: string = r.purpose !== undefined && r.purpose !== '' ? r.purpose : '整理';
      let idx: number = names.indexOf(name);
      if (idx < 0) {
        names.push(name);
        tk.push(0);
        cs.push(0);
        idx = names.length - 1;
      }
      tk[idx] = tk[idx] + total;
      cs[idx] = cs[idx] + 1;
    }
    for (let i = 0; i < order.length; i++) {
      const idx: number = names.indexOf(order[i]);
      if (idx >= 0 && tk[idx] > 0) {
        win.purposes.push({ name: order[i], tokens: tk[idx], calls: cs[idx] });
      }
    }
    for (let i = 0; i < names.length; i++) {
      if (!order.includes(names[i]) && tk[i] > 0) {
        win.purposes.push({ name: names[i], tokens: tk[i], calls: cs[i] });
      }
    }
    return win;
  }

  static num(v: number | undefined): number {
    if (v === undefined) {
      return 0;
    }
    const n: number = Number(v);
    return Number.isFinite(n) && n > 0 ? Math.floor(n) : 0;
  }

  static purposeOrder(): string[] {
    return ['整理', '问问', '回顾', '技能', '草稿', '寻物', '其他'];
  }

  /** 原版 UsageViews 配色。 */
  static purposeColor(name: string): string {
    if (name === '整理') {
      return '#F07B2E';
    }
    if (name === '问问') {
      return '#4F86C6';
    }
    if (name === '回顾') {
      return '#C8624A';
    }
    if (name === '技能') {
      return '#6E5FA6';
    }
    if (name === '草稿') {
      return '#3F8F6F';
    }
    if (name === '寻物') {
      return '#3A8FB7';
    }
    return '#B0A89E';
  }

  /** 今天 / 本周（周一起）/ 近 30 天 token 统计与 30 天每日柱。 */
  static stats(ctx: common.Context, now: number): UsageStats {
    const todayStart: number = Usage.dayStart(now);
    const weekDay: number = (new Date(now).getDay() + 6) % 7;
    const weekStart: number = todayStart - weekDay * 86400000;
    const start30: number = todayStart - 29 * 86400000;
    const rows: UsageRow[] = Usage.rowsBetween(ctx, start30, now);
    const last30: number[] = [];
    for (let i = 0; i < 30; i++) {
      last30.push(0);
    }
    for (let i = 0; i < rows.length; i++) {
      const r: UsageRow = rows[i];
      const idx: number = Math.floor((Usage.dayStart(r.at) - start30) / 86400000);
      if (idx >= 0 && idx < 30) {
        last30[idx] = last30[idx] + Usage.num(r.promptTokens) + Usage.num(r.completionTokens);
      }
    }
    return {
      today: Usage.windowOf(rows, todayStart, now),
      week: Usage.windowOf(rows, weekStart, now),
      days30: Usage.windowOf(rows, start30, now),
      last30: last30,
    };
  }

  /** 对齐原版 tokensText：≥1 亿 / ≥1 万保留一位小数，否则整数。 */
  static tokensText(n: number): string {
    const v: number = Usage.num(n);
    if (v >= 100000000) {
      return `${(v / 100000000).toFixed(1)} 亿`;
    }
    if (v >= 10000) {
      return `${(v / 10000).toFixed(1)} 万`;
    }
    return `${v}`;
  }
}
