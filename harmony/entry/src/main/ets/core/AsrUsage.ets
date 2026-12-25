/**
 * #247 云端转写用量与费用估算（对齐原版 UsageViews.kt AsrUsageRow / AsrUsageCard / PriceSheet）：
 *  - 只记录真正走了云端（自建 / 豆包）并成功的转写；本地离线不花钱，不计入；
 *  - 落盘 files/asr_usage.jsonl（一行一条），不随备份/导出携带密钥；
 *  - 统计「今天 N 分钟 / 近 30 天 N 分钟」；有 input/output token（千问）优先显示 token，否则按单价估算；
 *  - 单价空 = 不显示估算，显示「设置单价后显示估算花费 ›」。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { AppFlags } from './Settings';

export interface AsrUsageRow {
  at: number;
  ms: number;
  day: string;
  source: string;
  model?: string;
  inputTokens?: number;
  outputTokens?: number;
}

export interface AsrUsageStats {
  todayMs: number;
  monthMs: number;
  todayTokens: number;
  monthTokens: number;
  monthInput: number;
  monthOutput: number;
  count: number;
}

export interface AsrPrice {
  promptPerMillion: number | null;
  completionPerMillion: number | null;
  asrPerHour: number | null;
}

function log(k: string, v: string | number): void {
  try {
    // 用量只记统计数字，不含任何密钥或文本。
    console.info(`[TAOSHENG] ${k}=${v}`);
  } catch (e) {
  }
}

function dayKey(ms: number): string {
  const d: Date = new Date(ms);
  const y: number = d.getFullYear();
  const m: number = d.getMonth() + 1;
  const da: number = d.getDate();
  return `${y}-${m < 10 ? '0' : ''}${m}-${da < 10 ? '0' : ''}${da}`;
}

function num(v: number | undefined): number {
  return v !== undefined && !isNaN(v) && isFinite(v) && v > 0 ? v : 0;
}

function parsePrice(s: string): number | null {
  const t: string = s.trim();
  if (t === '') {
    return null;
  }
  const n: number = Number(t);
  return isNaN(n) || !isFinite(n) || n < 0 ? null : n;
}

export class AsrUsage {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/asr_usage.jsonl`;
  }

  static record(ctx: common.Context, row: AsrUsageRow): boolean {
    try {
      const path: string = AsrUsage.path(ctx);
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.APPEND);
      fileIo.writeSync(f.fd, `${JSON.stringify(row)}\n`);
      fileIo.closeSync(f);
      log('asr_usage_record', `${row.source}:${row.ms}:${row.inputTokens !== undefined ? row.inputTokens : 0}`);
      return true;
    } catch (e) {
      log('asr_usage_write_error', 1);
      return false;
    }
  }

  static rows(ctx: common.Context): AsrUsageRow[] {
    const out: AsrUsageRow[] = [];
    try {
      const path: string = AsrUsage.path(ctx);
      if (!fileIo.accessSync(path)) {
        return out;
      }
      const st: fileIo.Stat = fileIo.statSync(path);
      if (st.size <= 0) {
        return out;
      }
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const n: number = fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf.slice(0, n)));
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const line: string = lines[i].trim();
        if (line === '') {
          continue;
        }
        try {
          const r: AsrUsageRow = JSON.parse(line) as AsrUsageRow;
          if (r !== null && r !== undefined && typeof r.at === 'number' && typeof r.ms === 'number') {
            out.push(r);
          }
        } catch (e) {
          // 坏行跳过，不影响其他统计。
        }
      }
    } catch (e) {
      log('asr_usage_read_error', 1);
    }
    return out;
  }

  /** 今天与近 30 天（含今天，按本地自然日）的分钟数/token 汇总。 */
  static stats(ctx: common.Context, now: number): AsrUsageStats {
    const rows: AsrUsageRow[] = AsrUsage.rows(ctx);
    const today: string = dayKey(now);
    const start: number = now - 30 * 86400000;
    const st: AsrUsageStats = {
      todayMs: 0, monthMs: 0, todayTokens: 0, monthTokens: 0, monthInput: 0, monthOutput: 0, count: 0,
    };
    for (let i = 0; i < rows.length; i++) {
      const r: AsrUsageRow = rows[i];
      if (r.at < start || r.at > now + 86400000) {
        continue;
      }
      const ms: number = num(r.ms);
      const inTok: number = num(r.inputTokens);
      const outTok: number = num(r.outputTokens);
      st.monthMs += ms;
      st.monthInput += inTok;
      st.monthOutput += outTok;
      st.monthTokens += inTok + outTok;
      st.count += 1;
      if (dayKey(r.at) === today) {
        st.todayMs += ms;
        st.todayTokens += inTok + outTok;
      }
    }
    return st;
  }

  /** 分钟向上取整（对齐原版 (ms + 59_999) / 60_000）。 */
  static minutes(ms: number): number {
    return Math.floor((ms + 59999) / 60000);
  }

  static tokensText(n: number): string {
    if (n >= 100000000) {
      return `${(n / 100000000).toFixed(1)} 亿`;
    }
    if (n >= 10000) {
      return `${(n / 10000).toFixed(1)} 万`;
    }
    return `${Math.floor(n)}`;
  }

  static price(): AsrPrice {
    return {
      promptPerMillion: parsePrice(AppFlags.pricePrompt),
      completionPerMillion: parsePrice(AppFlags.priceCompletion),
      asrPerHour: parsePrice(AppFlags.priceAsrHour),
    };
  }

  /** 原版 money()：自带“约”，不到 1 分钱单独说。 */
  static money(yuan: number): string {
    if (!isFinite(yuan) || yuan < 0) {
      return '';
    }
    if (yuan < 0.01) {
      return '不到 1 分钱';
    }
    return `约 ¥${yuan.toFixed(2)}`;
  }

  /** 状态卡里那行后缀：token 计费优先，其次 Agent Plan 套餐内，其次按小时单价估算。 */
  static costSuffix(st: AsrUsageStats, plan: boolean, price: AsrPrice): string {
    if (st.monthTokens > 0) {
      return ` · ${AsrUsage.tokensText(st.monthTokens)} token`;
    }
    if (plan) {
      return ' · 套餐内';
    }
    if (price.asrPerHour !== null) {
      return ` · ${AsrUsage.money(st.monthMs / 3600000 * price.asrPerHour)}`;
    }
    return '';
  }

  /** 状态卡一行文字：今天 N 分 · 近 30 天 N 分 [+ 费用]（无云端用量时返回空串）。 */
  static rowText(st: AsrUsageStats, plan: boolean, price: AsrPrice): string {
    if (st.monthMs <= 0 && st.monthTokens <= 0) {
      return '';
    }
    return `今天 ${AsrUsage.minutes(st.todayMs)} 分 · 近 30 天 ${AsrUsage.minutes(st.monthMs)} 分` +
      AsrUsage.costSuffix(st, plan, price);
  }
}
