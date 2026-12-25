/**
 * 整理情境数据：只在有真实来源时出字段，没数据就省略。
 * - playback：本机播报/试听片段的外放时段（LabelPage 播放 ≥3 秒才记）。
 * - env / app：预留给环境音分类与屏幕时间模块，当前没有采集时不写、不伪造。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { PlaybackStore } from './PlaybackStore';

export interface ContextSpan {
  start: number;
  end: number;
  label: string;
}

const PLAYBACK_MIN_MS: number = 3000;

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function pathOf(ctx: common.Context, kind: string, day: string): string {
  return `${ctx.filesDir}/context/${kind}-${day}.jsonl`;
}

export class SituationStore {
  private static playStart: number = 0;

  static notePlaybackStart(): void {
    SituationStore.playStart = Date.now();
    PlaybackStore.noteLocalStart();
  }

  static notePlaybackStop(ctx: common.Context): void {
    PlaybackStore.noteLocalStop();
    if (SituationStore.playStart <= 0) {
      return;
    }
    const from: number = SituationStore.playStart;
    const to: number = Date.now();
    SituationStore.playStart = 0;
    if (to - from >= PLAYBACK_MIN_MS) {
      SituationStore.add(ctx, 'playback', from, to, '手机在外放');
    }
  }

  static add(ctx: common.Context, kind: string, start: number, end: number, label: string): void {
    if (end <= start || label === '') {
      return;
    }
    const dir: string = `${ctx.filesDir}/context`;
    try {
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
      const p: string = pathOf(ctx, kind, dayOf(start));
      const line: string = JSON.stringify({ start: start, end: end, label: label } as ContextSpan) + '\n';
      const f: fileIo.File = fileIo.openSync(p,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.APPEND);
      fileIo.writeSync(f.fd, line);
      fileIo.closeSync(f);
    } catch (e) {
      // 情境是增强信息，写失败不影响整理
    }
  }

  static spans(ctx: common.Context, day: string, kind: string): ContextSpan[] {
    const out: ContextSpan[] = [];
    const p: string = pathOf(ctx, kind, day);
    if (!fileIo.accessSync(p)) {
      return out;
    }
    try {
      const lines: string[] = fileIo.readTextSync(p).split('\n');
      for (let i = 0; i < lines.length; i++) {
        if (lines[i].trim() === '') {
          continue;
        }
        try {
          const s: ContextSpan = JSON.parse(lines[i]) as ContextSpan;
          if (s.end > s.start && s.label !== '') {
            out.push(s);
          }
        } catch (e) {
        }
      }
    } catch (e) {
      return out;
    }
    return out;
  }

  private static labelsDuring(ctx: common.Context, day: string, kind: string, start: number, end: number): string[] {
    const out: string[] = [];
    const spans: ContextSpan[] = SituationStore.spans(ctx, day, kind);
    for (let i = 0; i < spans.length; i++) {
      const s: ContextSpan = spans[i];
      if (Math.min(s.end, end) - Math.max(s.start, start) <= 0) {
        continue;
      }
      if (out.indexOf(s.label) < 0) {
        out.push(s.label);
      }
    }
    return out;
  }

  /** 周围：环境音分类模块的标签；没有采集时返回空。 */
  static envDuring(ctx: common.Context, start: number, end: number): string[] {
    return SituationStore.labelsDuring(ctx, dayOf(start), 'env', start, end);
  }

  /** 在用：前台 App 使用段；没有屏幕时间模块时返回空。 */
  static appDuring(ctx: common.Context, start: number, end: number): string[] {
    return SituationStore.labelsDuring(ctx, dayOf(start), 'app', start, end);
  }

  /** 外放：本机试听片段达到 3 秒的时段。 */
  static playbackDuring(ctx: common.Context, start: number, end: number): string[] {
    return SituationStore.labelsDuring(ctx, dayOf(start), 'playback', start, end);
  }
}
