/**
 * #247 转写队列状态与失败重试（对齐原版 TranscriptScreen QueueCard）：
 *  - pending 队列在 SegmentStore.pending（Record 内存持有）；
 *  - failed 队列在 files/asr_failed.jsonl（#247 起 appendFailed 写全量任务字段，旧行缺 path 忽略）；
 *  - 状态标题/详情按原版顺序：未就绪 → 正在转写 → 有 N 段没转成功 → 还有 N 段等着转 → 都转完了。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { PendingJob } from './SegmentStore';

export interface FailedRow {
  id: string;
  attempts: number;
  err: string;
  at: number;
  path?: string;
  day?: string;
  startMs?: number;
  spkName?: string;
  spkScore?: number;
  overlap?: boolean;
  peakDb?: number;
}

export interface QueueState {
  pending: number;
  failed: number;
  running: boolean;
  status: string;
  lastErr: string;
  runDone: number;
  runTotal: number;
}

function dayKey(ms: number): string {
  const d: Date = new Date(ms);
  const m: number = d.getMonth() + 1;
  const da: number = d.getDate();
  return `${d.getFullYear()}-${m < 10 ? '0' : ''}${m}-${da < 10 ? '0' : ''}${da}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  const h: number = d.getHours();
  const mi: number = d.getMinutes();
  return `${h < 10 ? '0' : ''}${h}:${mi < 10 ? '0' : ''}${mi}`;
}

export class AsrQueue {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/asr_failed.jsonl`;
  }

  static loadFailed(ctx: common.Context): FailedRow[] {
    const out: FailedRow[] = [];
    try {
      const path: string = AsrQueue.path(ctx);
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
          const r: FailedRow = JSON.parse(line) as FailedRow;
          // 旧版失败行没有音频路径，已无法重试，不计入状态卡也不参与重试。
          if (r !== null && r !== undefined && r.id !== undefined && r.path !== undefined && r.path !== '') {
            out.push(r);
          }
        } catch (e) {
        }
      }
    } catch (e) {
    }
    return out;
  }

  static countFailed(ctx: common.Context): number {
    return AsrQueue.loadFailed(ctx).length;
  }

  static saveFailed(ctx: common.Context, rows: FailedRow[]): void {
    try {
      const path: string = AsrQueue.path(ctx);
      if (rows.length === 0) {
        if (fileIo.accessSync(path)) {
          fileIo.unlinkSync(path);
        }
        return;
      }
      const lines: string[] = [];
      for (let i = 0; i < rows.length; i++) {
        lines.push(JSON.stringify(rows[i]));
      }
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, `${lines.join('\n')}\n`);
      fileIo.closeSync(f);
    } catch (e) {
    }
  }

  /** 清空失败队列（原版「忽略」）。 */
  static clearFailed(ctx: common.Context): void {
    AsrQueue.saveFailed(ctx, []);
  }

  /** 把失败记录还原成待转写任务（只保留音频仍在的；attempts 归零），并清空失败队列。 */
  static takeFailedAsJobs(ctx: common.Context): PendingJob[] {
    const rows: FailedRow[] = AsrQueue.loadFailed(ctx);
    const jobs: PendingJob[] = [];
    for (let i = 0; i < rows.length; i++) {
      const r: FailedRow = rows[i];
      const p: string = r.path !== undefined ? r.path : '';
      if (p === '') {
        continue;
      }
      try {
        if (!fileIo.accessSync(p)) {
          continue;
        }
      } catch (e) {
        continue;
      }
      jobs.push({
        id: r.id,
        path: p,
        day: r.day !== undefined && r.day !== '' ? r.day : dayKey(r.at),
        startMs: r.startMs !== undefined ? r.startMs : r.at,
        attempts: 0,
        spkName: r.spkName !== undefined ? r.spkName : '',
        spkScore: r.spkScore !== undefined ? r.spkScore : 0,
        overlap: r.overlap === true,
        peakDb: r.peakDb !== undefined ? r.peakDb : 0,
      });
    }
    AsrQueue.clearFailed(ctx);
    return jobs;
  }

  /** 原版 QueueCard 标题：未就绪 / 正在转写… / 有 N 段没转成功 / 还有 N 段等着转 / 都转完了。 */
  static title(q: QueueState): string {
    if (q.running) {
      return '正在转写…';
    }
    if (q.failed > 0) {
      return `有 ${q.failed} 段没转成功`;
    }
    if (q.pending > 0) {
      return `还有 ${q.pending} 段等着转`;
    }
    return '都转完了';
  }

  /** 原版 QueueCard 详情：未就绪 → 正在转写 → lastError → 上次 HH:mm / 约 N 分钟后下一轮 / 录完就转。 */
  static detail(q: QueueState, hasKey: boolean, realtime: boolean, intervalMin: number,
    nextFlushAt: number, lastDoneAt: number, now: number): string {
    if (!hasKey) {
      return '请配置云端服务，或下载本地模型后开始转写';
    }
    if (q.running) {
      return '逐段识别中，可以离开这个页面';
    }
    if (q.lastErr !== '') {
      return q.lastErr;
    }
    const parts: string[] = [];
    if (realtime) {
      parts.push('录完就转');
    }
    if (lastDoneAt > 0) {
      parts.push(`上次 ${clock(lastDoneAt)}`);
    }
    if (!realtime) {
      const left: number = Math.max(0, nextFlushAt - now);
      if (nextFlushAt <= 0 || left <= 60000) {
        parts.push('马上进行下一轮');
      } else {
        parts.push(`约 ${Math.ceil(left / 60000)} 分钟后下一轮`);
      }
    }
    return parts.length > 0 ? parts.join(' · ') : '还没有转写过';
  }

  /** 原版 runLabel：运行中带进度，否则「现在转写」。 */
  static runLabel(q: QueueState): string {
    if (q.running) {
      return q.runTotal > 0 ? `转写中 ${Math.min(q.runDone, q.runTotal)}/${q.runTotal}` : '转写中…';
    }
    return '现在转写';
  }
}
