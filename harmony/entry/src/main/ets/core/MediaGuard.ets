/**
 * 外放媒体闸门（2026-12-12 新增）。
 *
 * 为什么要有这一层：
 *  - 12-12 白天，电视节目和手机播客被当成屋里的人，整段转写进了“闲聊”，
 *    还被抽成记忆条目（“录音用于记录真实世界的上下文…”这种节目里的金句）；
 *  - 同一批音频还进了声纹档案：当天唯一成型的档案累积 1900 秒，主体是播客播音腔，
 *    于是判人全错、全天只有 1.1% 的行有名字。
 *  根因不是阈值，是整条链路不知道“这段声音不是屋里的人说的”。
 *
 * 判据来自物理差别，不靠语义猜（语义判断在整理时做，已经晚了）：
 *  - 面对面说话是“短句往来”：VAD 按呼吸/停顿切，中位句长 3–5 秒，
 *    ≤3 秒的短应声占 25% 以上（12-12 晚饭实测 4.4–4.7s / 25–35%）；
 *  - 电视、播客、短视频是“整段连播”：几乎没有换气停顿，
 *    中位句长 12–21 秒，≤3 秒的短句只占 9–15%（12-12 实测 13.0–20.9s / 0–15%）。
 *  另外，若窗口里多数行已经被判成“我”，说明是本人在长时间独白，不算媒体。
 *
 * 只做“标记 + 下游排除”，不删音频、不删转写：媒体段仍可回看，
 * 但整理、记忆、待办、声纹档案、夜间人声统计都不再消费它。
 */
import { TranscriptRow } from './SegmentStore';

export interface MediaRange {
  from: number;
  to: number;
  rows: number;
  why: string;
}

export class MediaGuard {
  /** 判定窗口：连续 15 分钟。短于这个长度无法体现“整段连播”。 */
  static readonly WINDOW_MS: number = 15 * 60 * 1000;
  /** 窗口里至少这么多行才判，避免两三句独白被误伤。 */
  static readonly MIN_ROWS: number = 10;
  /** 中位句长 ≥10s：对话做不到，连播随便就过。 */
  static readonly MED_DUR: number = 10000;
  /** ≤3 秒的短句占比 ≤15%：对话里“嗯/对/走吧”这类应声会顶穿这个比例。 */
  static readonly SHORT_RATIO: number = 0.15;
  /** 相邻行间隔中位数 ≤4s：连播几乎无缝，对话按轮次留白。 */
  static readonly GAP_MED: number = 4000;
  /** 两个命中窗口间隔 ≤2 分钟就合成一段，避免同一档节目被切碎。 */
  static readonly MERGE_GAP: number = 120000;
  /**
   * 补洞（v2）：判定窗口在节目边界处会混进对话行，导致整段漏判
   * （12-12 的 15:29–15:39 这 10 分钟播客就漏了，又被整理成“聊节目冲突与驾驶证”）。
   * 两段媒体之间若 ≤12 分钟、且这段间隔里也是长句连播（≥6s 占 45% 以上），
   * 说明中间不是屋里的人在说话，直接并上。
   */
  static readonly FILL_GAP: number = 12 * 60 * 1000;
  /** 间隔里一句转写都没有（节目在放但没识别出字）：≤30 分钟也算同一段连播。 */
  static readonly FILL_EMPTY_GAP: number = 30 * 60 * 1000;
  static readonly FILL_MIN_ROWS: number = 5;
  static readonly FILL_LONG_MS: number = 6000;
  static readonly FILL_LONG_RATIO: number = 0.45;

  private static median(v: number[]): number {
    if (v.length === 0) {
      return 0;
    }
    const a: number[] = v.slice(0, v.length);
    a.sort((x: number, y: number) => x - y);
    const m: number = Math.floor(a.length / 2);
    return a.length % 2 === 1 ? a[m] : (a[m - 1] + a[m]) / 2;
  }

  /** 一个窗口是否像“外放连播”；返回空串表示不像。 */
  private static judge(win: TranscriptRow[]): string {
    if (win.length < MediaGuard.MIN_ROWS) {
      return '';
    }
    const durs: number[] = [];
    const gaps: number[] = [];
    let short: number = 0;
    let namedMe: number = 0;
    for (let i = 0; i < win.length; i++) {
      const r: TranscriptRow = win[i];
      const d: number = r.durMs > 0 ? r.durMs : 1000;
      durs.push(d);
      if (d < 3000) {
        short++;
      }
      if (r.spkName === '我') {
        namedMe++;
      }
      if (i > 0) {
        const prev: TranscriptRow = win[i - 1];
        const g: number = r.startMs - (prev.startMs + (prev.durMs > 0 ? prev.durMs : 1000));
        gaps.push(g > 0 ? g : 0);
      }
    }
    // 本人在长时间独白（口述、录素材）：已经认出来是我，就不是外放。
    if (namedMe * 2 >= win.length) {
      return '';
    }
    const med: number = MediaGuard.median(durs);
    const shortRatio: number = short / win.length;
    const gapMed: number = MediaGuard.median(gaps);
    if (med < MediaGuard.MED_DUR) {
      return '';
    }
    if (shortRatio > MediaGuard.SHORT_RATIO) {
      return '';
    }
    if (gapMed > MediaGuard.GAP_MED) {
      return '';
    }
    return `med${(med / 1000).toFixed(1)}s:short${shortRatio.toFixed(2)}:gap${Math.round(gapMed)}`;
  }

  /** 扫全天转写，给出“外放媒体”时间段。纯函数，不改数据。 */
  static ranges(rows: TranscriptRow[]): MediaRange[] {
    const n: number = rows.length;
    const out: MediaRange[] = [];
    if (n < MediaGuard.MIN_ROWS) {
      return out;
    }
    let i: number = 0;
    while (i < n) {
      const t0: number = rows[i].startMs;
      const win: TranscriptRow[] = [];
      let j: number = i;
      while (j < n && rows[j].startMs < t0 + MediaGuard.WINDOW_MS) {
        win.push(rows[j]);
        j++;
      }
      const why: string = MediaGuard.judge(win);
      if (why !== '') {
        const last: TranscriptRow = win[win.length - 1];
        out.push({
          from: win[0].startMs,
          to: last.startMs + (last.durMs > 0 ? last.durMs : 1000),
          rows: win.length,
          why: why,
        });
        i = i + Math.max(1, Math.floor(win.length / 2));
      } else {
        i = i + 1;
      }
    }
    // 合并相邻命中段
    const merged: MediaRange[] = [];
    for (let k = 0; k < out.length; k++) {
      const m: MediaRange = out[k];
      if (merged.length > 0 && m.from <= merged[merged.length - 1].to + MediaGuard.MERGE_GAP) {
        const p: MediaRange = merged[merged.length - 1];
        p.to = Math.max(p.to, m.to);
        p.rows = p.rows + m.rows;
        p.why = `${p.why}|${m.why}`;
      } else {
        merged.push({ from: m.from, to: m.to, rows: m.rows, why: m.why });
      }
    }
    // 补洞：两段连播之间如果也是连播形状（或压根没识别出字），并成一段
    const filled: MediaRange[] = [];
    for (let k = 0; k < merged.length; k++) {
      const cur: MediaRange = merged[k];
      if (filled.length === 0) {
        filled.push({ from: cur.from, to: cur.to, rows: cur.rows, why: cur.why });
        continue;
      }
      const prev: MediaRange = filled[filled.length - 1];
      const gap: number = cur.from - prev.to;
      const inside: TranscriptRow[] = [];
      for (let q = 0; q < n; q++) {
        if (rows[q].startMs >= prev.to && rows[q].startMs < cur.from) {
          inside.push(rows[q]);
        }
      }
      if (inside.length === 0 && gap <= MediaGuard.FILL_EMPTY_GAP) {
        prev.to = cur.to;
        prev.rows = prev.rows + cur.rows;
        prev.why = `${prev.why}|空档`;
        continue;
      }
      if (inside.length >= MediaGuard.FILL_MIN_ROWS && gap <= MediaGuard.FILL_GAP) {
        let longN: number = 0;
        for (let q = 0; q < inside.length; q++) {
          if (inside[q].durMs >= MediaGuard.FILL_LONG_MS) {
            longN++;
          }
        }
        if (longN / inside.length >= MediaGuard.FILL_LONG_RATIO) {
          prev.to = cur.to;
          prev.rows = prev.rows + cur.rows + inside.length;
          prev.why = `${prev.why}|补洞${inside.length}`;
          continue;
        }
      }
      filled.push({ from: cur.from, to: cur.to, rows: cur.rows, why: cur.why });
    }
    return filled;
  }

  static isMedia(ms: number, ranges: MediaRange[]): boolean {
    for (let i = 0; i < ranges.length; i++) {
      if (ms >= ranges[i].from && ms <= ranges[i].to) {
        return true;
      }
    }
    return false;
  }

  /** 给日志/界面用的一行摘要，例如 14:20–14:28、22:08–22:39。 */
  static describe(ranges: MediaRange[]): string {
    const parts: string[] = [];
    for (let i = 0; i < ranges.length; i++) {
      parts.push(`${MediaGuard.hm(ranges[i].from)}-${MediaGuard.hm(ranges[i].to)}`);
    }
    return parts.join(',');
  }

  private static hm(ms: number): string {
    const d: Date = new Date(ms);
    const h: string = d.getHours() < 10 ? `0${d.getHours()}` : `${d.getHours()}`;
    const m: string = d.getMinutes() < 10 ? `0${d.getMinutes()}` : `${d.getMinutes()}`;
    return `${h}:${m}`;
  }
}
