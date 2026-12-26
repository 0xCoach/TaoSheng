/**
 * 事件卡上的「情境行」（对齐原版 `ui/today/TodayScreen.kt` 990–1010 行 + `ui/context/SituationViews.kt`、
 * `ui/envsound/EnvSoundViews.kt`）。
 *
 * 原版在一张事件卡下面最多挂三行小字：
 *   1. `📍 在X / 在家`      —— 本地停留点，不问模型（`EventPlaceLine`）
 *   2. `雨、键盘声 · 有敲门` —— 环境音标签与特别声音（`EventEnvLine`），还带一枚「含疑似影视外放」
 *   3. `● 当时在用 微信 6 分` —— 屏幕时间（`EventInUseLine`）
 *
 * 鸿蒙这边**只出有真来源的行，没有就不出**（原版也是这样，没数据就 return）：
 *   - 地点：`LocationStore.placeLabelDuring`，用户自己标的家 → 「在家」。
 *   - 外放：`MediaGuard` 对我们自己的 VAD 行算出来的媒体段（和整理时给模型的那份资料同源），
 *           事件时段里压得够久才出，写法沿用原版那枚「含疑似影视外放」的意思。
 *   - 本机试听：`SituationStore.playbackDuring`（标注/回放里播过 ≥3 秒）。
 *
 * **「当时在用」这行明确不做**：原版靠 Android `UsageStatsManager` 读别的 App 的前台使用时长，
 * 鸿蒙三方应用没有对等能力（拿不到其它应用的前台统计），伪造一个"在用"比空着更糟。
 * 所以这张卡上宁可少一行，也不编一行——见 `IN_USE_SUPPORTED`。
 */
import { common } from '@kit.AbilityKit';
import { MediaGuard, MediaRange } from './MediaGuard';
import { TranscriptRow } from './SegmentStore';
import { LocationStore } from './LocationStore';
import { SituationStore, ContextSpan } from './SituationStore';

export interface SituationLine {
  icon: string;
  text: string;
}

/** 媒体段要盖住事件时长的这个比例（且不少于 60 秒）才值得写一行。 */
const MEDIA_MIN_MS: number = 60 * 1000;
const MEDIA_MIN_RATIO: number = 0.2;

/** 鸿蒙拿不到别的应用的前台使用时长：「当时在用」这一行不做，别处引用它来关掉入口。 */
export const IN_USE_SUPPORTED: boolean = false;

function mins(ms: number): string {
  const m: number = Math.round(ms / 60000);
  return m >= 1 ? `${m} 分` : '不到 1 分';
}

export class Situation {
  private static mediaKey: string = '';
  private static mediaRanges: MediaRange[] = [];
  private static playDay: string = '';
  private static play: ContextSpan[] = [];
  /** 最近一次命中的本机试听标签（卡片上不展示，留作详情页/调试）。 */
  static lastPlayback: string = '';

  /**
   * 一天的媒体段（外放/电视）。`MediaGuard.ranges` 是按 15 分钟窗扫一遍行，
   * 这里按「天 + 行数」缓存：切日/新增转写后才会重算，别让每次渲染都扫全天。
   */
  static mediaOf(rows: TranscriptRow[], day: string): MediaRange[] {
    const key: string = `${day}#${rows.length}`;
    if (Situation.mediaKey === key) {
      return Situation.mediaRanges;
    }
    let out: MediaRange[] = [];
    try {
      out = MediaGuard.ranges(rows);
    } catch (e) {
      out = [];
    }
    Situation.mediaKey = key;
    Situation.mediaRanges = out;
    return out;
  }

  /** 本机试听段按天缓存：卡上每张都读一遍文件太浪费。 */
  private static playOf(ctx: common.Context, day: string): ContextSpan[] {
    if (Situation.playDay === day) {
      return Situation.play;
    }
    let out: ContextSpan[] = [];
    try {
      out = SituationStore.spans(ctx, day, 'playback');
    } catch (e) {
      out = [];
    }
    Situation.playDay = day;
    Situation.play = out;
    return out;
  }

  private static labelDuring(spans: ContextSpan[], start: number, end: number): string {
    for (let i = 0; i < spans.length; i++) {
      const a: number = Math.max(start, spans[i].start);
      const b: number = Math.min(end, spans[i].end);
      if (b > a) {
        return spans[i].label;
      }
    }
    return '';
  }

  private static overlapMs(ranges: MediaRange[], start: number, end: number): number {
    let sum: number = 0;
    for (let i = 0; i < ranges.length; i++) {
      const a: number = Math.max(start, ranges[i].from);
      const b: number = Math.min(end, ranges[i].to);
      if (b > a) {
        sum += b - a;
      }
    }
    return sum;
  }

  /** 事件卡的几行小字；没有真数据就返回空数组，卡片不长高。 */
  static lines(ctx: common.Context, start: number, end: number,
    rows: TranscriptRow[], day: string): SituationLine[] {
    const out: SituationLine[] = [];
    if (end <= start) {
      return out;
    }
    const place: string = LocationStore.placeLabelDuring(ctx, start, end);
    if (place !== '') {
      out.push({ icon: '📍', text: place });
    }
    const media: number = Situation.overlapMs(Situation.mediaOf(rows, day), start, end);
    const span: number = end - start;
    if (media >= MEDIA_MIN_MS && media >= span * MEDIA_MIN_RATIO) {
      out.push({ icon: '🔊', text: `含疑似影视外放 · ${mins(media)}` });
    }
    const play: string = Situation.labelDuring(Situation.playOf(ctx, day), start, end);
    // 本机试听不单独占一行：那是我们自己在标注页回放，不是"当时周围发生了什么"，
    // 而且它的 span 标签本来就写作「手机在外放」，跟上面那行的意思会打架。
    // 这里只留一个内部口径，供以后要在详情页展开时用。
    if (play !== '') {
      Situation.lastPlayback = play;
    }
    return out;
  }
}
