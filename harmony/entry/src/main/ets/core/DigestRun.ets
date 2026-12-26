/**
 * 日常整理的运行态与上次结果（对齐原版 DigestRunner 的 digest-state + DigestProgress）。
 *
 * 目的：首页主卡显示的是真实状态，而不是某个页面临时拼的 status 文案。
 *  - 运行中：running/total/done/batch/batches/startedAt/batchStartedAt 由 Digest.run（仅日常整理 tracked=true）更新；
 *  - 上次结果：lastRunAt（成功完成时刻）、lastError、lastDurationMs、lastDay、lastRows 落到独立偏好文件；
 *  - 本轮完成提示 completion 只存在内存里，重启即无（和原版 DigestProgress 一致）。
 */
import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const STORE_NAME: string = 'taosheng_digest_state';
const K_LAST_RUN_AT: string = 'lastRunAt';
const K_LAST_ERROR: string = 'lastError';
const K_LAST_DURATION: string = 'lastDurationMs';
const K_LAST_DAY: string = 'lastDay';
const K_LAST_ROWS: string = 'lastRows';
const K_SEEDED: string = 'seeded';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function openPref(ctx: common.Context): preferences.Preferences {
  return preferences.getPreferencesSync(ctx, { name: STORE_NAME });
}

export class DigestRun {
  // ---------- 持久化的上次结果 ----------
  static lastRunAt: number = 0;
  static lastError: string = '';
  static lastDurationMs: number = 0;
  static lastDay: string = '';
  static lastRows: number = 0;
  private static loaded: boolean = false;
  private static seeded: boolean = false;

  // ---------- 本轮运行态（内存） ----------
  static running: boolean = false;
  static total: number = 0;
  static done: number = 0;
  static batch: number = 0;
  static batches: number = 0;
  static startedAt: number = 0;
  static batchStartedAt: number = 0;
  static finishedAt: number = 0;
  static completion: string = '';
  /** #261 当前出力的模型名（备用顶上时首页要说清是谁在算）；空=还没开始请求。 */
  static provider: string = '';
  /** #261 主模型为什么没在跑（额度用完/没出结果）；空=主模型在跑。 */
  static note: string = '';
  /** #261 流式接收进度（对齐原版 DigestProgress.reasoningChars/contentChars）。 */
  static reasoningChars: number = 0;
  static contentChars: number = 0;

  /** 原版 formatLlmReceiveProgress 的千分位：3200 → 3,200。 */
  static thousands(n: number): string {
    const s: string = `${Math.max(0, Math.floor(n))}`;
    let out: string = '';
    for (let i = 0; i < s.length; i++) {
      const fromEnd: number = s.length - i;
      out += s[i];
      if (fromEnd > 1 && (fromEnd - 1) % 3 === 0) {
        out += ',';
      }
    }
    return out;
  }

  /** 原版 formatElapsed：47.32 秒。 */
  static formatElapsed(ms: number): string {
    const v: number = ms > 0 ? Math.floor(ms) : 0;
    const sec: number = Math.floor(v / 1000);
    const cs: number = Math.floor((v % 1000) / 10);
    return `${sec}.${cs < 10 ? `0${cs}` : `${cs}`} 秒`;
  }

  /** 启动时读一次上次结果（幂等）。 */
  static load(ctx: common.Context): void {
    if (DigestRun.loaded) {
      return;
    }
    try {
      const p: preferences.Preferences = openPref(ctx);
      DigestRun.lastRunAt = Number(p.getSync(K_LAST_RUN_AT, 0));
      DigestRun.lastError = `${p.getSync(K_LAST_ERROR, '')}`;
      DigestRun.lastDurationMs = Number(p.getSync(K_LAST_DURATION, 0));
      DigestRun.lastDay = `${p.getSync(K_LAST_DAY, '')}`;
      DigestRun.lastRows = Number(p.getSync(K_LAST_ROWS, 0));
      DigestRun.seeded = p.getSync(K_SEEDED, false) === true;
      DigestRun.loaded = true;
    } catch (e) {
      const err = e as BusinessError;
      log('digest_state_load_error', `${err.code}:${err.message}`);
    }
  }

  /**
   * 老用户升级迁移：本状态文件还不存在、但今天已经有整理文件时，
   * 用 digest/<day>.json 的真实修改时间作为「上次整理时间」，不凭空造时间。
   */
  static seedFromDigestFile(ctx: common.Context, day: string, rowsNow: number): void {
    if (DigestRun.seeded) {
      return;
    }
    DigestRun.seeded = true;
    try {
      const path: string = `${ctx.filesDir}/digest/${day}.json`;
      const st: fileIo.Stat = fileIo.statSync(path);
      if (st.isFile() && st.mtime > 0) {
        DigestRun.lastRunAt = Math.floor(st.mtime * 1000);
        DigestRun.lastDay = day;
        DigestRun.lastRows = rowsNow;
        DigestRun.lastError = '';
        log('digest_state_seed', `${day}:${DigestRun.lastRunAt}`);
      }
      DigestRun.persist(ctx);
    } catch (e) {
      // 今天还没整理过：不是错误
      DigestRun.persist(ctx);
    }
  }

  private static persist(ctx: common.Context): void {
    try {
      const p: preferences.Preferences = openPref(ctx);
      p.putSync(K_LAST_RUN_AT, DigestRun.lastRunAt);
      p.putSync(K_LAST_ERROR, DigestRun.lastError);
      p.putSync(K_LAST_DURATION, DigestRun.lastDurationMs);
      p.putSync(K_LAST_DAY, DigestRun.lastDay);
      p.putSync(K_LAST_ROWS, DigestRun.lastRows);
      p.putSync(K_SEEDED, true);
      p.flush((err: BusinessError) => {
        if (err) {
          log('digest_state_flush_error', `${err.code}:${err.message}`);
        }
      });
    } catch (e) {
      const err = e as BusinessError;
      log('digest_state_save_error', `${err.code}:${err.message}`);
    }
  }

  /** 日常整理开始：清掉上一轮的完成提示，进入运行态。 */
  static begin(day: string): void {
    const now: number = Date.now();
    DigestRun.running = true;
    DigestRun.total = 0;
    DigestRun.done = 0;
    DigestRun.batch = 0;
    DigestRun.batches = 0;
    DigestRun.startedAt = now;
    DigestRun.batchStartedAt = 0;
    DigestRun.finishedAt = 0;
    DigestRun.completion = '';
    DigestRun.lastError = '';
    DigestRun.provider = '';
    DigestRun.note = '';
    DigestRun.reasoningChars = 0;
    DigestRun.contentChars = 0;
    log('digest_track_begin', day);
  }

  /** #261 Digest.runBatch 决定这次由哪家出力时调用：首页据此写“备用 火山方舟 · 主模型额度用完”。 */
  static serving(provider: string, note: string): void {
    DigestRun.provider = provider;
    DigestRun.note = note;
    DigestRun.reasoningChars = 0;
    DigestRun.contentChars = 0;
  }

  /** #261 流式每收到一段增量就刷新字数；只改数字，首页 1 秒表轮询时再渲染，不在这里碰 UI。 */
  static receiving(reasoningChars: number, contentChars: number): void {
    DigestRun.reasoningChars = reasoningChars;
    DigestRun.contentChars = contentChars;
  }

  /** Digest.run 排完批后调用：分母是本轮可整理的原话数，不猜百分比。 */
  static setPlan(total: number, batches: number): void {
    DigestRun.total = total;
    DigestRun.batches = batches;
    DigestRun.batch = 0;
    DigestRun.done = 0;
    DigestRun.batchStartedAt = Date.now();
  }

  /** 一批开始等待模型。 */
  static beginBatch(idx: number): void {
    DigestRun.batch = idx;
    DigestRun.batchStartedAt = Date.now();
    DigestRun.reasoningChars = 0;
    DigestRun.contentChars = 0;
  }

  /** 一批已成功完成并落库，才增加完成数。 */
  static batchDone(rows: number): void {
    DigestRun.done = Math.min(DigestRun.total, DigestRun.done + rows);
  }

  static label(): string {
    return DigestRun.total > 0 ? `整理 ${DigestRun.done}/${DigestRun.total} 句` : '准备整理';
  }

  static detail(now: number): string {
    if (DigestRun.batch === 0) {
      return '正在统计待整理原话…';
    }
    const base: number = DigestRun.batchStartedAt > 0 ? DigestRun.batchStartedAt : DigestRun.startedAt;
    const elapsed: string = DigestRun.formatElapsed(now - base);
    const head: string = `第 ${DigestRun.batch}/${DigestRun.batches} 批`;
    const who: string = DigestRun.provider !== '' ? ` · ${DigestRun.provider}` : '';
    // #261 对齐原版 formatLlmReceiveProgress：流式收到的思考/正文字数实时显示，让人看见模型在动，
    // 而不是几分钟只有一个秒数在跳、像卡死。主卡行宽有限，最要紧的“模型在动”放最前面。
    if (DigestRun.contentChars > 0) {
      return `正在写结果 · 已收到 ${DigestRun.thousands(DigestRun.contentChars)} 字 · ${head}${who} · ${elapsed}`;
    }
    if (DigestRun.reasoningChars > 0) {
      return `模型思考中 · 已收到 ${DigestRun.thousands(DigestRun.reasoningChars)} 字 · ${head}${who} · ${elapsed}`;
    }
    return `${head}${who} · 等待模型 ${elapsed}`;
  }

  /** 结束（成功或失败都走这里）；成功才推进 lastRunAt 和完成提示。 */
  static finish(ctx: common.Context, day: string, rows: number, ok: boolean, error: string): void {
    const now: number = Date.now();
    DigestRun.running = false;
    DigestRun.finishedAt = now;
    const took: number = DigestRun.startedAt > 0 ? Math.max(0, now - DigestRun.startedAt) : 0;
    if (ok) {
      DigestRun.lastRunAt = now;
      DigestRun.lastError = '';
      DigestRun.lastDurationMs = took;
      DigestRun.lastDay = day;
      DigestRun.lastRows = rows;
      if (DigestRun.total > 0 && DigestRun.done >= DigestRun.total) {
        DigestRun.completion = `本轮整理完成 · 用时 ${DigestRun.formatElapsed(took)}`;
      } else {
        DigestRun.completion = '';
      }
      log('digest_track_done', `${day}:${rows}:${took}ms`);
    } else {
      DigestRun.lastError = error !== '' ? error : '整理失败';
      DigestRun.completion = '';
      log('digest_track_fail', `${day}:${error.substring(0, 80)}`);
    }
    DigestRun.persist(ctx);
  }

  /** 今天还没整理的原话数：上次成功整理覆盖的行数之后的都算；换了天从头算。 */
  static pendingLines(day: string, rowsNow: number): number {
    if (DigestRun.lastRunAt <= 0) {
      return rowsNow;
    }
    if (DigestRun.lastDay !== day) {
      return rowsNow;
    }
    const d: number = rowsNow - DigestRun.lastRows;
    return d > 0 ? d : 0;
  }
}
