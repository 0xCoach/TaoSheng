/**
 * 夜间人声自动转写。
 *
 * 为什么要单独一层：夜里所有「有人说话」的判断都只落了 PCM 切片，没有文字。
 * 旧版把转写做成报告页上的一个按钮 —— 用户得自己点、还得守着进度，这不是产品该有的样子。
 * 现在改成：夜间会话一收口就自动排队转写，逐段串行、失败只试一次，进报告页直接看到文字。
 *
 * 一条硬约束（踩过坑）：自动转写**只写 text 和 asrAt，绝不改 label / kind / speaker**。
 * 之前为了让「未识别」段归类，把 178 段按周期性改成了 snore，talkClusters 被切断，
 * 入睡点从 02:26 被推到 00:28、醒来 0 次变 3 次。文字是给人看的，归类是给统计用的，
 * 两者必须分开，否则一条展示链路的改动会悄悄改掉睡眠结论。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SleepEvent, SleepSession, SleepStore } from './SleepStore';
import { AsrResult, AsrSegment, CloudAsr } from './CloudAsr';
import { AsrRouter } from './AsrRouter';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

/** 一次自动转写的进度；页面据此显示「自动转写 12/208」。 */
export interface AsrTick {
  sessionId: string;
  done: number;
  total: number;
  /** 刚转出来的一句，空表示这段没识别出成句内容。 */
  text: string;
}

export class SleepAsr {
  /** 全局只允许一个转写任务，页面按钮和自动任务共用这把锁。 */
  static running: boolean = false;
  /** 单次最多跑多少段：一晚两百多段，分几次跑完，不占满一个进程周期。 */
  static readonly BATCH: number = 400;

  private static stopRequested: boolean = false;

  private static log(k: string, v: string): void {
    hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, v);
  }

  private static delay(ms: number): Promise<void> {
    return new Promise<void>((resolve: () => void) => {
      setTimeout(() => {
        resolve();
      }, ms);
    });
  }

  /**
   * 一段文字算不算“成句人声”。
   * 鼾声/呼吸送进 ASR 常吐“嗯、啊、哦、The.、Yeah.、Thank.”这类幻觉，只有成句内容才算人声。
   */
  static meaningful(text: string): boolean {
    const lower: string = text.trim().toLowerCase();
    if (lower === '') {
      return false;
    }
    const ascii: boolean = /^[a-z0-9\s.,!?'"-]+$/.test(lower);
    if (ascii) {
      const words: string[] = lower.split(/\s+/)
        .map((w: string) => w.replace(/[^a-z']/g, ''))
        .filter((w: string) => w.length > 0);
      if (words.length <= 1) {
        return false;
      }
      const enFillers: string[] = ['the', 'a', 'an', 'and', 'or', 'but', 'so', 'yeah', 'yes', 'no',
        'ok', 'okay', 'oh', 'ah', 'uh', 'um', 'hmm', 'hey', 'hi', 'hello', 'thank', 'thanks',
        'please', 'well', 'right', 'sure', 'i', 'you', 'we', 'they', 'it', 'this', 'that', 'is',
        'are', 'was', 'were', 'be', 'to', 'of', 'in', 'on', 'for', 'with', 'from', 'by', 'at',
        'as', 'if', 'then', 'there', 'here', 'what', 'why', 'how', 'when', 'who', 'which',
        'can', 'could', 'would', 'should', 'do', 'did', 'does', 'have', 'has', 'had', 'not',
        'my', 'your', 'our', 'their', 'me', 'him', 'her', 'them', 'us', 'just', 'like', 'know',
        'think', 'see', 'go', 'get', 'got', 'make', 'made'];
      let content: number = 0;
      for (let i = 0; i < words.length; i++) {
        if (enFillers.indexOf(words[i]) < 0) {
          content++;
        }
      }
      return content > 0;
    }
    const s: string = lower.replace(/[，。！？、,.!?\s]/g, '');
    if (s.length < 3) {
      return false;
    }
    const fillers: string[] = ['嗯嗯', '嗯', '啊', '哦', '呃', '唉', '哎', '没有了', '没有', '为什么'];
    return fillers.indexOf(s) < 0;
  }

  /**
   * 这一夜还欠多少段没转。
   * 先转「可能是真人声/媒体」的段（talk / media / pending），最后才转认不出来的段：
   * 一晚两百多段，按这个顺序跑，前几分钟出结果的就是用户最关心的那几条。
   */
  static pending(s: SleepSession): SleepEvent[] {
    const events: SleepEvent[] = s.events ?? [];
    const hot: SleepEvent[] = [];
    const cold: SleepEvent[] = [];
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind !== 'talk' || e.clip === '' || e.text !== '' || e.asrAt !== undefined) {
        continue;
      }
      // 用户已经亲手判过的段（说是鼾声/人声/媒体）不再送云端：他的判断优先于机器。
      if (e.feedback !== undefined && e.feedback !== '') {
        continue;
      }
      // 声纹已经认出是谁的段一定要先转：哪怕 label 被归成 other，它就是家人的声音。
      const known: boolean = e.mine === true || e.speaker === '老婆' || e.speaker === '我';
      if (!known && (e.label === 'other' || e.label === 'ignored')) {
        cold.push(e);
      } else {
        hot.push(e);
      }
    }
    return hot.concat(cold);
  }

  /** 整体欠账：最近几夜还有多少段没转，用于页面显示“等自动转写 N 段”。 */
  static backlog(sessions: SleepSession[]): number {
    let n: number = 0;
    for (let i = 0; i < sessions.length; i++) {
      n += SleepAsr.pending(sessions[i]).length;
    }
    return n;
  }

  /** 请求停止（页面退出时用，避免用户离开后还在后台跑）。 */
  static stop(): void {
    SleepAsr.stopRequested = true;
  }

  /**
   * 跑一轮自动转写。
   * 返回实际转出文字的段数，方便上层打日志与刷新界面。
   */
  static async pump(ctx: common.UIAbilityContext, sessions: SleepSession[], maxSessions: number,
    onTick?: (t: AsrTick) => void): Promise<number> {
    if (SleepAsr.running) {
      return 0;
    }
    if (!AsrRouter.ready(ctx)) {
      SleepAsr.log('sleep_auto_asr', 'skip:no-asr');
      return 0;
    }
    SleepAsr.running = true;
    SleepAsr.stopRequested = false;
    let produced: number = 0;
    let tried: number = 0;
    let touchedSessions: number = 0;
    // 进度总量：本次计划覆盖的几夜一共欠多少段。必须先按时间排好再算，
    // 否则拿的是列表原顺序（旧夜在前），会出现「7/0」这种进度。
    const ordered: SleepSession[] = sessions.slice();
    ordered.sort((a: SleepSession, b: SleepSession) => b.startMs - a.startMs);
    let totalAll: number = 0;
    for (let i = 0; i < ordered.length && i < maxSessions; i++) {
      totalAll += SleepAsr.pending(ordered[i]).length;
    }
    try {
      for (let si = 0; si < ordered.length && touchedSessions < maxSessions; si++) {
        const s: SleepSession = ordered[si];
        if (s.events === undefined || s.events.length === 0) {
          continue;
        }
        const todo: SleepEvent[] = SleepAsr.pending(s);
        if (todo.length === 0) {
          continue;
        }
        touchedSessions++;
        let dirty: number = 0;
        for (let i = 0; i < todo.length; i++) {
          if (SleepAsr.stopRequested || tried >= SleepAsr.BATCH) {
            break;
          }
          const e: SleepEvent = todo[i];
          const path: string = SleepStore.clipAbs(ctx, s, e.clip);
          let text: string = '';
          try {
            const res: AsrResult = await AsrRouter.transcribe(ctx, path);
            if (res.ok) {
              text = res.text.trim();
              if (text === '') {
                const parts: string[] = [];
                for (let k = 0; k < res.segments.length; k++) {
                  const seg: AsrSegment = res.segments[k];
                  if (seg.text.trim() !== '') {
                    parts.push(seg.text.trim());
                  }
                }
                text = parts.join(' ');
              }
            } else {
              SleepAsr.log('sleep_auto_asr_err', `${s.id}:${e.startMs}:${res.err}`);
            }
          } catch (err) {
            SleepAsr.log('sleep_auto_asr_throw', `${s.id}:${e.startMs}:${err}`);
          }
          // 失败也打 asrAt：夜里几百段，失败重试会把额度和时间都烧光；
          // 真需要重跑时走页面上的「重新转写」，那条路不看 asrAt。
          e.asrAt = Date.now();
          if (text !== '' && SleepAsr.meaningful(text)) {
            e.text = text;
            produced++;
          } else {
            e.text = '';
          }
          tried++;
          dirty++;
          if (onTick !== undefined) {
            onTick({ sessionId: s.id, done: tried, total: totalAll, text: e.text });
          }
          if (dirty >= 10) {
            SleepStore.save(ctx, s);
            dirty = 0;
          }
          await SleepAsr.delay(120);
        }
        SleepStore.save(ctx, s);
      }
    } finally {
      SleepAsr.running = false;
      SleepAsr.log('sleep_auto_asr', `${produced}:${tried}:${touchedSessions}`);
    }
    return produced;
  }
}
