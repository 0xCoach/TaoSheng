/**
 * 寻物自动检测（对齐原版 ThingWatcher）：从最新原话里挑出「东西放哪了」这类事实，
 * 作为待确认记录挂到寻物上，用户点「记下」才入库。
 *
 * 口径取自原版 ThingWatcherRules：
 * - 尾沿防抖 30 秒：最后一句之后静了一会儿才请求，不打断正在说的话；
 * - 失败退避 10 分钟，连续失败 3 次就跳过这一段（水位照推，免得一直卡在一句坏话上）；
 * - 每批最多 80 句；
 * - 首次启用把水位设到「现在 - 30 分钟」，不去翻旧账。
 *
 * 不新起线程：由首页 30 秒一跑的定时器推动，自己再按上面的节奏节流。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Things, ThingState, ThingRec } from './Things';
import { ThingsExtract } from './ThingsExtract';
import { SegmentStore, TranscriptRow } from './SegmentStore';
import { Attribution, AttrDay } from './Attribution';
import { MediaRange } from './MediaGuard';
import { dayOf } from './NightTrend';

const DEBOUNCE_MS: number = 30 * 1000;
const BACKOFF_MS: number = 10 * 60 * 1000;
const BATCH_MAX: number = 80;
const FAIL_SKIP: number = 3;
const FIRST_LOOKBACK_MS: number = 30 * 60 * 1000;

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** collect 结果：feed 是过归属闸门后可喂抽取的行；endMs 是全量末句（用于推水位）。 */
interface Collected {
  feed: TranscriptRow[];
  endMs: number;
}

export class ThingsWatch {
  private static lastAt: number = 0;
  private static lastFailAt: number = 0;
  private static busy: boolean = false;

  /**
   * 跑一轮自动检测。返回这一轮新挂上来的待确认条数（0 表示没动）。
   * 不抛异常：调用点是页面定时器，异常会污染整个 tick。
   */
  static async tick(ctx: common.Context): Promise<number> {
    if (ThingsWatch.busy) {
      return 0;
    }
    const now: number = Date.now();
    const st: ThingState = Things.loadState(ctx);
    if (!st.enabled) {
      return 0;
    }
    if (ThingsWatch.lastAt > 0 && now - ThingsWatch.lastAt < DEBOUNCE_MS) {
      return 0;
    }
    if (st.failures > 0 && ThingsWatch.lastFailAt > 0 && now - ThingsWatch.lastFailAt < BACKOFF_MS) {
      return 0;
    }
    if (st.watermark <= 0) {
      // 首次启用：只看最近半小时，别把历史全推成待确认。
      st.watermark = now - FIRST_LOOKBACK_MS;
      Things.saveState(ctx, st);
    }
    // #235：先用已缓存的原文做一次轻量末句扫描（O(n) 纯内存，不跑归属）：
    // 没有新句直接闲着；有则严格等「最后一句结束后安静 30 秒」再进入归属判定。
    // 以前每 30 秒对昨天 1800+ 行整日跑 Attribution.admit，且单槽缓存被昨天/今天交替顶掉，
    // 造成真机每 30 秒约 0.9 秒主线程卡顿；这里和 SegmentStore 多槽缓存一起根治。
    const newestEnd: number = ThingsWatch.newestEndAfter(ctx, st.watermark);
    if (newestEnd <= 0) {
      ThingsWatch.lastAt = now;
      log('thing_watch_idle', st.watermark);
      return 0;
    }
    if (now < newestEnd + DEBOUNCE_MS) {
      // 尾沿防抖（对齐原版 ThingWatcherRules）：还在说就下轮再看，不重置 lastAt 也不动水位。
      return 0;
    }
    const collected: Collected = ThingsWatch.collect(ctx, st.watermark);
    const rows: TranscriptRow[] = collected.feed;
    // 全量末句（含被归属判成外放的句子）：水位按它推进，避免一整段媒体把水位卡住、反复重读。
    const endMs: number = collected.endMs;
    if (endMs <= 0) {
      ThingsWatch.lastAt = now;
      log('thing_watch_idle', st.watermark);
      return 0;
    }
    ThingsWatch.busy = true;
    ThingsWatch.lastAt = now;
    let added: number = 0;
    try {
      const recs: ThingRec[] = rows.length > 0 ? await ThingsExtract.live(ctx, rows) : [];
      for (let i = 0; i < recs.length; i++) {
        const kept: ThingRec | undefined = Things.propose(ctx, recs[i]);
        if (kept !== undefined) {
          added++;
        }
      }
      const st2: ThingState = Things.loadState(ctx);
      st2.watermark = endMs;
      st2.failures = 0;
      st2.failedEnd = 0;
      st2.revision = st2.revision + 1;
      Things.saveState(ctx, st2);
      log('thing_watch', `${rows.length}:${added}`);
    } catch (e) {
      const st3: ThingState = Things.loadState(ctx);
      st3.failures = st3.failures + 1;
      ThingsWatch.lastFailAt = Date.now();
      if (st3.failures >= FAIL_SKIP) {
        // 这一段一直失败：跳过它，否则水位永远推不动、后面的话全被堵住。
        st3.watermark = endMs;
        st3.failures = 0;
        st3.failedEnd = endMs;
        st3.revision = st3.revision + 1;
        log('thing_watch_skip', `${rows.length}:${endMs}`);
      }
      Things.saveState(ctx, st3);
      log('thing_watch_error', (e as Error).message);
    } finally {
      ThingsWatch.busy = false;
    }
    return added;
  }

  /** 水位之后有字新句的最晚结束时刻；只扫缓存里的行，不跑归属、不写盘。 */
  private static newestEndAfter(ctx: common.Context, watermark: number): number {
    const now: number = Date.now();
    const days: string[] = [dayOf(now - 86400000), dayOf(now)];
    let newest: number = 0;
    for (let i = 0; i < days.length; i++) {
      const dayRows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, days[i]);
      for (let j = 0; j < dayRows.length; j++) {
        const r: TranscriptRow = dayRows[j];
        if (!(r.startMs > watermark) || r.text.trim() === '') {
          continue;
        }
        const end: number = r.startMs + (r.durMs > 0 ? r.durMs : 0);
        if (end > newest) {
          newest = end;
        }
      }
    }
    return newest;
  }

  /** 取水位之后的新原话（只看今天和昨天），按时间升序，最多 BATCH_MAX 句。 */
  private static collect(ctx: common.Context, watermark: number): Collected {
    const now: number = Date.now();
    const days: string[] = [dayOf(now - 86400000), dayOf(now)];
    const feed: TranscriptRow[] = [];
    const seen: Set<string> = new Set<string>();
    let endMs: number = 0;
    let kept: number = 0;
    let dropped: number = 0;
    let inMedia: number = 0;
    for (let i = 0; i < days.length; i++) {
      const dayRows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, days[i]);
      // 先轻量判断这一天有没有水位后的新句：没有就整日跳过，不跑整日归属。
      let dayEnd: number = 0;
      let dayHasNew: boolean = false;
      for (let j = 0; j < dayRows.length; j++) {
        const r: TranscriptRow = dayRows[j];
        if (r.startMs > watermark && r.text.trim() !== '') {
          dayHasNew = true;
          if (r.startMs > dayEnd) {
            dayEnd = r.startMs;
          }
        }
      }
      if (!dayHasNew) {
        continue;
      }
      if (dayEnd > endMs) {
        endMs = dayEnd;
      }
      // 归属闸门：与整理链 Digest.run 同一道 Attribution.admit 判定。
      // 电视/外放/未知音源连播/TTS 台词判成 broadcast，不喂给寻物抽取。
      const attr: AttrDay = Attribution.admit(dayRows);
      const peopleIds: Set<string> = new Set<string>();
      for (let k = 0; k < attr.filed.length; k++) {
        peopleIds.add(attr.filed[k].id);
      }
      const ranges: MediaRange[] = attr.ranges;
      const whyMap: Map<string, string> = new Map<string, string>();
      for (let k = 0; k < attr.lines.length; k++) {
        whyMap.set(attr.lines[k].rowId, attr.lines[k].why);
      }
      for (let j = 0; j < dayRows.length; j++) {
        const r: TranscriptRow = dayRows[j];
        if (!(r.startMs > watermark) || r.text.trim() === '') {
          continue;
        }
        if (seen.has(r.id)) {
          continue;
        }
        seen.add(r.id);
        if (!peopleIds.has(r.id)) {
          dropped++;
          continue;
        }
        // 寻物从严（对齐原版段级排除）：落在媒体段内的行，即便被声纹认出或夹在对话链里
        // 救回（voiceprint_in_media / chain_in_media），也不喂寻物。整理链保留这些 rescued
        // 是为混合场景保住真人对话；寻物是新生成待确认条目、会弹窗打扰用户，标准应更严。
        if (Attribution.inRanges(r.startMs, ranges)) {
          inMedia++;
          log('thing_feed_media_rescue', `${r.id}:${whyMap.get(r.id) || ''}:chars=${r.text.length}`);
          continue;
        }
        feed.push(r);
        kept++;
      }
    }
    feed.sort((a: TranscriptRow, b: TranscriptRow) => a.startMs - b.startMs);
    const feedOut: TranscriptRow[] = feed.length > BATCH_MAX ? feed.slice(0, BATCH_MAX) : feed;
    if (kept > 0 || dropped > 0 || inMedia > 0) {
      log('thing_feed_admit', `keep${kept}:drop${dropped}:media${inMedia}`);
    }
    return { feed: feedOut, endMs: endMs };
  }

  /** 首页提示用：自动检测开着没有。 */
  static enabled(ctx: common.Context): boolean {
    return Things.loadState(ctx).enabled;
  }

  /** 已录到的最后一句原话时间：关开关时把水位推到这里，重开不翻旧账。 */
  static latestMs(ctx: common.Context): number {
    const now: number = Date.now();
    const days: string[] = [dayOf(now - 86400000), dayOf(now)];
    let max: number = 0;
    for (let i = 0; i < days.length; i++) {
      const rows: TranscriptRow[] = SegmentStore.loadTranscripts(ctx, days[i]);
      for (let j = 0; j < rows.length; j++) {
        if (rows[j].startMs > max) {
          max = rows[j].startMs;
        }
      }
    }
    return max;
  }
}
