/**
 * #241 对齐原版 DigestWindows / DigestBatches.sessions：
 * 自动整理前按「停多久算说完了（gap）」和「一直在说时最多等多久（maxWait）」选出已经说稳的原话。
 *
 * - 按会话切分：相邻两句间隔 <= gap 视为同一场对话；> gap 切新会话。
 * - 已安静够久的会话（now - 会话最后一句结束 >= gap）整场可整理。
 * - 一场对话一直在说超过 maxWait 还没停：在最早可切的位置里挑停顿最大的一处切开，先整理前半截。
 * - 手动「现在整理」不经过这里，仍然整理当天全部原话（force 语义）。
 */
import { TranscriptRow } from './SegmentStore';

export class DigestReadiness {
  static rowEnd(r: TranscriptRow): number {
    const end: number = r.startMs + (r.durMs > 0 ? r.durMs : 0);
    return end > r.startMs ? end : r.startMs;
  }

  /** 按 gap 把原话切成多场对话（顺序保持）。 */
  static sessions(rows: TranscriptRow[], gapMs: number): TranscriptRow[][] {
    const out: TranscriptRow[][] = [];
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      if (out.length > 0) {
        const cur: TranscriptRow[] = out[out.length - 1];
        let maxEnd: number = 0;
        for (let k = 0; k < cur.length; k++) {
          const e: number = DigestReadiness.rowEnd(cur[k]);
          if (e > maxEnd) {
            maxEnd = e;
          }
        }
        if (r.startMs - maxEnd <= gapMs) {
          cur.push(r);
          continue;
        }
      }
      const fresh: TranscriptRow[] = [r];
      out.push(fresh);
    }
    return out;
  }

  /** 一场一直在说的对话：返回已说稳的前缀长度（0=还不能切）。 */
  static settledPrefixSize(session: TranscriptRow[], gapMs: number, maxWaitMs: number, nowMs: number): number {
    if (session.length < 2) {
      return 0;
    }
    const start: number = session[0].startMs;
    const settled: number = nowMs - gapMs;
    if (settled - start < maxWaitMs) {
      return 0;
    }
    let cut: number = -1;
    let bestGap: number = -1;
    let prefixEnd: number = -1;
    for (let i = 0; i < session.length - 1; i++) {
      const e: number = DigestReadiness.rowEnd(session[i]);
      if (e > prefixEnd) {
        prefixEnd = e;
      }
      if (prefixEnd > settled) {
        break;
      }
      if (prefixEnd - start < gapMs) {
        continue;
      }
      const pause: number = session[i + 1].startMs - prefixEnd;
      if (pause >= bestGap) {
        bestGap = pause;
        cut = i;
      }
    }
    return cut < 0 ? 0 : cut + 1;
  }

  /** 自动/定时整理可用的原话（已说稳的会话或长对话前缀）。 */
  static readyRows(rows: TranscriptRow[], pauseMinutes: number, maxWaitMinutes: number, nowMs: number): TranscriptRow[] {
    if (rows.length === 0) {
      return [];
    }
    const pauseMin: number = pauseMinutes > 0 ? pauseMinutes : 10;
    const maxWaitMin: number = maxWaitMinutes > 0 ? maxWaitMinutes : 30;
    const gapMs: number = pauseMin * 60000;
    const maxWaitMs: number = maxWaitMin * 60000;
    const sessions: TranscriptRow[][] = DigestReadiness.sessions(rows, gapMs);
    const ready: TranscriptRow[] = [];
    for (let s = 0; s < sessions.length; s++) {
      const session: TranscriptRow[] = sessions[s];
      let maxEnd: number = 0;
      for (let i = 0; i < session.length; i++) {
        const e: number = DigestReadiness.rowEnd(session[i]);
        if (e > maxEnd) {
          maxEnd = e;
        }
      }
      if (nowMs - maxEnd >= gapMs) {
        for (let i = 0; i < session.length; i++) {
          ready.push(session[i]);
        }
      } else {
        const n: number = DigestReadiness.settledPrefixSize(session, gapMs, maxWaitMs, nowMs);
        for (let i = 0; i < n; i++) {
          ready.push(session[i]);
        }
      }
    }
    return ready;
  }
}
