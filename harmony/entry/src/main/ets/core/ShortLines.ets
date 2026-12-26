/**
 * 转写短句并回 —— 对齐原版 transcribe/local/ShortLines.kt（TimedSentences.result() 出口兜底）。
 *
 * 口径（照原版，不自创）：
 * 1. 断行规则（换人、停顿 ≥0.8s、句末标点）在远场/小声/识别零散时会切出一行一两个字。
 *    同一个人连着的两行，前一行没说完（不以句末标点结尾），且其中一行很短或中间根本没停，
 *    就并成一行。
 * 2. 句末标点断开的仍然分行；不同的人永远不合并、不改说话人；合并后一行字母数字字数封顶 60。
 * 3. 只在同批（同一 job 转写结果）内并回；跨录音段不并。
 * 4. 自动并回记 autoJoin（来源行数），不写 manualFrom（那是用户手动合并计数），不改 textManual。
 */
import { TranscriptRow } from './SegmentStore';

/** 少于这么多字算「很短」 */
const SHORT: number = 4;
/** 同一个人两行隔得再久就不并了 */
const MAX_GAP_MS: number = 5000;
/** 和停顿断行一致：短于它说明两行之间其实没停 */
const PAUSE_MS: number = 800;
/** 合并后一行最多字母数字字数 */
const MAX_CHARS: number = 60;
const SENTENCE_END: string[] = ['。', '！', '？', '!', '?', '；', ';', '.'];

function isLetterOrDigit(ch: string): boolean {
  return /[A-Za-z0-9一-鿿぀-ヿЀ-ӿ]/.test(ch);
}

function isCjk(ch: string): boolean {
  return /[一-鿿]/.test(ch);
}

function letters(text: string): number {
  let n: number = 0;
  for (let i = 0; i < text.length; i++) {
    if (isLetterOrDigit(text.charAt(i))) {
      n += 1;
    }
  }
  return n;
}

function finished(text: string): boolean {
  const t: string = text.trimEnd();
  if (t.length === 0) {
    return false;
  }
  return SENTENCE_END.indexOf(t.charAt(t.length - 1)) >= 0;
}

/** 同人：先比段内说话人标签 spkTag；都为空再比声纹名/编号；全匿名不并（避免把陌生人并一起）。 */
function sameSpeaker(a: TranscriptRow, b: TranscriptRow): boolean {
  if (a.spkTag !== undefined && b.spkTag !== undefined &&
    a.spkTag !== '' && b.spkTag !== '') {
    return a.spkTag === b.spkTag;
  }
  if (a.spkName !== '' && b.spkName !== '') {
    return a.spkName === b.spkName;
  }
  return a.speaker > 0 && a.speaker === b.speaker;
}

/** 中间停过就用逗号（中文）或空格（外文）隔开；没停就直接接上。 */
function separator(left: string, right: string, gap: number): string {
  const a: string = left.charAt(left.length - 1);
  const b: string = right.charAt(0);
  if (a === '' || b === '') {
    return '';
  }
  if (!isLetterOrDigit(a)) {
    return '';
  }
  if (!isCjk(a) && !isCjk(b)) {
    return ' ';
  }
  return gap < PAUSE_MS ? '' : '，';
}

function joinSegments(a: string, b: string): string {
  const arr: Object[] = [];
  try {
    const pa: Object[] = JSON.parse(a) as Object[];
    if (pa !== undefined && pa !== null) {
      for (let i = 0; i < pa.length; i++) {
        arr.push(pa[i]);
      }
    }
  } catch (e) {
    // 旧 segments 不是数组就只保留本行
  }
  try {
    const pb: Object[] = JSON.parse(b) as Object[];
    if (pb !== undefined && pb !== null) {
      for (let i = 0; i < pb.length; i++) {
        arr.push(pb[i]);
      }
    }
  } catch (e) {
    // 同上
  }
  return JSON.stringify(arr);
}

export class ShortLines {
  static merge(lines: TranscriptRow[]): TranscriptRow[] {
    const out: TranscriptRow[] = [];
    for (let i = 0; i < lines.length; i++) {
      const line: TranscriptRow = lines[i];
      const last: TranscriptRow | undefined = out.length > 0 ? out[out.length - 1] : undefined;
      if (last === undefined) {
        out.push(line);
        continue;
      }
      const lastEnd: number = last.startMs + last.durMs;
      const gap: number = line.startMs - lastEnd;
      const join: boolean = sameSpeaker(last, line) && !finished(last.text) &&
        gap <= MAX_GAP_MS &&
        letters(last.text) + letters(line.text) <= MAX_CHARS &&
        (gap < PAUSE_MS || letters(last.text) < SHORT || letters(line.text) < SHORT);
      if (!join) {
        out.push(line);
        continue;
      }
      const lineEnd: number = line.startMs + line.durMs;
      const endMs: number = Math.max(lastEnd, lineEnd);
      const left: string = last.text.trimEnd();
      const right: string = line.text.trimStart();
      const sep: string = separator(left, right, gap);
      const merged: TranscriptRow = {
        id: last.id,
        day: last.day,
        startMs: last.startMs,
        durMs: endMs - last.startMs,
        text: left + sep + right,
        speaker: last.speaker,
        spkName: last.spkName,
        spkScore: last.spkScore,
        spkTag: last.spkTag,
        spkProfile: last.spkProfile,
        at: last.at,
        model: last.model,
        segments: joinSegments(last.segments, line.segments),
        overlap: last.overlap,
        peakDb: last.peakDb,
        textManual: last.textManual,
        textEditedAt: last.textEditedAt,
        manualFrom: last.manualFrom,
        splitOf: last.splitOf,
        autoJoin: (last.autoJoin === undefined ? 1 : last.autoJoin) + 1,
      };
      out[out.length - 1] = merged;
    }
    return out;
  }
}
