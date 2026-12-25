/**
 * 每日文档生成：统一走 MemoryDocs（对齐原版 MemoryFolder 的文件头与正文结构）。
 * daily/YYYY-MM/YYYY-MM-DD-Dow_daily-record.md
 * transcripts/YYYY-MM/YYYY-MM-DD-Dow_transcript.md
 */
import { common } from '@kit.AbilityKit';
import { DigestResult } from './Digest';
import { TranscriptRow } from './SegmentStore';
import { ReviewDoc } from './Diary';
import { DailyBuildResult, MemoryDocs } from './MemoryDocs';

export interface DailyDoc {
  day: string;
  dailyPath: string;
  dailyMd: string;
  transcriptPath: string;
  transcriptMd: string;
}

/** 推送内容选择：对齐原版「推什么」，决定每日文档里保留哪些区块。 */
export interface DailyDocOpts {
  ctx: common.Context;
  day?: string;
  now?: number;
  reviewDoc?: ReviewDoc;
  includeReview?: boolean;
  includeTimeline?: boolean;
  includeItems?: boolean;
  includeTranscriptLink?: boolean;
  transcriptRows?: TranscriptRow[];
  cardsMd?: string;
  cardsCount?: number;
  sleepMd?: string;
  starredOn?: boolean;
  allowTodos?: boolean;
  allowIdeas?: boolean;
  allowDecisions?: boolean;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

export class DailyDocBuilder {
  static build(rows: TranscriptRow[], digest: DigestResult, review: string = '', opts: DailyDocOpts): DailyDoc {
    const now: number = opts.now !== undefined ? opts.now : Date.now();
    const day: string = opts.day !== undefined && opts.day !== ''
      ? opts.day
      : (rows.length > 0 ? dayOf(rows[0].startMs) : dayOf(now));
    const trRows: TranscriptRow[] = opts.transcriptRows !== undefined ? opts.transcriptRows : rows;
    const showLink: boolean = opts.includeTranscriptLink !== false;
    const reviewDoc: ReviewDoc | undefined = opts.reviewDoc !== undefined
      ? opts.reviewDoc
      : (review !== '' ? {
        day: day, at: 0, ok: true, brief: review, sections: [], promptStamp: '', err: '',
      } : undefined);
    const res: DailyBuildResult = MemoryDocs.buildDaily({
      ctx: opts.ctx,
      day: day,
      rows: rows,
      digest: digest,
      review: reviewDoc,
      showReview: opts.includeReview !== false,
      showTimeline: opts.includeTimeline !== false,
      showItems: opts.includeItems !== false,
      showTranscriptLink: showLink,
      transcriptRows: trRows,
      transcriptPath: MemoryDocs.transcriptPath(day),
      now: now,
      cardsMd: opts.cardsMd !== undefined ? opts.cardsMd : '',
      cardsCount: opts.cardsCount !== undefined ? opts.cardsCount : 0,
      sleepMd: opts.sleepMd !== undefined ? opts.sleepMd : '',
      starredOn: opts.starredOn === true,
      allowTodos: opts.allowTodos !== false,
      allowIdeas: opts.allowIdeas !== false,
      allowDecisions: opts.allowDecisions !== false,
    });
    return {
      day: day,
      dailyPath: res.dailyPath,
      dailyMd: res.dailyMd,
      transcriptPath: res.transcriptPath,
      transcriptMd: res.transcriptMd,
    };
  }

  static transcript(day: string, rows: TranscriptRow[], now: number = Date.now()): string {
    return MemoryDocs.transcriptMd(day, rows, now);
  }

  static dayOf(ms: number): string {
    return dayOf(ms);
  }
}