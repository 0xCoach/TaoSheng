/**
 * 出处（原话定位）：把一条提取项 / 待办 / 事件，映射回那天说出口的那一句。
 *
 * 为什么要做：整理产出的是"改写后的一句话"，人看的时候要知道"它凭什么这么说"，
 * 并且能立刻听原声复核。原版 OriginalAudioContract 做的是同一件事——句子带绝对时刻，
 * 播放就按「录音开头 + 偏移」定位。鸿蒙版的分段 WAV 已经是逐句文件，
 * 只要拿到那一行 TranscriptRow，SegmentStore.findSegment 就能直接播。
 *
 * 两条轨道，先精确后兜底：
 * - 轨道 1（精确）：整理时模型已经在 items 里给出 line（本批原话编号），
 *   Digest 把它翻译成全局行 id 存进 rowId，这里按 id 取。
 * - 轨道 2（兜底）：老数据没有 rowId，用字面重合度在当天原话里找最像的一句。
 *   阈值偏保守，找不到就不显示，宁可没有也不给错的原声。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SegmentStore, TranscriptRow } from './SegmentStore';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 去掉标点与空白，只留字，用于字面比较。 */
function bare(s: string): string {
  let out: string = '';
  for (let i = 0; i < s.length; i++) {
    const c: string = s.charAt(i);
    if (c >= '\u4e00' && c <= '\u9fff') {
      out += c;
    } else if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
      out += c;
    }
  }
  return out;
}

/** 相邻两字组成的对，作为重合度单位；单字文本退化成单字。 */
function grams(s: string): string[] {
  const out: string[] = [];
  if (s.length <= 1) {
    if (s.length === 1) {
      out.push(s);
    }
    return out;
  }
  for (let i = 0; i + 1 < s.length; i++) {
    out.push(s.substring(i, i + 2));
  }
  return out;
}

/** 命中个数（不是比例），用来挡住「只有两个字对上」的偶然重合。 */
function hitCount(probe: string[], base: string[]): number {
  let hit: number = 0;
  for (let i = 0; i < probe.length; i++) {
    if (base.includes(probe[i])) {
      hit++;
    }
  }
  return hit;
}

function hitRatio(probe: string[], base: string[]): number {
  if (probe.length === 0) {
    return 0;
  }
  let hit: number = 0;
  for (let i = 0; i < probe.length; i++) {
    if (base.includes(probe[i])) {
      hit++;
    }
  }
  return hit / probe.length;
}

/**
 * 兜底匹配的判定线（真机数据标定：12-13 的 22 条行动类、12-12 的 46 条）。
 * 只看覆盖率会被「一长段独白里恰好有这几个词」骗走，所以三条同时卡：
 * - 待办本身要够长（少于 6 个字，"去看医生"这种无法定位到唯一一句）
 * - 覆盖率 ≥ 0.34
 * - 综合分（覆盖 ×0.7 + 精准 ×0.3）≥ 0.40，且对上的字对 ≥ 3 个
 * 实测 0.28～0.39 的一批里既有正例也有错例（"等装爱马仕"对、把电话转述当成转账依据错），
 * 宁可这里少给原声，也不要让人点开听到一段不相干的话。
 */
const MATCH_MIN: number = 0.34;
const SCORE_MIN: number = 0.40;
const GRAM_HIT_MIN: number = 3;
const TEXT_MIN: number = 6;

export class Origin {
  private static cache: Map<string, TranscriptRow[]> = new Map<string, TranscriptRow[]>();

  /** 当天原话（带缓存；一天只读一次盘）。 */
  static rowsOf(ctx: common.Context, day: string): TranscriptRow[] {
    const got: TranscriptRow[] | undefined = Origin.cache.get(day);
    if (got !== undefined) {
      return got;
    }
    let rows: TranscriptRow[] = [];
    try {
      rows = SegmentStore.loadTranscripts(ctx, day);
    } catch (e) {
      log('origin_rows_error', `${day}:${e}`);
    }
    Origin.cache.set(day, rows);
    return rows;
  }

  /** 整理、重算、录音追加之后调用，避免读到旧的一批。 */
  static invalidate(day: string): void {
    if (day === '') {
      Origin.cache.clear();
    } else {
      Origin.cache.delete(day);
    }
  }

  /** 轨道 1：按行 id 精确取。 */
  static byRowId(ctx: common.Context, day: string, rowId: string): TranscriptRow | undefined {
    if (rowId === '') {
      return undefined;
    }
    const rows: TranscriptRow[] = Origin.rowsOf(ctx, day);
    for (let i = 0; i < rows.length; i++) {
      if (rows[i].id === rowId) {
        return rows[i];
      }
    }
    return undefined;
  }

  /**
   * 轨道 2：按文字找。返回最像的一句；都不像返回 undefined。
   * 同一句被多行命中时取覆盖最高的那行；分数相同取更短的行（更可能是原句而不是长独白）。
   */
  static locate(ctx: common.Context, day: string, text: string): TranscriptRow | undefined {
    const probe: string = bare(text);
    if (probe.length < TEXT_MIN) {
      return undefined;
    }
    const pg: string[] = grams(probe);
    const rows: TranscriptRow[] = Origin.rowsOf(ctx, day);
    let best: TranscriptRow | undefined = undefined;
    let bestScore: number = 0;
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      const rt: string = bare(r.text ? r.text : '');
      if (rt.length < 2) {
        continue;
      }
      const rg: string[] = grams(rt);
      // 覆盖度（待办多少字出现在这行）+ 精准度（这行多少字用上了）都要看：
      // 只看覆盖度会被「一整段长篇独白恰好包含这几个词」骗走。
      const cov: number = hitRatio(pg, rg);
      const prec: number = hitRatio(rg, pg);
      const score: number = cov * 0.7 + prec * 0.3;
      if (cov < MATCH_MIN || score < SCORE_MIN || hitCount(pg, rg) < GRAM_HIT_MIN) {
        continue;
      }
      if (score > bestScore || (score === bestScore && best !== undefined && rt.length < bare(best.text).length)) {
        bestScore = score;
        best = r;
      }
    }
    if (best === undefined) {
      return undefined;
    }
    log('origin_locate', `${day}:${bestScore.toFixed(2)}:${best.id}`);
    return best;
  }

  /** 先精确后兜底。日志只记命中路径，用来区分“模型给了行号”和“靠文字找回”，不记内容。 */
  static resolve(ctx: common.Context, day: string, rowId: string,
    text: string): TranscriptRow | undefined {
    const exact: TranscriptRow | undefined = Origin.byRowId(ctx, day, rowId);
    if (exact !== undefined) {
      log('origin_exact', `${day}:${rowId}`);
      return exact;
    }
    const byText: TranscriptRow | undefined = Origin.locate(ctx, day, text);
    if (byText === undefined) {
      log('origin_miss', `${day}:${bare(text).length}`);
    }
    return byText;
  }
}
