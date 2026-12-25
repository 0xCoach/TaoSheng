/**
 * 夜间睡眠报告：按夜展示鼾声 / 咳嗽 / 梦话事件与摘要，事件片段可回听、梦话可转写。
 * 原版 Night 的核心不是整夜录音，而是同一路 PCM 上的音频分类 + VAD/ASR；本页只消费事件，
 * 旧版 AAC 整夜分片会话仍保留回放入口（兼容 build85-91 的数据）。
 */
import { promptAction } from '@kit.ArkUI';
import { common, Want } from '@kit.AbilityKit';
import { fileIo, fileUri } from '@kit.CoreFileKit';
import { image } from '@kit.ImageKit';
import { pasteboard, BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { SleepChunk, SleepDream, SleepEvent, SleepSession, SleepStore } from '../core/SleepStore';
import { SleepRetention } from '../core/SleepRetention';
import { SleepTracker } from '../core/SleepTracker';
import { NightBucket, NightPoint, NightTrend } from '../core/NightTrend';
import { NightReport, NightSheet, NightSheetPage } from '../core/NightSheet';
import { NightWeek, NightWeekReport } from '../core/NightWeek';
import { Export } from '../core/Export';
import { NightShare } from '../core/NightShare';
import { EnvPoint, NightEnv } from '../core/NightEnv';
import { AppFlags, Settings } from '../core/Settings';
import { BREAK_NOTICE, NightBreak } from '../core/NightBreak';
import { CloudAsr, AsrResult, AsrSegment } from '../core/CloudAsr';
import { AsrRouter } from '../core/AsrRouter';
import { SleepAsr, AsrTick } from '../core/SleepAsr';
import { Voiceprint, VpBest } from '../core/Voiceprint';
import { Player } from '../core/Player';
import { AppColors, AppHeader, AppMetrics, EmptyState, StatusPill } from '../common/AppUi';
import { ThemeManager } from '../common/AppTheme';
import { Nav } from '../common/Nav';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function p2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${p2(d.getHours())}:${p2(d.getMinutes())}`;
}

function dateShort(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getMonth() + 1}-${p2(d.getDate())} ${p2(d.getHours())}:${p2(d.getMinutes())}`;
}

/** 当天 0 点，趋势横轴按日期定位用。 */
function dayStartMsLocal(ms: number): number {
  const d: Date = new Date(ms);
  d.setHours(0, 0, 0, 0);
  return d.getTime();
}

function durText(ms: number): string {
  const m: number = Math.floor(ms / 60000);
  return m >= 60 ? `${Math.floor(m / 60)}小时${m % 60}分` : `${m}分`;
}

function eventDur(ms: number): string {
  const s: number = Math.max(0, Math.round(ms / 1000));
  return s >= 60 ? `${Math.floor(s / 60)}分${s % 60}秒` : `${s}秒`;
}

/** 时间戳 → 23:40；0 显示成 --:--，别把“没有值”画成 0:00。 */
function hhmmText(ms: number): string {
  if (ms <= 0) {
    return '--:--';
  }
  const d: Date = new Date(ms);
  const h: string = `${d.getHours()}`.padStart(2, '0');
  const m: string = `${d.getMinutes()}`.padStart(2, '0');
  return `${h}:${m}`;
}

function bytesText(n: number): string {
  return n >= 1024 * 1024 ? `${(n / 1024 / 1024).toFixed(1)}MB` : `${Math.max(0, Math.round(n / 1024))}KB`;
}

/** 只读本应用写的 16k/mono/16bit WAV，取 data chunk；坏文件返回空。 */
function readWav(path: string): Float32Array {
  try {
    const st = fileIo.statSync(path);
    const buf: ArrayBuffer = new ArrayBuffer(st.size);
    const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
    let read: number = fileIo.readSync(f.fd, buf);
    if (read < st.size) {
      const rest: ArrayBuffer = new ArrayBuffer(st.size - read);
      const n: number = fileIo.readSync(f.fd, rest);
      new Uint8Array(buf).set(new Uint8Array(rest, 0, n), read);
      read += n;
    }
    fileIo.closeSync(f);
    const dv: DataView = new DataView(buf);
    let off: number = 12;
    while (off + 8 <= buf.byteLength) {
      const id: string = String.fromCharCode(dv.getUint8(off), dv.getUint8(off + 1),
        dv.getUint8(off + 2), dv.getUint8(off + 3));
      const len: number = dv.getUint32(off + 4, true);
      const body: number = off + 8;
      if (id === 'data') {
        const n: number = Math.min(len, buf.byteLength - body) / 2;
        const out: Float32Array = new Float32Array(n);
        for (let i = 0; i < n; i++) {
          out[i] = dv.getInt16(body + i * 2, true) / 32768.0;
        }
        return out;
      }
      off = body + len + (len % 2);
    }
  } catch (e) {
    log('sleep_wav_read_error', `${e}`);
  }
  return new Float32Array(0);
}

function eventLabel(e: SleepEvent): string {
  if (e.kind !== 'talk') {
    return kindLabel(e.kind);
  }
  if (e.label === 'media' || e.speaker === '疑似媒体' || e.speaker === '疑似外放') {
    return '疑似外放（别的手机/电视）';
  }
  // 声纹认出是谁，就先按人算，别让 label 把“老婆说话”压成“分不清是谁”。
  if (e.mine || e.speaker === '我') {
    return '你的夜间人声';
  }
  if (e.speaker === '老婆') {
    return '老婆的夜间人声';
  }
  if (e.label === 'pending') {
    return '待确认声音';
  }
  if (e.label === 'talk') {
    return '夜间人声（没说清是谁）';
  }
  // 'other' / 'ignored' 是“有声音但认不出是谁”，不是待用户确认的候选。
  // 原来这里返回“待确认声音”，明细里几百段全顶着这个名字，看着像几百条要人确认。
  return '分不清是谁的声音';
}

function kindLabel(kind: string): string {
  if (kind === 'snore') {
    return AppFlags.nightSharedRoom ? '卧室里的鼾声' : '鼾声';
  }
  if (kind === 'cough') {
    return AppFlags.nightSharedRoom ? '卧室里疑似咳嗽/清嗓' : '咳嗽/清嗓';
  }
  if (kind === 'talk') {
    return '梦话/夜间人声';
  }
  if (kind === 'loud') {
    return '很响的一下';
  }
  if (kind === 'awake') {
    return '醒来/用机';
  }
  if (kind === 'snore_break') {
    return '鼾声中断';
  }
  if (kind === 'turn') {
    return '翻身';
  }
  if (kind === 'screen') {
    return '亮屏';
  }
  if (kind === 'pickup') {
    return '拿起手机';
  }
  if (kind === 'unplug') {
    return '拔掉充电';
  }
  // 兜底绝不吐英文原值：以前这里 return kind，一旦出现没登记的 kind
  // （用户看到的 snore_break），界面上就会蹦出一条像报错的英文单词。
  return '其他声音';
}

/** 声纹已经认出是谁：这类段不管 label 是 other 还是 ignored，都要当人声露出来。 */
function voiceKnown(e: SleepEvent): boolean {
  return e.mine === true || e.speaker === '老婆' || e.speaker === '我';
}

function kindColor(kind: string): string {
  if (kind === 'snore') {
    return '#5e35b1';
  }
  if (kind === 'cough') {
    return '#c62828';
  }
  if (kind === 'talk') {
    return '#00695c';
  }
  if (kind === 'awake') {
    return '#546e7a';
  }
  return '#e65100';
}

class TalkTally {
  mine: number = 0;
  wife: number = 0;
  media: number = 0;
  pending: number = 0;
  unrec: number = 0;
  unknown: number = 0;
  all: number = 0;
}

/**
 * 夜间人声的分类计数。摘要正文和括号分解都从这里取，避免两套口径打架。
 * 判归属优先看声纹（mine / speaker），再看 label：原来先看 label，
 * 结果 label=other 但声纹已认出是老婆的段被算成“未识别”，老婆人声永远是 0。
 */
function talkTally(s: SleepSession): TalkTally {
  const t: TalkTally = new TalkTally();
  const list: SleepEvent[] = s.events ?? [];
  for (let i = 0; i < list.length; i++) {
    const e: SleepEvent = list[i];
    if (e.kind !== 'talk') {
      continue;
    }
    if (e.label === 'media' || e.speaker === '疑似媒体' || e.speaker === '疑似外放') {
      t.media++;
      continue;
    }
    if (e.label === 'ignored') {
      continue;
    }
    if (e.mine || e.speaker === '我') {
      t.all++;
      t.mine++;
      continue;
    }
    if (e.speaker === '老婆') {
      t.all++;
      t.wife++;
      continue;
    }
    if (e.label === 'talk') {
      // 归类是人声，但没对上声纹：算人声，只是说不出是谁。
      t.all++;
      t.unknown++;
      continue;
    }
    if (e.label === 'pending') {
      t.pending++;
      continue;
    }
    // 'other' 是“有声音但认不出是谁”：既不算待确认（不能拿来烦人），
    // 也不算人声统计。原来这里把 other 也塞进 pending，收敛完还显示“待确认 177”。
    if (e.label === 'other') {
      t.unrec++;
      continue;
    }
    t.pending++;
  }
  return t;
}

function talkBreakdown(s: SleepSession): string {
  const t: TalkTally = talkTally(s);
  if (t.all === 0 && t.media === 0 && t.pending === 0 && t.unrec === 0) {
    return '';
  }
  const unrecText: string = t.unrec > 0 ? ` / 未识别 ${t.unrec}` : '';
  const unkText: string = t.unknown > 0 ? ` / 说不清是谁 ${t.unknown}` : '';
  return `（我 ${t.mine} / 老婆 ${t.wife}${unkText} / 待确认 ${t.pending} / 疑似外放 ${t.media}${unrecText}）`;
}

/** 真正被认定为人声的段数（media / 待确认 / 未识别 / 忽略都不算）。 */
function sureTalkCount(s: SleepSession): number {
  return talkTally(s).all;
}

function summaryText(s: SleepSession): string {
  const sum = s.summary;
  if (sum !== undefined) {
    const snoreMin: number = Math.floor(sum.snoreMs / 60000);
    const snoreSec: number = Math.round((sum.snoreMs % 60000) / 1000);
    const snoreText: string = snoreMin > 0 ? `${snoreMin}分${snoreSec}秒` : `${snoreSec}秒`;
    const awakeN: number = sum.awakeCount ?? 0;
    const awakeM: number = Math.round((sum.awakeMillis ?? 0) / 60000);
    // talkCount 是落盘那一刻算的，后续收敛/复核改了 label 就对不上了（会出现
    // “夜间人声 6 段（我 3 / 待确认 0 …）”这种自相矛盾）。有事件表就以事件表为准。
    const talkN: number = (s.events?.length ?? 0) > 0 ? sureTalkCount(s) : sum.talkCount;
    return `鼾声 ${snoreText} · 咳嗽 ${sum.coughCount} 次 · 夜间人声 ${talkN} 段${talkBreakdown(s)} · 醒来 ${awakeN} 次 ${awakeM} 分`;
  }
  const list: SleepEvent[] = s.events ?? [];
  let snore: number = 0;
  let cough: number = 0;
  let talk: number = 0;
  let pending: number = 0;
  let media: number = 0;
  let awake: number = 0;
  for (let i = 0; i < list.length; i++) {
    if (list[i].kind === 'snore') {
      snore += Math.max(0, list[i].endMs - list[i].startMs);
    } else if (list[i].kind === 'cough') {
      cough++;
    } else if (list[i].kind === 'talk') {
      if (list[i].label === 'media' || list[i].speaker === '疑似媒体' || list[i].speaker === '疑似外放') {
        media++;
      } else if (list[i].label === 'talk' || (list[i].label === undefined && (list[i].mine || list[i].speaker === '老婆'))) {
        talk++;
      } else {
        pending++;
      }
    } else if (list[i].kind === 'awake') {
      awake++;
    }
  }
  return `鼾声 ${Math.round(snore / 60000)} 分 · 咳嗽 ${cough} 次 · 夜间人声 ${talk} 段${talkBreakdown(s)} · 醒来 ${awake} 次`;
}

@Entry
@Component
struct SleepPage {
  @State sessions: SleepSession[] = [];
  @State loaded: boolean = false;
  @State playingId: string = '';
  @State msg: string = '';
  @State transcribing: boolean = false;
  @State uiRev: number = 0;
  /** N1 趋势：7/30/90 天。 */
  @State trendDays: number = 7;
  @State points: NightPoint[] = [];
  /** N5 周报：已生成的周（新到旧）。 */
  @State weeks: NightWeekReport[] = [];
  /** 还没到出稿条件时，告诉用户差在哪（不是“没反应”）。 */
  @State weekNote: string = '';
  /** N3 给医生的一页：生成状态与预览。 */
  @State pdfBusy: boolean = false;
  @State pdfMsg: string = '';
  @State pdfPath: string = '';
  /** 正在手动修正入睡/起床的那一夜（yyyy-MM-dd），空=没在改。 */
  @State editDay: string = '';
  @State editOnsetText: string = '';
  @State editWakeText: string = '';
  @State pdfThumbs: image.PixelMap[] = [];
  @State snoreBusy: boolean = false;
  @State snoreMsg: string = '';
  /** #245 记梦输入框（文本）；保存到最近一夜会话的 dreams。 */
  @State dreamText: string = '';
  /** 自动转写进度（空=没有欠账）；不再是让用户点按钮守着进度条。 */
  @State asrNote: string = '';
  /** 列表默认只铺最近 3 夜，往下才是“更早的 N 夜”，页面不会越用越长。 */
  @State nightsShown: number = 3;
  /** 需要挂“鼾声中断提示”的那一夜（起床日 yyyy-MM-dd）；空=不显示。 */
  @State breakDay: string = '';
  /** 那一夜的主会话 id；同一天有多场时靠它精确挂，不贴到碎记录上。 */
  @State breakId: string = '';
  /**
   * 展开的是“整夜”：地图 + 待确认 + 明细一起，默认全折叠。
   * 之前地图无条件铺在每张卡里（112vp 图 + 16vp 刻度 + 图例 ≈ 200vp/夜），
   * 三夜并排就吃掉一屏多，往下一滚就是“页面怎么这么长”——而多数时候只想看当晚那一夜。
   */
  @State openedNights: string[] = [];
  /** 首次 load 才给默认展开，之后不再干预用户的收/开。 */
  private expandInit: boolean = false;
  /** 展开了“未识别声音里听到内容”的那几夜。 */
  @State noiseOpen: string[] = [];
  /** 展开了中断片段的那几夜（鼾声中断现在带整段录音，可以逐条回听）。 */
  @State breakOpen: string[] = [];
  /** 声音地图上高亮的那个事件（`sessionId_startMs`）；点图上位置会换到这里。 */
  @State mapSel: string = '';
  /** 地图实际宽度（vp）：刻度文字要按比例摆到对应时刻上。 */
  @State mapW: number = 0;
  /** 每夜一个 Canvas 上下文与一份响度缓存：地图按夜独立，点选互不干扰。 */
  private mapCtxs: Map<string, CanvasRenderingContext2D> = new Map();
  private envCache: Map<string, EnvPoint[]> = new Map();
  private trendCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  /** 进页面时刻，只在第一次 load 后打一条首屏耗时。 */
  private tEnter: number = 0;

  aboutToAppear(): void {
    // 首帧埋点：从进页面到第一份数据上屏用了多久。用户反馈过“点睡眠报告卡”，
    // 有了这个数，以后不用靠感觉判断，也能在改完后对比有没有变快。
    this.tEnter = Date.now();
    // 首帧不等磁盘：先把页面画出来，再读会话与周报，最后才补做旧报告。
    // 原来在 aboutToAppear 里同步 load()，几晚会话的 JSON 解析全压在跳转那一下，
    // 点「睡眠报告」就会先卡住再进页面。
    setTimeout(() => {
      this.load();
    }, 0);
    // 旧报告是在 build08 之前停的，没有声纹/鼾声互斥结果；打开报告时补做一次，
    // 不能让用户看到旧的“129 段、全部未识别”。
    setTimeout(() => {
      this.backfillReports();
    }, 600);
    // 人声/媒体段自动转写：不用用户点按钮。等首帧和补做都跑完再排队。
    setTimeout(() => {
      this.autoAsr();
    }, 2400);
  }

  aboutToDisappear(): void {
    SleepAsr.stop();
    this.stopPlay();
  }

  /**
   * 自动转写这一轮欠账。
   * 不阻塞首帧：第一次 await 之前页面已经画完了；每段之间还有 120ms 节流。
   */
  private async autoAsr(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    if (SleepAsr.running) {
      return;
    }
    const backlog: number = this.asrBacklog();
    if (backlog === 0) {
      this.asrNote = '';
      return;
    }
    this.asrNote = `自动转写 0/${backlog}`;
    let got: number = 0;
    try {
      got = await SleepAsr.pump(ctx, this.sessions, 5, (t: AsrTick) => {
        this.asrNote = `自动转写 ${t.done}/${t.total}${t.text !== '' ? `　“${t.text}”` : ''}`;
      });
    } catch (e) {
      log('sleep_auto_asr_page_error', `${e}`);
    }
    this.sessions = SleepStore.list(ctx);
    const left: number = this.asrBacklog();
    this.asrNote = got > 0 || left === 0 ? '' : `还有 ${left} 段没转成功，可点「重新转写」`;
    this.uiRev++;
    log('sleep_auto_asr_page', `${got}:${left}`);
  }

  /** 和自动任务同一口径：只看最近 5 夜还欠多少段，不要把几十个测试会话算进来。 */
  private asrBacklog(): number {
    const ordered: SleepSession[] = this.sessions.slice();
    ordered.sort((a: SleepSession, b: SleepSession) => b.startMs - a.startMs);
    let n: number = 0;
    for (let i = 0; i < ordered.length && i < 5; i++) {
      n += SleepAsr.pending(ordered[i]).length;
    }
    return n;
  }

  private load(): void {
    const ctx = getContext() as common.UIAbilityContext;
    // #245 到达保留期的夜间片段先清理（确认 90 天 / 其余 7 天），再读列表。
    SleepRetention.prune(ctx, Date.now());
    this.sessions = SleepStore.list(ctx);
    this.loaded = true;
    // 会话集合变了，响度缓存就可能过期（删除/新录），一律重读。
    this.envCache.clear();
    // 默认只展开最新一夜（打开报告就是看昨晚）；更早的夜收成一行，点开再看。
    // 注意判断用“用户是否开过任何一夜”而不是“列表是否为空”，否则点开第二夜后
    // 刷新又会把最新一夜塞回来，出现两夜同时展开。
    this.pruneOpenedNights();
    // 趋势与周报都从同一份会话集合推出来，避免两处各算一份、数字对不上
    this.points = NightTrend.load(ctx);
    this.weeks = NightWeek.list(ctx);
    this.weekNote = NightWeek.nightsIn(this.points, NightWeek.monday(Date.now()));
    // 提示只在“被提示的那一夜”的卡片上显示（原版 notice-night-<id> 的口径），
    // 且受设置开关与「不再提示」约束；这里只读一次盘，不在 build 里读文件。
    // 打开报告先按最新几夜重算一次：只在夜里收尾时算的话，白天改判/删夜之后
    // 结论不会更新，用户也就永远等不到该有的提示（原版是每次夜间统计都重算）。
    try {
      NightBreak.evaluate(ctx);
    } catch (e) {
      log('break_notice_eval_error', `${e}`);
    }
    const st = NightBreak.load(ctx);
    this.breakDay = (st.at > 0 && !st.muted && AppFlags.breakReminder) ? st.day : '';
    this.breakId = (st.at > 0 && !st.muted && AppFlags.breakReminder) ? st.nightId : '';
    if (this.tEnter > 0) {
      log('sleep_page_ready', `${Date.now() - this.tEnter}ms:${this.sessions.length}夜`);
      this.tEnter = 0;
    }
    setTimeout(() => {
      this.drawTrend();
    }, 60);
    // #245 补齐历史周（幂等、不调模型）；周报开关关掉时不生成，推送受“推送里包含夜里”控制。
    if (AppFlags.nightWeeklyReport) {
      NightWeek.ensure(ctx, this.points, Date.now(), AppFlags.nightIncludeInPush).then((made: NightWeekReport[]) => {
        if (made.length > 0) {
          this.weeks = NightWeek.list(ctx);
          this.uiRev++;
          log('night_week_made', made.length);
        }
      }).catch((e: Error) => {
        log('night_week_ensure_error', `${e}`);
      });
    }
  }

  // ---------- #245 记梦 ----------

  /** 最近结束的一夜（已完成、时长 ≥10 分钟）；避免把很久以前的一夜当成“昨晚”，跳过 2 分钟误触。 */
  private dreamSession(): SleepSession | undefined {
    let best: SleepSession | undefined = undefined;
    for (let i = 0; i < this.sessions.length; i++) {
      const s: SleepSession = this.sessions[i];
      if (s.state === 'recording' || s.state === 'ending' || s.state === 'error') {
        continue;
      }
      if (s.endMs - s.startMs < 10 * 60000) {
        continue;
      }
      if (best === undefined || s.endMs > best.endMs) {
        best = s;
      }
    }
    return best;
  }

  private addDream(): void {
    const s: SleepSession | undefined = this.dreamSession();
    const text: string = this.dreamText.trim();
    if (s === undefined || text === '') {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const list: SleepDream[] = s.dreams === undefined ? [] : s.dreams.slice();
    const id: string = `dream-${Date.now()}`;
    list.push({ id: id, at: Date.now(), text: text });
    s.dreams = list;
    SleepStore.save(ctx, s);
    this.dreamText = '';
    this.msg = '已记下这句梦';
    this.sessions = SleepStore.list(ctx);
    this.uiRev++;
    log('sleep_dream_add', `${s.id}:${text.length}`);
  }

  private removeDream(s: SleepSession, id: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    const list: SleepDream[] = (s.dreams === undefined ? [] : s.dreams).filter((d: SleepDream): boolean => d.id !== id);
    s.dreams = list;
    SleepStore.save(ctx, s);
    this.msg = '已删除这条梦';
    this.sessions = SleepStore.list(ctx);
    this.uiRev++;
    log('sleep_dream_del', `${s.id}:${id}`);
  }

  @Builder
  dreamCard() {
    Column({ space: 8 }) {
      Text('昨晚的梦').fontSize(11).fontColor(AppColors.sub).width('100%')
      Text('记一句昨晚梦到的；只存文字，不上传录音，推送时受「推送里包含夜里」控制。')
        .fontSize(9).fontColor(AppColors.faint).width('100%').lineHeight(14)
      if (this.dreamSession() !== undefined) {
        ForEach(this.dreamSession()?.dreams ?? [], (d: SleepDream) => {
          Row({ space: 8 }) {
            Text(clock(d.at)).fontSize(10).fontColor(AppColors.faint).width(40)
            Text(d.text).fontSize(12).fontColor(AppColors.text).layoutWeight(1).maxLines(3)
            Button('删').height(24).fontSize(10).width(34).padding(0)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.faint).borderRadius(12)
              .onClick(() => {
                const s: SleepSession | undefined = this.dreamSession();
                if (s !== undefined) {
                  this.removeDream(s, d.id);
                }
              })
          }.width('100%').alignItems(VerticalAlign.Top)
        }, (d: SleepDream) => `${d.id}_${this.uiRev}`)
        Row({ space: 8 }) {
          TextInput({ placeholder: '记一句梦…', text: this.dreamText })
            .height(36).layoutWeight(1).fontSize(12)
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
            .onChange((v: string) => {
              this.dreamText = v;
            })
          Button('记下').height(36).fontSize(12).padding({ left: 14, right: 14 })
            .enabled(this.dreamText.trim().length > 0)
            .backgroundColor(this.dreamText.trim().length > 0 ? AppColors.primary : AppColors.cardSoft)
            .fontColor(this.dreamText.trim().length > 0 ? AppColors.onAccent : AppColors.faint)
            .borderRadius(18)
            .onClick(() => {
              this.addDream();
            })
        }.width('100%')
      }
    }
    .width('100%').padding(12).borderRadius(AppMetrics.cardRadius)
    .backgroundColor(AppColors.card)
    .border({ width: 1, color: AppColors.line })
  }

  /** 旧会话补做 build12 的鼾声互斥、声纹和疑似媒体聚类；每个会话只做一次。 */
  private async backfillReports(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    let changed: number = 0;
    let attempted: number = 0;
    let reviewed: number = 0;
    let asrReady: boolean = false;
    try {
      asrReady = AsrRouter.ready(ctx);
    } catch (e) {
      asrReady = false;
    }
    for (let i = 0; i < this.sessions.length; i++) {
      const s: SleepSession = this.sessions[i];
      if (s.events === undefined || s.events.length === 0) {
        continue;
      }
      let cur: number = s.labelVersion === undefined ? 0 : s.labelVersion;
      if (s.state === 'done') {
        if (cur < 5) {
          attempted++;
          this.msg = `正在更新 ${s.id} 的报告（鼾声证据 / 声纹 / 待确认）…`;
          await SleepTracker.labelSession(ctx, s);
          if (s.labelVersion !== undefined && s.labelVersion >= 5) {
            SleepStore.save(ctx, s);
            changed++;
          }
          cur = s.labelVersion === undefined ? cur : s.labelVersion;
        }
        if (cur < 7) {
          // 已经落过 ASR 文字的旧报告，不再重跑云端；先按新的“填充词”口径重判文字，
          // 把 The./Yeah./Thank. 这类鼾声幻觉从 media/pending 里清出去。
          if (this.retagByText(s)) {
            changed++;
          }
          if (asrReady && this.hasUntranscribed(s)) {
            this.msg = `正在复核 ${s.id} 的待确认声音…`;
            await this.transcribeTalk(s);
            reviewed++;
          }
          s.labelVersion = 7;
          SleepStore.save(ctx, s);
          cur = 7;
        }
      }
      if (cur < 9) {
        // build14 起待确认硬上限 3 条。只按已落盘分数重判，不跑声纹/ASR，几毫秒的事，
        // 打开报告页就能把 186 段那种历史报告收干净。中断的会话也照收——
        // 12-14 那夜进程被上滑杀掉标了 interrupted，186 段就是卡在这个 state 判断上没人处理。
        // build39（第 27 组）起同一趟再把“无主 + 清楚 + 密集”的段定成疑似外放，
        // 旧报告里那一大坨“未识别声音”因此能一次说清是别的手机在放音。
        if (SleepTracker.convergePending(s)) {
          SleepStore.save(ctx, s);
          changed++;
        }
        if (s.labelVersion === undefined || s.labelVersion < 9) {
          s.labelVersion = 9;
          SleepStore.save(ctx, s);
        }
      }
    }
    if (changed > 0 || reviewed > 0) {
      this.sessions = SleepStore.list(ctx);
      this.msg = `报告已更新：${changed} 个会话${reviewed > 0 ? `，复核 ${reviewed} 个` : ''}`;
      this.uiRev++;
      log('sleep_report_backfill', `${changed}:${reviewed}`);
    } else if (attempted > 0) {
      this.msg = '报告更新未完成：声纹模型未就绪，稍后重开报告再试';
    }
  }

  /** 只按已落盘文字重判，不重跑 ASR；用于修云端 ASR 的英文填充词幻觉。 */
  private retagByText(s: SleepSession): boolean {
    const ctx = getContext() as common.UIAbilityContext;
    const events: SleepEvent[] = s.events ?? [];
    let changed: boolean = false;
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind !== 'talk' || e.text === '' || (e.feedback !== undefined && e.feedback !== '')) {
        continue;
      }
      if (this.isForeignPlayback(e)) {
        // 外放段的转写文字就是抖音/电视的原话，不能拿来当“这段是不是人声”的证据。
        continue;
      }
      if (this.meaningfulText(e.text)) {
        continue;
      }
      e.text = '';
      const sn: number = e.snoreScore ?? 0;
      const per: number = e.periodicity ?? 0;
      if (sn >= 0.2 || per >= 0.35) {
        e.kind = 'snore';
        e.label = 'snore';
      } else {
        e.label = 'ignored';
      }
      e.speaker = '';
      e.mine = false;
      changed = true;
    }
    if (changed) {
      SleepTracker.recount(s);
      SleepStore.save(ctx, s);
      log('sleep_retag_text', `${s.id}`);
    }
    return changed;
  }

  private hasUntranscribed(s: SleepSession): boolean {
    const events: SleepEvent[] = s.events ?? [];
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind === 'talk' && e.text === '' &&
        (e.label === 'pending' || e.mediaHint === true)) {
        return true;
      }
    }
    return false;
  }

  private stopPlay(): void {
    this.playingId = '';
    Player.stop().catch((e: BusinessError) => {
      log('sleep_player_release_error', e.code);
    });
  }

  private playPath(path: string, key: string): void {
    if (this.playingId === key) {
      this.stopPlay();
      return;
    }
    this.stopPlay();
    this.playingId = key;
    Player.play({
      path: path,
      onEnded: () => {
        this.playingId = '';
      },
      onNotice: (text: string) => {
        this.playingId = '';
        this.msg = text;
      },
    }).then((ok: boolean) => {
      if (!ok) {
        this.playingId = '';
        this.msg = '这段音频打不开';
      }
    });
    log('sleep_play', key);
  }

  /** 鼾声/呼吸的 ASR 常出“嗯、啊、哦、the、yeah”这类填充词；只有成句文字才算夜间人声。 */
  private meaningfulText(text: string): boolean {
    const lower: string = text.trim().toLowerCase();
    // 云端 ASR 对鼾声常吐英文单字/单词（The./Yeah./Thank./And.）；纯英文单字一律不算人声。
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

  private async transcribeTalk(s: SleepSession): Promise<void> {
    if (this.transcribing) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    if (!AsrRouter.ready(ctx)) {
      this.msg = '云端 ASR 未配置';
      return;
    }
    const events: SleepEvent[] = s.events ?? [];
    const todo: SleepEvent[] = events.filter((e: SleepEvent) =>
      e.kind === 'talk' && e.text === '' && e.label !== 'media' && e.label !== 'ignored');
    if (todo.length === 0) {
      this.msg = '这一夜没有待转写的梦话片段';
      return;
    }
    this.transcribing = true;
    let vpReady: boolean = false;
    try {
      vpReady = Voiceprint.load(ctx);
    } catch (e) {
      log('sleep_voiceprint_load_error', `${e}`);
    }
    let added: number = 0;
    let failed: number = 0;
    let firstErr: string = '';
    for (let i = 0; i < todo.length; i++) {
      const e: SleepEvent = todo[i];
      const path: string = SleepStore.clipAbs(ctx, s, e.clip);
      if (vpReady) {
        const pcm: Float32Array = readWav(path);
        if (pcm.length > 0) {
          const clean: Float32Array = Voiceprint.groupAudio(pcm, [[0, pcm.length]]);
          const best: VpBest = Voiceprint.identify(clean.length > 0 ? clean : pcm);
          // 声纹分数低于 0.35 不能算“像我/老婆”；否则外放和鼾声都会被硬贴成人声。
          if (best.score >= 0.35) {
            e.speaker = best.name;
            e.mine = best.name === '我';
          } else {
            e.speaker = '';
            e.mine = false;
          }
          log('sleep_talk_vp', `${e.startMs}:${best.name}:${best.score.toFixed(3)}`);
        }
      }
      const res: AsrResult = await AsrRouter.transcribe(ctx, path);
      log('sleep_talk_asr', `${s.id}:${e.startMs}:${res.ok ? 1 : 0}:${res.segments.length}:${res.err}`);
      // 打过 asrAt 的段，自动任务不再重复送云端（额度与时间都有限）。
      e.asrAt = Date.now();
      if (!res.ok) {
        failed++;
        if (firstErr === '') {
          firstErr = res.err;
        }
        continue;
      }
      let text: string = res.text.trim();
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
      const raw: string = text.trim();
      const meaningful: boolean = raw !== '' && this.meaningfulText(raw);
      if (meaningful) {
        e.text = raw;
        if (e.mediaHint === true) {
          // 密度像外放且 ASR 确实是成句中文，才落到“疑似媒体”；纯填充词不会走到这里。
          e.label = 'media';
          e.speaker = '疑似媒体';
          e.mine = false;
        } else if (e.speaker !== '' || (e.endMs - e.startMs) >= 2000) {
          e.label = 'talk';
          e.feedback = 'talk';
        } else {
          e.label = 'pending';
          e.feedback = '';
        }
        added++;
      } else {
        e.text = '';
        const sn: number = e.snoreScore ?? 0;
        const per: number = e.periodicity ?? 0;
        if (sn >= 0.2 || per >= 0.35) {
          e.kind = 'snore';
          e.label = 'snore';
          e.speaker = '';
          e.mine = false;
        } else {
          e.label = 'ignored';
        }
        added++;
      }
    }
    this.transcribing = false;
    if (failed === 0) {
      s.labelVersion = 7;
    }
    SleepTracker.recount(s);
    SleepStore.save(ctx, s);
    this.sessions = this.sessions.slice();
    this.uiRev += 1;
    if (added === 0 && failed > 0) {
      const why: string = firstErr.length > 60 ? firstErr.substring(0, 60) : firstErr;
      this.msg = `梦话转写失败：${failed}/${todo.length} 段（${why}）`;
    } else {
      this.msg = `梦话转写完成：${added} 段${failed > 0 ? `，失败 ${failed} 段` : ''}`;
    }
    log('sleep_talk_asr_done', `${s.id}:${added}:${failed}`);
  }

  private setFeedback(s: SleepSession, slept: boolean): void {
    const same: boolean = (slept && s.feedback === 'slept') || (!slept && s.feedback === 'awake');
    if (same) {
      // 再点一次就是反悔：误点了不该把"已确认"留在报告里，退回自动判定、等下次再确认
      s.feedback = undefined;
      s.confirmed = undefined;
      const c0 = getContext() as common.UIAbilityContext;
      SleepStore.save(c0, s);
      this.load();
      this.msg = '已撤销确认，回到自动判定';
      log('sleep_feedback', `${s.id}:undo`);
      return;
    }
    s.feedback = slept ? 'slept' : 'awake';
    s.confirmed = slept;
    const ctx = getContext() as common.UIAbilityContext;
    SleepStore.save(ctx, s);
    this.load();
    this.msg = slept ? '已记为睡眠' : '已记为未睡/只是躺着';
    log('sleep_feedback', `${s.id}:${s.feedback}`);
  }

  private remove(s: SleepSession): void {
    const n: number = s.events?.length ?? s.chunks.length;
    const unit: string = s.events !== undefined && s.events.length > 0 ? '个事件' : '段录音';
    promptAction.showDialog({
      title: '删除这一夜？',
      message: `${dateShort(s.startMs)} · ${n} ${unit} · ${bytesText(s.bytes)}；删除后不可恢复。`,
      buttons: [{ text: '取消', color: '#666666' }, { text: '删除', color: '#c62828' }],
    }).then((r: promptAction.ShowDialogSuccessResponse) => {
      if (r.index === 1) {
        const ctx = getContext() as common.UIAbilityContext;
        this.stopPlay();
        SleepStore.remove(ctx, s);
        this.load();
        this.msg = '已删除该夜';
      }
    });
  }

  /** 拿不准的候选：按鼾声证据从强到弱取前 3 段，学原版只问最不确定的几条。 */
  private pendingTop(s: SleepSession): SleepEvent[] {
    const list: SleepEvent[] = (s.events ?? []).filter((e: SleepEvent) =>
      e.kind === 'talk' && e.label === 'pending' && (e.feedback === undefined || e.feedback === ''));
    list.sort((a: SleepEvent, b: SleepEvent) => {
      // 先问真正“像鼾声又像人声”的段；外放候选交给 ASR 自动复核，不占用前 3 个问题。
      const am: number = a.mediaHint === true ? 1 : 0;
      const bm: number = b.mediaHint === true ? 1 : 0;
      if (am !== bm) {
        return am - bm;
      }
      const sa: number = (a.snoreScore ?? 0) * 2 + (a.periodicity ?? 0);
      const sb: number = (b.snoreScore ?? 0) * 2 + (b.periodicity ?? 0);
      return sb - sa;
    });
    return list.slice(0, 3);
  }

  private pendingCount(s: SleepSession): number {
    return (s.events ?? []).filter((e: SleepEvent) =>
      e.kind === 'talk' && e.label === 'pending' && (e.feedback === undefined || e.feedback === '')).length;
  }

  /**
   * 短记录：不到 10 分钟就结束，且没听到一段鼾声 / 咳嗽 / 巨响、也没认出真人声。
   * 这类多半是自动暂定后被撤销、或试探性点了一下就停，不该占一整张大卡（一晚能留好几条）。
   */
  private isBrief(s: SleepSession): boolean {
    if (s.state === 'recording') {
      return false;
    }
    if (s.endMs - s.startMs >= 10 * 60 * 1000) {
      return false;
    }
    const list: SleepEvent[] = s.events ?? [];
    for (let i: number = 0; i < list.length; i++) {
      const e: SleepEvent = list[i];
      if (e.kind === 'snore' || e.kind === 'cough' || e.kind === 'loud') {
        return false;
      }
      if (e.kind === 'talk' && voiceKnown(e)) {
        return false;
      }
    }
    return true;
  }

  /** 有内容的夜：0 事件或只有几分钟噪声的记录不进主列表，只在末尾报个数。 */
  private hasContent(s: SleepSession): boolean {
    if (this.isBrief(s)) {
      return false;
    }
    return (s.events?.length ?? 0) > 0 || s.chunks.length > 0 || s.state === 'recording';
  }

  /** 主列表当前铺出来的几夜（默认最近 3 夜）。 */
  private shownSessions(): SleepSession[] {
    const out: SleepSession[] = [];
    for (let i = 0; i < this.sessions.length; i++) {
      if (!this.hasContent(this.sessions[i])) {
        continue;
      }
      out.push(this.sessions[i]);
      if (out.length >= this.nightsShown) {
        break;
      }
    }
    return out;
  }

  /** 还没铺出来的有内容夜数。 */
  private moreNights(): number {
    let n: number = 0;
    let content: number = 0;
    for (let i = 0; i < this.sessions.length; i++) {
      if (this.hasContent(this.sessions[i])) {
        content++;
      }
    }
    n = content - this.nightsShown;
    return n > 0 ? n : 0;
  }

  /** 无事件的空记录条数（自动暂定后马上撤销留下的）。 */
  private emptyNights(): number {
    let n: number = 0;
    for (let i = 0; i < this.sessions.length; i++) {
      if (!this.hasContent(this.sessions[i])) {
        n++;
      }
    }
    return n;
  }

  /**
   * 首次进页面展开最新一夜；之后只做“清理”：会话被删掉的夜从展开表里剔掉，
   * 用户自己收起的夜不会被刷新重新打开。
   */
  /**
   * 首次进页面展开最新一夜；之后只做“清理”：会话被删掉的夜从展开表里剔掉，
   * 用户自己收起的夜不会被刷新重新打开。
   * “最新一夜”优先取真正过了一夜的记录（≥3 小时）——中午随手录十几分钟的试探记录
   * 也是最新一条，但打开睡眠报告的人想看的是昨晚，不该让它占着展开位。
   */
  private pruneOpenedNights(): void {
    if (!this.expandInit) {
      this.expandInit = true;
      let nightId: string = '';
      let anyId: string = '';
      for (let i = 0; i < this.sessions.length; i++) {
        const s: SleepSession = this.sessions[i];
        if (!this.hasContent(s)) {
          continue;
        }
        if (anyId === '') {
          anyId = s.id;
        }
        if (s.endMs - s.startMs >= 3 * 3600000) {
          nightId = s.id;
          break;
        }
      }
      const pick: string = nightId !== '' ? nightId : anyId;
      if (pick !== '') {
        this.openedNights = [pick];
      }
      return;
    }
    const keep: string[] = [];
    for (let k = 0; k < this.openedNights.length; k++) {
      const id: string = this.openedNights[k];
      let alive: boolean = false;
      for (let i = 0; i < this.sessions.length; i++) {
        if (this.sessions[i].id === id) {
          alive = true;
          break;
        }
      }
      if (alive) {
        keep.push(id);
      }
    }
    this.openedNights = keep;
  }

  private nightIsOpen(id: string): boolean {
    return this.openedNights.indexOf(id) >= 0;
  }

  /** 开/关一夜（幂等）。不再限制“只许开一夜”：比对两晚时并排看是正当需求。 */
  private toggleNight(id: string): void {
    const i: number = this.openedNights.indexOf(id);
    if (i >= 0) {
      this.openedNights.splice(i, 1);
    } else {
      this.openedNights.push(id);
    }
  }

  /** 折叠态那一行：把“点开能看什么”说清楚，顺带提醒有待确认。 */
  private foldSummary(s: SleepSession): string {
    const parts: string[] = [];
    parts.push(`整夜声音地图 + 明细 ${this.mainEvents(s).length} 条`);
    const play: number = this.playableCount(s);
    parts.push(play > 0 ? `${play} 段可听` : '只记了事件、没留音频');
    const pend: number = this.pendingCount(s);
    if (pend > 0) {
      parts.push(`待确认 ${pend} 条`);
    }
    return parts.join(' · ');
  }

  private toggleNoise(id: string): void {
    const i: number = this.noiseOpen.indexOf(id);
    if (i >= 0) {
      this.noiseOpen.splice(i, 1);
    } else {
      this.noiseOpen.push(id);
    }
  }

  private toggleBreak(id: string): void {
    const i: number = this.breakOpen.indexOf(id);
    if (i >= 0) {
      this.breakOpen.splice(i, 1);
    } else {
      this.breakOpen.push(id);
    }
  }

  // ---- 整夜声音地图 ----

  private mapCtxOf(id: string): CanvasRenderingContext2D {
    const hit: CanvasRenderingContext2D | undefined = this.mapCtxs.get(id);
    if (hit !== undefined) {
      return hit;
    }
    const c: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
    this.mapCtxs.set(id, c);
    return c;
  }

  /** 响度点只读一次：夜里几千个点，切来切去每次重读文件会明显卡。 */
  private envOf(s: SleepSession): EnvPoint[] {
    const hit: EnvPoint[] | undefined = this.envCache.get(s.id);
    if (hit !== undefined) {
      return hit;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const pts: EnvPoint[] = NightEnv.normalize(NightEnv.load(ctx, s.id));
    this.envCache.set(s.id, pts);
    return pts;
  }

  /** 地图的时间范围：以响度点为准（它记录的是真正在采样的那一段）；旧夜没有点就用会话区间。 */
  private mapSpan(s: SleepSession, pts: EnvPoint[]): number[] {
    const span: number[] = NightEnv.span(pts);
    const from: number = span[0] > 0 ? span[0] : s.startMs;
    let to: number = span[1] > from ? span[1] : Math.max(s.endMs, s.startMs + 60000);
    if (to - from < 60000) {
      to = from + 60000;
    }
    return [from, to];
  }

  private drawMap(s: SleepSession): void {
    const c: CanvasRenderingContext2D | undefined = this.mapCtxs.get(s.id);
    if (c === undefined) {
      return;
    }
    const w: number = c.width;
    const h: number = c.height;
    if (w <= 0 || h <= 0) {
      return;
    }
    c.clearRect(0, 0, w, h);
    c.fillStyle = ThemeManager.hex('cardSoft');
    c.fillRect(0, 0, w, h);

    const pts: EnvPoint[] = this.envOf(s);
    const sp: number[] = this.mapSpan(s, pts);
    const from: number = sp[0];
    const total: number = sp[1] - sp[0];
    // 尺寸照原版 NightMap：绘图区 = 总高 - 18vp，事件带在绘图区下方 6vp 处、厚 8vp。
    // 每 vp 多少像素直接从 Canvas 高度反推（h 就是 112vp 画出来的），不依赖全局换算。
    const dp: number = h / 112;
    const plotH: number = h - 18 * dp;
    const bandH: number = Math.max(2, 8 * dp);
    const bandY: number = plotH + 6 * dp;
    const xOf = (at: number): number => {
      return Math.min(w, Math.max(0, (at - from) / total * w));
    };

    // 事件带底轨：没有事件也有一条浅灰轨，让人知道"这里本来就是时间轴"
    SleepPage.pill(c, 0, bandY, w, bandH, 'rgba(120,110,140,0.16)');

    const events: SleepEvent[] = s.events ?? [];
    const bandKinds: string[] = ['snore', 'cough', 'talk', 'awake', 'gap', 'break'];
    const bands: SleepEvent[] = events.filter((e: SleepEvent): boolean => {
      if (e.feedback === 'no') {
        return false;
      }
      return bandKinds.indexOf(e.kind) >= 0;
    });
    const louds: SleepEvent[] = events.filter((e: SleepEvent): boolean => e.kind === 'loud');
    const sounding: SleepEvent[] = louds.concat(bands.filter((e: SleepEvent): boolean =>
      e.kind === 'snore' || e.kind === 'cough' || e.kind === 'talk' || e.kind === 'loud'));

    // 响度柱：按像素列取区间最大，一根一根画 5760 根会糊成一片
    if (pts.length > 0) {
      const rng: number[] = NightEnv.range(pts);
      const floorV: number = rng[0];
      const ceilV: number = rng[1];
      const spanDb: number = Math.max(1, ceilV - floorV);
      const yOf = (db: number): number => {
        const r: number = Math.min(1, Math.max(0, (db - floorV) / spanDb));
        return plotH - r * plotH;
      };
      const stepPx: number = Math.max(1, 2 * dp);
      let i: number = 0;
      let px: number = 0;
      const bgPts: number[] = [];
      while (px < w) {
        const a: number = from + px / w * total;
        const b: number = from + (px + stepPx) / w * total;
        let peak: number = -200;
        let bgv: number = floorV;
        let any: boolean = false;
        while (i < pts.length && pts[i].at < b) {
          if (pts[i].at >= a || !any) {
            any = true;
            peak = Math.max(peak, pts[i].peak);
            bgv = pts[i].bg;
          }
          i++;
        }
        if (any && peak > -199) {
          // 这一列落在哪类事件里，就用那类颜色；否则中性灰
          let color: string = 'rgba(120,110,140,0.35)';
          for (let k = 0; k < sounding.length; k++) {
            const e: SleepEvent = sounding[k];
            if (a <= e.endMs + 5000 && b >= e.startMs - 5000) {
              color = SleepPage.alpha(kindColor(e.kind), 0.8);
              break;
            }
          }
          const top: number = yOf(peak);
          c.fillStyle = color;
          c.fillRect(px, top, Math.max(1, stepPx * 0.7), Math.max(1, plotH - top));
          bgPts.push(px, yOf(bgv));
        }
        px += stepPx;
      }
      // 背景线：连成折线，看得出"本来就吵"的底噪走势（原版同口径）
      if (bgPts.length >= 4) {
        c.strokeStyle = 'rgba(120,110,140,0.5)';
        c.lineWidth = 1;
        c.beginPath();
        c.moveTo(bgPts[0], bgPts[1]);
        for (let k = 2; k < bgPts.length; k += 2) {
          c.lineTo(bgPts[k], bgPts[k + 1]);
        }
        c.stroke();
      }
    } else {
      // 旧夜没有响度点。以前这里只写一行字，事件圆点仍然全贴在 y=5dp 那一行上，
      // 看着像“一堆点”，时间位置全靠猜。现在按事件密度落成柱：几点几分吵、前半夜还是后半夜吵，一眼能看出来。
      const bins: number = Math.max(24, Math.round(w / (3 * dp)));
      const dens: number[] = SleepPage.densityBins(events, from, from + total, bins);
      let maxD: number = 0;
      for (let i = 0; i < dens.length; i++) {
        maxD = Math.max(maxD, dens[i]);
      }
      const binW: number = w / bins;
      if (maxD > 0) {
        c.fillStyle = 'rgba(120,110,140,0.10)';
        c.fillRect(0, plotH - 1, w, 1);
        for (let i = 0; i < dens.length; i++) {
          if (dens[i] <= 0) {
            continue;
          }
          const a: number = from + i / bins * total;
          const b: number = from + (i + 1) / bins * total;
          let color: string = 'rgba(120,110,140,0.55)';
          for (let k = 0; k < sounding.length; k++) {
            const e: SleepEvent = sounding[k];
            if (a <= e.endMs && b >= e.startMs) {
              color = SleepPage.alpha(kindColor(e.kind), 0.85);
              break;
            }
          }
          const hgt: number = Math.max(6 * dp, dens[i] / maxD * (plotH - 6 * dp));
          c.fillStyle = color;
          c.fillRect(i * binW + Math.min(0.5 * dp, binW * 0.15), plotH - hgt,
            Math.max(1, binW * 0.7), hgt);
        }
        c.fillStyle = 'rgba(70,70,85,0.55)';
        c.font = `${Math.round(9 * dp)}px sans-serif`;
        c.fillText('这一夜只存了事件：柱越高，那一刻声音越密', 8 * dp, 11 * dp);
      } else {
        c.fillStyle = ThemeManager.hex('faint');
        c.font = `${Math.round(11 * dp)}px sans-serif`;
        c.fillText('这一夜没有响度记录，也没留下事件', 8 * dp, plotH / 2);
      }
    }

    // 事件彩带
    for (let k = 0; k < bands.length; k++) {
      const e: SleepEvent = bands[k];
      if (e.endMs < from || e.startMs > from + total) {
        continue;
      }
      const a: number = xOf(e.startMs);
      const b: number = Math.max(xOf(e.endMs), a + bandH);
      SleepPage.pill(c, a, bandY, b - a, bandH, kindColor(e.kind));
    }
    // 有片段能听的事件在顶上点个圆点（点图时找的就是它们）
    // 旧夜（没有响度）不画：那一夜动辄 200 多个片段，圆点会糊成一条白线，
    // 抬头还压住密度柱的说明字；那一夜的时间分布交给柱、类别交给下面的彩带。
    for (let k = 0; k < events.length; k++) {
      const e: SleepEvent = events[k];
      if (pts.length === 0) {
        break;
      }
      if (e.clip === '' || e.feedback === 'no' || e.endMs < from || e.startMs > from + total) {
        continue;
      }
      const cx: number = (xOf(e.startMs) + xOf(Math.max(e.endMs, e.startMs + 1000))) / 2;
      const isSel: boolean = this.mapSel === `${s.id}_${e.startMs}`;
      c.beginPath();
      c.fillStyle = SleepPage.alpha(kindColor(e.kind), 1);
      c.arc(cx, 5 * dp, (isSel ? 5 : 4) * dp, 0, Math.PI * 2);
      c.fill();
      // 白圈：柱密的时候纯色圆点会糊进去，看不见"这里能点"
      c.lineWidth = Math.max(1, 1 * dp);
      c.strokeStyle = '#FFFFFF';
      c.stroke();
    }

    // 选中的那条：描边 + 一根竖线，和下面列表里那行对得上
    if (this.mapSel.startsWith(`${s.id}_`)) {
      const at: number = Number.parseInt(this.mapSel.substring(s.id.length + 1), 10);
      const sel: SleepEvent | undefined = events.find((e: SleepEvent): boolean => e.startMs === at);
      if (sel !== undefined) {
        const a: number = xOf(sel.startMs);
        const b: number = Math.max(xOf(sel.endMs), a + bandH);
        const pad: number = 2 * dp;
        c.strokeStyle = ThemeManager.hex('text');
        c.lineWidth = 1.5 * dp;
        c.strokeRect(a - pad, bandY - pad, b - a + pad * 2, bandH + pad * 2);
        const mid: number = (xOf(sel.startMs) + xOf(sel.endMs)) / 2;
        c.strokeStyle = 'rgba(40,40,50,0.6)';
        c.lineWidth = 1;
        c.beginPath();
        c.moveTo(mid, 0);
        c.lineTo(mid, plotH);
        c.stroke();
      }
    }

    // 刻度不画在 Canvas 上：Canvas 的字号是物理像素，8px 在 3x 屏上只有 2.7vp，看不清。
    // 原版也是把刻度做成独立的 16dp 文字层，这里照做（见 nightMap 里的 Stack）。
  }

  /**
   * 事件密度分箱：整夜切成 bins 格，数每格里有几个“有声音”的事件（鼾声/咳嗽/人声/巨响）。
   * 旧夜没有响度序列，靠这个仍然能看出时间分布——纯函数，方便自测直接对数字。
   */
  static densityBins(events: SleepEvent[], from: number, to: number, bins: number): number[] {
    const out: number[] = [];
    const n: number = Math.max(1, bins);
    for (let i = 0; i < n; i++) {
      out.push(0);
    }
    const total: number = Math.max(1, to - from);
    const kinds: string[] = ['snore', 'cough', 'talk', 'loud'];
    for (let k = 0; k < events.length; k++) {
      const e: SleepEvent = events[k];
      if (e.feedback === 'no' || kinds.indexOf(e.kind) < 0) {
        continue;
      }
      const at: number = Math.floor((e.startMs - from) / total * n);
      if (at < 0 || at >= n) {
        continue;
      }
      out[at] = out[at] + 1;
    }
    return out;
  }

  /** 圆头小棒（事件带、底轨）：原版用 roundRect，这里用两段半圆拼，效果一致且不挑 API。 */
  private static pill(c: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, color: string): void {
    const r: number = h / 2;
    const ww: number = Math.max(w, h);
    c.fillStyle = color;
    c.beginPath();
    c.arc(x + r, y + r, r, Math.PI / 2, Math.PI * 1.5);
    c.arc(x + ww - r, y + r, r, Math.PI * 1.5, Math.PI / 2);
    c.closePath();
    c.fill();
  }

  /** 刻度间隔：原版 NightZoom.tickStep —— 一屏不超过 6 个，从 1/2/5/10/15/30/60/120/180 分钟里挑。 */
  private static tickStep(total: number): number {
    const steps: number[] = [60000, 120000, 300000, 600000, 900000, 1800000, 3600000, 7200000, 10800000];
    for (let i = 0; i < steps.length; i++) {
      if (total / steps[i] <= 6) {
        return steps[i];
      }
    }
    return steps[steps.length - 1];
  }

  /** 这一夜地图上的刻度时刻：对齐当地整点/整分，只要落在窗口里的。 */
  private ticksOf(s: SleepSession): number[] {
    const pts: EnvPoint[] = this.envOf(s);
    const sp: number[] = this.mapSpan(s, pts);
    const step: number = SleepPage.tickStep(sp[1] - sp[0]);
    const d: Date = new Date(sp[0]);
    d.setMinutes(0, 0, 0);
    let t: number = d.getTime();
    while (t < sp[0]) {
      t += step;
    }
    const out: number[] = [];
    while (t <= sp[1]) {
      out.push(t);
      t += step;
    }
    return out;
  }

  private tickText(s: SleepSession, at: number): string {
    const step: number = SleepPage.tickStep(this.mapTotal(s));
    const d: Date = new Date(at);
    return step >= 3600000 ? `${d.getHours()}点` : `${p2(d.getHours())}:${p2(d.getMinutes())}`;
  }

  private mapTotal(s: SleepSession): number {
    const sp: number[] = this.mapSpan(s, this.envOf(s));
    return sp[1] - sp[0];
  }

  /** 刻度文字压在对应时刻上：先左移半个字宽，再夹在图宽内（原版 12dp / 30dp 的口径）。 */
  private tickX(s: SleepSession, at: number): number {
    const sp: number[] = this.mapSpan(s, this.envOf(s));
    const w: number = this.mapW > 0 ? this.mapW : 320;
    const f: number = (at - sp[0]) / (sp[1] - sp[0]);
    return Math.min(Math.max(0, w * f - 12), Math.max(0, w - 30));
  }

  /** 没有 hex 透明度工具，这里只处理本项目用的这几种色。 */
  private static alpha(hex: string, a: number): string {
    const map: Record<string, string> = {
      '#5e35b1': 'rgba(94,53,177,' + a + ')',
      '#c62828': 'rgba(198,40,40,' + a + ')',
      '#00695c': 'rgba(0,105,92,' + a + ')',
      '#546e7a': 'rgba(84,110,122,' + a + ')',
      '#e65100': 'rgba(230,81,0,' + a + ')',
    };
    const hit: string | undefined = map[hex];
    return hit !== undefined ? hit : hex;
  }

  /** 点地图：找离得最近、带片段的事件（原版 nearestPlayable 口径：容差 = 跨度/40，夹在 5 秒～3 分钟）。 */
  private pickAt(s: SleepSession, at: number, span: number): SleepEvent | undefined {
    const tol: number = Math.min(180000, Math.max(5000, Math.round(span / 40)));
    let best: SleepEvent | undefined = undefined;
    let bestD: number = -1;
    const list: SleepEvent[] = (s.events ?? []).filter((e: SleepEvent): boolean =>
      e.clip !== '' && e.feedback !== 'no');
    for (let i = 0; i < list.length; i++) {
      const e: SleepEvent = list[i];
      const d: number = (at >= e.startMs && at <= e.endMs) ? 0 :
        Math.min(Math.abs(e.startMs - at), Math.abs(e.endMs - at));
      if (bestD < 0 || d < bestD) {
        bestD = d;
        best = e;
      }
    }
    if (best === undefined || bestD < 0 || bestD > tol) {
      return undefined;
    }
    return best;
  }

  /** 这一夜有多少段真能播的音频。为 0 时地图只是"看的"，不能再让用户去点不存在的圆点。 */
  private playableCount(s: SleepSession): number {
    return (s.events ?? []).filter((e: SleepEvent): boolean =>
      e.clip !== '' && e.feedback !== 'no').length;
  }

  /** 离 at 最近的可播片段时刻（不限容差），用来在"这儿没片段"时指条明路。 */
  private nearestPlayableAt(s: SleepSession, at: number): number {
    let best: number = -1;
    let bestD: number = -1;
    const list: SleepEvent[] = (s.events ?? []).filter((e: SleepEvent): boolean =>
      e.clip !== '' && e.feedback !== 'no');
    for (let i = 0; i < list.length; i++) {
      const e: SleepEvent = list[i];
      const d: number = (at >= e.startMs && at <= e.endMs) ? 0 :
        Math.min(Math.abs(e.startMs - at), Math.abs(e.endMs - at));
      if (bestD < 0 || d < bestD) {
        bestD = d;
        best = e.startMs;
      }
    }
    return best;
  }

  private onMapTap(s: SleepSession, xVp: number): void {
    const c: CanvasRenderingContext2D | undefined = this.mapCtxs.get(s.id);
    if (c === undefined || c.width <= 0) {
      return;
    }
    const pts: EnvPoint[] = this.envOf(s);
    const sp: number[] = this.mapSpan(s, pts);
    const wVp: number = this.mapW > 0 ? this.mapW : 320;
    const r: number = Math.min(1, Math.max(0, xVp / wVp));
    const at: number = sp[0] + r * (sp[1] - sp[0]);
    const cnt: number = this.playableCount(s);
    if (cnt === 0) {
      // 这张图只有响度、没有音频（夜间只存事件片段，这一夜没被判出事件）
      this.msg = `${clock(at)} 这一夜只有响度记录，没留下能听的音频`;
      return;
    }
    const pick: SleepEvent | undefined = this.pickAt(s, at, sp[1] - sp[0]);
    if (pick === undefined) {
      const near: number = this.nearestPlayableAt(s, at);
      this.msg = near > 0
        ? `${clock(at)} 附近没有片段，最近能听的这一段在 ${clock(near)}`
        : `${clock(at)} 附近没有留下能听的片段，点上方彩色圆点才有`;
      return;
    }
    this.mapSel = `${s.id}_${pick.startMs}`;
    this.msg = `${clock(pick.startMs)} ${eventLabel(pick)}，${eventDur(pick.endMs - pick.startMs)}`;
    const ctx = getContext() as common.UIAbilityContext;
    this.playPath(SleepStore.clipAbs(ctx, s, pick.clip), `${s.id}_${pick.clip}`);
    this.drawMap(s);
  }

  /** 是不是“无主的外放段”：这种段一晚可能上百条，只能进折叠区，否则页面被灌满。 */
  private isForeignPlayback(e: SleepEvent): boolean {
    if (e.kind !== 'talk' || voiceKnown(e)) {
      return false;
    }
    return e.label === 'media' || e.speaker === '疑似媒体' || e.speaker === '疑似外放';
  }

  private mainEvents(s: SleepSession): SleepEvent[] {
    return (s.events ?? []).filter((e: SleepEvent) => {
      if (e.label === 'pending') {
        return false;
      }
      if (e.kind === 'snore_break' || e.kind === 'turn' || e.kind === 'screen' || e.kind === 'pickup') {
        return false;
      }
      if (this.isForeignPlayback(e)) {
        return false;
      }
      if (e.kind === 'talk' && !voiceKnown(e) && (e.label === 'other' || e.label === 'ignored')) {
        return false;
      }
      return true;
    });
  }

  /** 折叠起来的派生统计：未识别声音 + 疑似外放 + 鼾声中断。这些一晚几十上百条，全列出来只会淹掉真信息。 */
  private noiseEvents(s: SleepSession): SleepEvent[] {
    return (s.events ?? []).filter((e: SleepEvent) => {
      if (this.isForeignPlayback(e)) {
        return true;
      }
      if (e.kind === 'talk' && !voiceKnown(e) && (e.label === 'other' || e.label === 'ignored')) {
        return true;
      }
      return e.kind === 'snore_break';
    });
  }

  /** 未识别段里真正转出文字的：这些值得展开给人看一眼，光秃秃的时间点不值得。 */
  private noiseSpoken(s: SleepSession): SleepEvent[] {
    return this.noiseEvents(s).filter((e: SleepEvent) => e.kind === 'talk' && e.text !== '');
  }

  /** 带片段的中断：报告里可逐条回听确认（对齐原版卡 210 的 break 片段）。 */
  private breakClips(s: SleepSession): SleepEvent[] {
    return (s.events ?? []).filter((e: SleepEvent) => e.kind === 'snore_break' && e.clip !== '');
  }

  private noiseText(s: SleepSession): string {
    const list: SleepEvent[] = this.noiseEvents(s);
    let unrec: number = 0;
    let brk: number = 0;
    let play: number = 0;
    let spoken: number = 0;
    for (let i: number = 0; i < list.length; i++) {
      if (list[i].kind === 'snore_break') {
        brk++;
      } else if (this.isForeignPlayback(list[i])) {
        play++;
        if (list[i].text !== '') {
          spoken++;
        }
      } else {
        unrec++;
        if (list[i].text !== '') {
          spoken++;
        }
      }
    }
    const parts: string[] = [];
    if (play > 0) {
      // 外放和“认不出是谁”是两件事：前者是别的设备在放音，后者是真没听清。
      // 旧版全塞进“未识别”，187 段的报告看起来像出了故障。
      parts.push(`疑似外放 ${play} 段（别的手机/电视在放音，不算你的夜间人声）`);
    }
    if (unrec > 0) {
      parts.push(`分不清是谁的声音 ${unrec} 段（不算你的夜间人声）`);
    }
    if (brk > 0) {
      parts.push(`鼾声中断 ${brk} 次`);
    }
    const tail: string = spoken > 0 ? '，可「看内容」' : '';
    return '另有 ' + parts.join(' · ') + tail;
  }

  /** 有没有认不出主人的外放段：有才显示“其实是我们说话”。 */
  private hasForeignPlayback(s: SleepSession): boolean {
    const list: SleepEvent[] = s.events ?? [];
    for (let i: number = 0; i < list.length; i++) {
      const e: SleepEvent = list[i];
      if (this.isForeignPlayback(e) && (e.feedback === undefined || e.feedback === '')) {
        return true;
      }
    }
    return false;
  }

  /** 外放判定错了怎么办：一键改回“屋里人说话”，不让机器结论压在用户判断之上。 */
  private markPlaybackAsTalk(s: SleepSession): void {
    const ctx = getContext() as common.UIAbilityContext;
    const list: SleepEvent[] = s.events ?? [];
    let n: number = 0;
    for (let i: number = 0; i < list.length; i++) {
      const e: SleepEvent = list[i];
      if (!this.isForeignPlayback(e) || (e.feedback !== undefined && e.feedback !== '')) {
        continue;
      }
      e.label = 'talk';
      e.speaker = '屋里人';
      e.mine = false;
      e.feedback = 'talk';
      n++;
    }
    if (n === 0) {
      return;
    }
    SleepTracker.recount(s);
    SleepStore.save(ctx, s);
    this.msg = `已把 ${n} 段改回屋里人说话`;
    this.sessions = SleepStore.list(ctx);
    this.uiRev++;
    log('sleep_playback_as_talk', `${s.id}:${n}`);
  }

  private async confirmSound(s: SleepSession, e: SleepEvent, isSnore: boolean): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    if (isSnore) {
      e.kind = 'snore';
      e.label = 'snore';
      e.feedback = 'snore';
      e.speaker = '';
      e.mine = false;
    } else {
      e.label = 'talk';
      e.feedback = 'talk';
      e.speaker = '';
      e.mine = false;
    }
    Settings.saveNightFeedback(ctx, isSnore);
    SleepTracker.recount(s);
    SleepStore.save(ctx, s);
    const effVeto: number = Settings.effectiveSnoreVeto();
    this.msg = isSnore ? `已标为鼾声；鼾声门槛 ${effVeto.toFixed(2)}` :
      `已标为夜间人声；鼾声门槛 ${effVeto.toFixed(2)}`;
    this.sessions = SleepStore.list(ctx);
    this.uiRev++;
    log('sleep_confirm', `${s.id}:${e.startMs}:${isSnore ? 'snore' : 'talk'}:${effVeto}`);
  }

  private ignorePending(s: SleepSession): void {
    const ctx = getContext() as common.UIAbilityContext;
    const list: SleepEvent[] = s.events ?? [];
    let n: number = 0;
    for (let i = 0; i < list.length; i++) {
      if (list[i].kind === 'talk' && list[i].label === 'pending') {
        list[i].label = 'ignored';
        n++;
      }
    }
    SleepTracker.recount(s);
    SleepStore.save(ctx, s);
    this.msg = `其余 ${n} 段按“未识别声音”处理，不计入梦话`;
    this.sessions = SleepStore.list(ctx);
    this.uiRev++;
  }

  // ---------- N1 趋势 ----------

  private windowPoints(): NightPoint[] {
    return NightTrend.window(this.points, this.trendDays);
  }

  private trendNote(): string {
    const pts: NightPoint[] = this.windowPoints();
    if (pts.length === 0) {
      return `近 ${this.trendDays} 天没有夜里记录`;
    }
    const valid: number = NightTrend.validCount(pts);
    const avg: number = NightTrend.avgSleep(pts);
    const snore: number = NightTrend.avgSnore(pts);
    return `近 ${this.trendDays} 天 ${pts.length} 晚${valid < pts.length ? `（可用 ${valid} 晚）` : ''} · ` +
      `平均睡眠 ${durText(avg)} · 平均鼾声 ${Math.round(snore / 60000)} 分`;
  }

  /** 上：睡眠时长折线；下：鼾声分钟柱。两图共用一个横轴。 */
  private drawTrend(): void {
    const w: number = this.trendCtx.width;
    const h: number = this.trendCtx.height;
    if (w <= 0 || h <= 0) {
      return;
    }
    const c: CanvasRenderingContext2D = this.trendCtx;
    c.clearRect(0, 0, w, h);
    c.fillStyle = ThemeManager.hex('cardSoft');
    c.fillRect(0, 0, w, h);
    const pts: NightPoint[] = this.windowPoints();
    if (pts.length === 0) {
      c.fillStyle = ThemeManager.hex('faint');
      c.font = '12px sans-serif';
      c.fillText('这段时间还没有夜里记录', 12, h / 2);
      return;
    }
    const left: number = 34;
    const right: number = w - 8;
    const topH: number = (h - 26) * 0.62;
    const gapY: number = 14;
    const botTop: number = topH + gapY;
    const botH: number = h - botTop - 18;

    // 横轴按日期定位：30 天窗口里只有 3 晚记录时，三点要挤在最后几天，
// 不能均分到整条轴——那会把“两天”画成“一个月”。
    const n: number = pts.length;
    const nowDay: number = dayStartMsLocal(Date.now());
    const winFrom: number = nowDay - (this.trendDays - 1) * 86400000;
    const winSpan: number = Math.max(86400000, nowDay - winFrom);
    const xOf = (i: number): number => {
      const r: number = (pts[i].dayMs - winFrom) / winSpan;
      return left + Math.min(1, Math.max(0, r)) * (right - left);
    };
    const barGap: number = (right - left) / (this.trendDays > 30 ? 26 : this.trendDays);
    // 柱宽不能超过相邻两晚的间距：数据一多（例如 90 天里天天有记录）
    // 固定宽度会让柱子连成一片色块，看上去像一条连续的鼾声带
    let minGapPx: number = barGap;
    for (let i = 1; i < n; i++) {
      minGapPx = Math.min(minGapPx, xOf(i) - xOf(i - 1));
    }

    // 上：睡眠时长，0-12 小时
    const maxH: number = 12 * 3600000;
    c.strokeStyle = '#DCD7E8';
    c.lineWidth = 1;
    for (let k = 0; k <= 2; k++) {
      const v: number = maxH * k / 2;
      const y: number = topH - (v / maxH) * (topH - 10);
      c.beginPath();
      c.moveTo(left, y);
      c.lineTo(right, y);
      c.stroke();
      c.fillStyle = ThemeManager.hex('faint');
      c.font = '9px sans-serif';
      c.fillText(`${Math.round(v / 3600000)}h`, 4, y + 3);
    }
    c.strokeStyle = ThemeManager.hex('primary');
    c.lineWidth = 1.6;
    c.beginPath();
    let prev: number = -1;
    for (let i = 0; i < n; i++) {
      if (!pts[i].valid) {
        continue;
      }
      const y: number = topH - Math.min(1, pts[i].sleepMs / maxH) * (topH - 10);
      // 中间缺记录的日子不能连成一条“一直睡着”的线，断段
      if (prev >= 0 && pts[i].dayMs - pts[prev].dayMs <= 1.5 * 86400000) {
        c.lineTo(xOf(i), y);
      } else {
        c.moveTo(xOf(i), y);
      }
      prev = i;
    }
    c.stroke();
    for (let i = 0; i < n; i++) {
      if (pts[i].maxSessionMs <= 0) {
        continue;
      }
      const y: number = topH - Math.min(1, pts[i].sleepMs / maxH) * (topH - 10);
      c.beginPath();
      c.fillStyle = pts[i].valid ? ThemeManager.hex('primary') : '#C9C3D8';
      c.arc(xOf(i), y, n > 30 ? 1.6 : 2.6, 0, Math.PI * 2);
      c.fill();
    }

    // 下：鼾声分钟柱
    c.strokeStyle = '#DCD7E8';
    c.lineWidth = 1;
    c.beginPath();
    c.moveTo(left, botTop + botH);
    c.lineTo(right, botTop + botH);
    c.stroke();
    let maxSnore: number = 10;
    for (let i = 0; i < n; i++) {
      maxSnore = Math.max(maxSnore, Math.round(pts[i].snoreMs / 60000));
    }
    maxSnore = Math.ceil(maxSnore / 10) * 10;
    const barW: number = Math.max(1.5, Math.min(14, minGapPx * 0.55));
    for (let i = 0; i < n; i++) {
      const v: number = Math.round(pts[i].snoreMs / 60000);
      if (pts[i].maxSessionMs <= 0) {
        continue;
      }
      const bh: number = v === 0 ? 0 : Math.max(1, v / maxSnore * (botH - 8));
      c.fillStyle = pts[i].valid ? ThemeManager.hex('violet') : '#D8D2E6';
      c.fillRect(xOf(i) - barW / 2, botTop + botH - bh, barW, bh);
    }
    c.fillStyle = ThemeManager.hex('faint');
    c.font = '9px sans-serif';
    c.fillText(`${maxSnore}分`, 2, botTop + 8);

    // 横轴日期：有记录的每天标一天，窗口首尾作为兜底补位；
    // 位置冲突就少标一个，绝不叠字（旧版“逐点标 + 首尾标”两套规则会互相压。
    c.fillStyle = ThemeManager.hex('sub');
    c.font = '9px sans-serif';
    const dFrom: string = `${new Date(winFrom).getMonth() + 1}-${p2(new Date(winFrom).getDate())}`;
    const dTo: string = `${new Date(nowDay).getMonth() + 1}-${p2(new Date(nowDay).getDate())}`;
    const used: number[] = [];
    const place = (text: string, cx: number): void => {
      const x: number = Math.min(right - 24, Math.max(left, cx - 12));
      for (let k = 0; k < used.length; k++) {
        if (Math.abs(used[k] - x) < 34) {
          return;
        }
      }
      used.push(x);
      c.fillText(text, x, h - 5);
    };
    for (let i = 0; i < n; i++) {
      if (pts[i].maxSessionMs <= 0) {
        continue;
      }
      place(pts[i].day.substring(5), xOf(i));
    }
    place(dFrom, left + 12);
    place(dTo, right - 12);
  }

  private setRange(days: number): void {
    this.trendDays = days;
    setTimeout(() => {
      this.drawTrend();
    }, 30);
    log('night_trend_range', days);
  }

  // ---------- N3 给医生的一页 ----------

  private async generatePdf(): Promise<void> {
    if (this.pdfBusy) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    this.pdfBusy = true;
    this.pdfMsg = '正在画图…';
    try {
      const pts: NightPoint[] = this.points;
      const rep: NightReport = NightSheet.report(pts, this.trendDays === 90 ? 30 : this.trendDays);
      const pages: NightSheetPage[] = NightSheet.render(rep, 2);
      const pdf: Uint8Array = NightSheet.pdf(rep, pages);
      const name: string = `睡眠记录-${rep.from}至${rep.to}.pdf`;
      const path: string = `${Export.dir(ctx)}/${name}`;
      const f: fileIo.File = fileIo.openSync(path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, pdf.buffer.slice(pdf.byteOffset, pdf.byteOffset + pdf.byteLength));
      fileIo.closeSync(f);
      // 预览：把两页 JPEG 解成 PixelMap
      for (let i = 0; i < this.pdfThumbs.length; i++) {
        this.pdfThumbs[i].release();
      }
      this.pdfThumbs = [];
      for (let i = 0; i < pages.length; i++) {
        const buf: ArrayBuffer = pages[i].jpeg.buffer.slice(
          pages[i].jpeg.byteOffset, pages[i].jpeg.byteOffset + pages[i].jpeg.byteLength);
        const src: image.ImageSource = image.createImageSource(buf);
        const pm: image.PixelMap = await src.createPixelMap();
        this.pdfThumbs.push(pm);
      }
      this.pdfPath = path;
      this.pdfMsg = `${name} · ${Math.round(pdf.length / 1024)}KB · 共 ${pages.length} 页`;
      log('night_pdf', `${name}:${pdf.length}:${pages.length}p`);
    } catch (e) {
      this.pdfMsg = `生成失败：${(e as Error).message ? (e as Error).message : e}`;
      log('night_pdf_error', `${e}`);
    }
    this.pdfBusy = false;
  }

  /** 先把 PDF 送系统分享；不支持就退回复制路径，保证拿得到文件。 */
  private async sharePdf(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.pdfPath === '') {
      return;
    }
    let uri: string = '';
    try {
      uri = fileUri.getUriFromPath(this.pdfPath);
    } catch (e) {
      uri = '';
    }
    if (uri !== '') {
      const want: Want = {
        action: 'ohos.want.action.sendData',
        type: 'application/pdf',
        parameters: { 'ability.params.stream': [uri] },
      };
      try {
        await ctx.startAbility(want);
        this.pdfMsg = '已调起分享';
        return;
      } catch (e) {
        log('night_pdf_share_error', `${e}`);
      }
    }
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, this.pdfPath);
      await pasteboard.getSystemPasteboard().setData(data);
      this.pdfMsg = `分享面板不可用，文件路径已复制：${this.pdfPath}`;
    } catch (e) {
      this.pdfMsg = `文件在 ${this.pdfPath}`;
    }
  }

  /** 整段导出并分享一条事件（原版 NightShare.exportClip）；文件名用中文可读。 */
  private async exportClip(s: SleepSession, e: SleepEvent): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    this.msg = '正在导出…';
    try {
      this.msg = await NightShare.clip(ctx, s, e, eventLabel(e));
    } catch (err) {
      log('night_share_clip_error', `${err}`);
      this.msg = '导出失败，检查存储空间后重试';
    }
    this.uiRev++;
  }

  /**
   * 分享最近 7 天里最响的一段鼾声（对齐原版 NightShare.export 的“给医生听一段”）。
   * 挑最响而不是随便一段：医生要判断的是典型呼吸周期，开头那几秒经常是翻身噪声。
   */
  private async shareSnore(): Promise<void> {
    if (this.snoreBusy) {
      return;
    }
    this.snoreBusy = true;
    this.snoreMsg = '正在挑最响的一段…';
    const ctx = getContext() as common.UIAbilityContext;
    const from: number = Date.now() - 7 * 86400000;
    const list: SleepSession[] = [];
    for (let i = 0; i < this.sessions.length; i++) {
      if (this.sessions[i].endMs >= from) {
        list.push(this.sessions[i]);
      }
    }
    try {
      this.snoreMsg = await NightShare.loudestSnore(ctx, list);
    } catch (e) {
      log('night_share_snore_error', `${e}`);
      this.snoreMsg = '导出失败，检查存储空间后重试';
    }
    this.snoreBusy = false;
    this.uiRev++;
  }

  private async pushWeek(r: NightWeekReport): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    const res: string = await NightWeek.push(ctx, r);
    this.msg = `${r.label} ${res}`;
    this.uiRev++;
  }

  @Builder
  pendingCard(s: SleepSession) {
    Column({ space: 7 }) {
      Text(`帮我确认 ${this.pendingCount(s)} 段：是鼾声还是人声？`)
        .fontSize(12).fontColor(AppColors.amber).fontWeight(FontWeight.Medium).width('100%')
      ForEach(this.pendingTop(s), (e: SleepEvent) => {
        Row({ space: 6 }) {
          Text(`${clock(e.startMs)}-${clock(e.endMs)}`).fontSize(10).fontColor(AppColors.sub).width(92)
          Button(this.playingId === `${s.id}_p_${e.clip}` ? '停止' : '试听')
            .height(26).width(46).fontSize(10).padding(0)
            .backgroundColor(this.playingId === `${s.id}_p_${e.clip}` ? AppColors.amberSoft : AppColors.blueSoft)
            .fontColor(this.playingId === `${s.id}_p_${e.clip}` ? AppColors.amber : AppColors.blue)
            .borderRadius(13)
            .onClick(() => {
              const ctx = getContext() as common.UIAbilityContext;
              this.playPath(SleepStore.clipAbs(ctx, s, e.clip), `${s.id}_p_${e.clip}`);
            })
          Button('鼾声').height(26).fontSize(10).padding(0).width(50)
            .backgroundColor(AppColors.violetSoft).fontColor(AppColors.violet).borderRadius(13)
            .onClick(() => {
              this.confirmSound(s, e, true);
            })
          Button('人声').height(26).fontSize(10).padding(0).width(50)
            .backgroundColor(AppColors.successSoft).fontColor(AppColors.success).borderRadius(13)
            .onClick(() => {
              this.confirmSound(s, e, false);
            })
        }.width('100%')
      }, (e: SleepEvent) => `${s.id}_pending_${e.startMs}_${e.clip}_${e.feedback ?? ''}`)
      Row({ space: 6 }) {
        Button('其余按未识别声音').height(26).fontSize(10)
          .backgroundColor(AppColors.card).fontColor(AppColors.sub).borderRadius(13)
          .onClick(() => {
            this.ignorePending(s);
          })
        Blank()
      }.width('100%')
    }.width('100%').padding(11).borderRadius(12).backgroundColor(AppColors.amberSoft)
  }

  /** 这一夜出现过的、值得进图例的类别（没出现的不列，免得图例比图还长）。 */
  private legendKinds(s: SleepSession): string[] {
    const order: string[] = ['snore', 'cough', 'talk', 'break', 'loud', 'awake', 'gap'];
    const out: string[] = [];
    const events: SleepEvent[] = s.events ?? [];
    for (let i = 0; i < order.length; i++) {
      const k: string = order[i];
      if (events.some((e: SleepEvent): boolean => e.kind === k && e.feedback !== 'no')) {
        out.push(k);
      }
    }
    return out;
  }

  private legendLabel(kind: string): string {
    if (kind === 'snore') {
      return AppFlags.nightSharedRoom ? '卧室里的鼾声' : '鼾声';
    }
    if (kind === 'cough') {
      return AppFlags.nightSharedRoom ? '卧室里疑似咳嗽' : '咳嗽';
    }
    if (kind === 'talk') {
      return '人声';
    }
    if (kind === 'break') {
      return '鼾声中断';
    }
    if (kind === 'loud') {
      return '巨响';
    }
    if (kind === 'awake') {
      return '醒了';
    }
    return '没记录';
  }

  /** 地图右上角那句提示：新夜点圆点，旧夜（无响度）点时间位置。 */
  private mapLegendHint(s: SleepSession): string {
    const n: number = this.playableCount(s);
    if (this.envOf(s).length === 0) {
      return `${n} 段可听 · 点时间段试听`;
    }
    return `${n} 段可听 · 点圆点试听`;
  }

  @Builder
  nightMap(s: SleepSession) {
    Column({ space: 5 }) {
      Row({ space: 4 }) {
        Text('整夜声音地图').fontSize(11).fontWeight(FontWeight.Medium).fontColor(AppColors.sub).layoutWeight(1)
        Text(s.state === 'recording' ? '记录中，停止后定稿' :
          (this.playableCount(s) > 0 ?
            (this.mapLegendHint(s)) : '这一夜只记了响度，没留音频'))
          .fontSize(9).fontColor(AppColors.faint)
      }.width('100%')
      Stack({ alignContent: Alignment.TopStart }) {
        Canvas(this.mapCtxOf(s.id))
          .width('100%').height(112)
          .onReady(() => {
            this.drawMap(s);
          })
          .onAreaChange((_o: Area, n: Area) => {
            this.mapW = Number(n.width);
          })
          .onClick((ev: ClickEvent) => {
            this.onMapTap(s, ev.x);
          })
        // 刻度独立成一层，摆在地图下方 16vp 的带子里（原版也是单独的 16dp 文字层，
        // 画在 Canvas 里字会小到看不清）
        ForEach(this.ticksOf(s), (t: number) => {
          Text(this.tickText(s, t))
            .fontSize(9).fontColor(AppColors.faint)
            .position({ x: this.tickX(s, t), y: 114 })
        }, (t: number) => `${s.id}_tk_${t}`)
      }
      .width('100%').height(128).borderRadius(10).clip(true)
      .backgroundColor(AppColors.cardSoft)
      if (this.legendKinds(s).length > 0) {
        Flex({ wrap: FlexWrap.Wrap }) {
          ForEach(this.legendKinds(s), (k: string) => {
            Row({ space: 3 }) {
              Text('●').fontSize(9).fontColor(kindColor(k))
              Text(this.legendLabel(k)).fontSize(9).fontColor(AppColors.faint)
            }.margin({ right: 10, bottom: 2 })
          }, (k: string) => `${s.id}_lg_${k}`)
        }.width('100%')
      }
    }
    .width('100%').padding(8).borderRadius(10).backgroundColor(AppColors.bg)
  }

  @Builder
  eventRow(s: SleepSession, e: SleepEvent) {
    Column({ space: 4 }) {
      Row({ space: 8 }) {
        Text(eventLabel(e)).fontSize(11).fontColor(kindColor(e.kind)).width(94)
        // 只给开始时刻：结束时刻右边已经有“多久”了，两个都塞进这一行会把
        // “00:13-00:32”挤成两行（“00:13-0 / 0:32”），一行反而更难读
        Text(clock(e.startMs)).fontSize(10).fontColor(AppColors.sub).layoutWeight(1).maxLines(1)
        Text(eventDur(e.endMs - e.startMs)).fontSize(9).fontColor(AppColors.faint).width(48)
        if (e.clip !== '') {
          Button(this.playingId === `${s.id}_${e.clip}` ? '停止' : '试听')
            .height(26).width(46).fontSize(10).padding(0)
            .backgroundColor(this.playingId === `${s.id}_${e.clip}` ? AppColors.amberSoft : AppColors.blueSoft)
            .fontColor(this.playingId === `${s.id}_${e.clip}` ? AppColors.amber : AppColors.blue)
            .borderRadius(13)
            .onClick(() => {
              const ctx = getContext() as common.UIAbilityContext;
              // 列表里点试听，地图上跟着高亮同一条，两边对得上。
              this.mapSel = `${s.id}_${e.startMs}`;
              this.drawMap(s);
              this.playPath(SleepStore.clipAbs(ctx, s, e.clip), `${s.id}_${e.clip}`);
            })
          Button('存')
            .height(26).width(34).fontSize(10).padding(0)
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(13)
            .onClick(() => {
              this.exportClip(s, e);
            })
        }
      }.width('100%')
      if (e.kind === 'talk') {
        Text(e.label === 'pending' ? '待确认：点上方「帮我确认」' :
          (e.label === 'ignored' ? '未识别声音，不计入梦话' :
            (e.text !== '' ? `“${e.text}”` : (e.asrAt !== undefined ? '这段没识别出成句内容' : '待自动转写'))))
          .fontSize(11).fontColor(e.text !== '' ? AppColors.success : AppColors.faint)
          .width('100%').maxLines(3)
      }
      if (e.kind === 'loud' && e.clip === '') {
        Text(`比背景高 ${e.aboveDb ?? 0}dB · 这声没留片段（更早的记录只存了时间点）`)
          .fontSize(9).fontColor(AppColors.faint).width('100%')
      }
    }
    .width('100%').padding({ left: 10, right: 10, top: 7, bottom: 7 })
    .backgroundColor(AppColors.card).borderRadius(10)
    .border({ width: 1, color: AppColors.line })
  }

  @Builder
  chunkRow(s: SleepSession, c: SleepChunk) {
    Row({ space: 8 }) {
      Text(`#${c.index + 1}`).fontSize(10).fontColor(AppColors.faint).width(38)
      Text(`${clock(c.startMs)}-${clock(c.endMs)}`).fontSize(10).fontColor(AppColors.sub).layoutWeight(1)
      Text(bytesText(c.bytes)).fontSize(9).fontColor(AppColors.faint).width(54)
      Button(this.playingId === `${s.id}_${c.index}` ? '停止' : '试听')
        .height(26).width(46).fontSize(10).padding(0)
        .backgroundColor(this.playingId === `${s.id}_${c.index}` ? AppColors.amberSoft : AppColors.blueSoft)
        .fontColor(this.playingId === `${s.id}_${c.index}` ? AppColors.amber : AppColors.blue)
        .borderRadius(13)
        .onClick(() => {
          const ctx = getContext() as common.UIAbilityContext;
          this.playPath(SleepStore.abs(ctx, s, c), `${s.id}_${c.index}`);
        })
    }.width('100%').padding({ top: 5, bottom: 5 })
  }

  @Builder
  trendCard() {
    Column({ space: 8 }) {
      Row({ space: 6 }) {
        Text('睡眠趋势').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text).layoutWeight(1)
        ForEach([7, 30, 90], (d: number) => {
          Button(`${d}天`).height(26).fontSize(10).padding({ left: 10, right: 10 })
            .backgroundColor(this.trendDays === d ? AppColors.primary : AppColors.cardSoft)
            .fontColor(this.trendDays === d ? AppColors.onAccent : AppColors.sub).borderRadius(13)
            .onClick(() => {
              this.setRange(d);
            })
        }, (d: number) => `range_${d}_${this.trendDays}`)
      }.width('100%')
      Text(this.trendNote()).fontSize(10).fontColor(AppColors.sub).width('100%').maxLines(2)
      Canvas(this.trendCtx)
        .width('100%')
        .height(172)
        .borderRadius(10)
        .clip(true)
        .onReady(() => {
          this.drawTrend();
        })
      Text('上面是每晚真正睡着的时间（入睡→起床，扣掉半夜醒着），下面是疑似鼾声分钟；灰色点是记录不完整、没算进平均的夜')
        .fontSize(9).fontColor(AppColors.faint).width('100%')
    }
    .width('100%').padding(12).borderRadius(AppMetrics.cardRadius)
    .backgroundColor(AppColors.card)
    .border({ width: 1, color: AppColors.line })
  }

  /**
   * 最近几晚：上床/入睡/起床一眼对照，可手动改。
   * 自动定位靠“动手机”的信号，实在没有信号（手机放客厅、别人帮收）时，
   * 用户能自己把时间改对——原版 NightTimes 的 editedOnset/editedWake 就是干这个。
   */
  @Builder
  nightsCard() {
    Column({ space: 6 }) {
      Row({ space: 6 }) {
        Text('最近几晚').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text).layoutWeight(1)
        Text('点“改”修正入睡/起床').fontSize(9).fontColor(AppColors.faint)
      }.width('100%')
      ForEach(this.recentPoints(), (n: NightPoint) => {
        Column({ space: 8 }) {
          Row({ space: 8 }) {
            Column({ space: 2 }) {
              Text(`${n.day.substring(5)} ${n.valid ? '' : '（记录不足）'}`)
                .fontSize(11).fontColor(n.valid ? AppColors.text : AppColors.faint)
              Text(`上床 ${hhmmText(n.bedMs)} · 入睡 ${n.onsetEstimated ? '约' : ''}${hhmmText(n.onsetMs)} · ` +
                `起床 ${n.wakeEstimated ? '约' : ''}${hhmmText(n.wakeMs)}`)
                .fontSize(10).fontColor(AppColors.sub)
              Text(`睡着 ${durText(n.sleepMs)} · 鼾声 ${Math.round(n.snoreMs / 60000)} 分 · 醒来 ${n.awakeCount} 次`)
                .fontSize(10).fontColor(AppColors.sub)
              if (n.breaks > 0 || n.gapCount > 0 || n.turns > 0) {
                Text(SleepPage.nightDetail(n)).fontSize(10).fontColor(AppColors.faint)
              }
            }.alignItems(HorizontalAlign.Start).layoutWeight(1)
            Button('改').height(26).fontSize(10).padding({ left: 12, right: 12 })
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.primary).borderRadius(13)
              .onClick(() => {
                this.editDay = n.day;
                this.editOnsetText = hhmmText(n.onsetMs);
                this.editWakeText = hhmmText(n.wakeMs);
              })
          }.width('100%').alignItems(VerticalAlign.Center)

          if (this.editDay === n.day) {
            Column({ space: 6 }) {
              Row({ space: 6 }) {
                Text('入睡').fontSize(10).fontColor(AppColors.sub).width(30)
                TextInput({ text: $$this.editOnsetText, placeholder: '如 23:40' })
                  .height(32).fontSize(12).layoutWeight(1)
                  .fontColor(AppColors.text).placeholderColor(AppColors.faint)
                  .backgroundColor(AppColors.cardSoft).borderRadius(9).border({ width: 1, color: AppColors.line })
                Text('起床').fontSize(10).fontColor(AppColors.sub).width(30)
                TextInput({ text: $$this.editWakeText, placeholder: '如 7:30' })
                  .height(32).fontSize(12).layoutWeight(1)
                  .fontColor(AppColors.text).placeholderColor(AppColors.faint)
                  .backgroundColor(AppColors.cardSoft).borderRadius(9).border({ width: 1, color: AppColors.line })
              }.width('100%')
              Row({ space: 8 }) {
                Button('保存').height(28).fontSize(11).layoutWeight(1)
                  .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(14)
                  .onClick(() => {
                    this.saveEdit(n);
                  })
                Button('恢复自动').height(28).fontSize(11).layoutWeight(1)
                  .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(14)
                  .onClick(() => {
                    const ctx = getContext() as common.UIAbilityContext;
                    NightTrend.saveOverride(ctx, n.day, 0, 0);
                    this.editDay = '';
                    this.load();
                    this.uiRev++;
                  })
                Button('取消').height(28).fontSize(11).layoutWeight(1)
                  .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(14)
                  .onClick(() => {
                    this.editDay = '';
                  })
              }.width('100%')
            }
            .width('100%').padding(8).borderRadius(8).backgroundColor(AppColors.cardSoft)
          }
        }
        .width('100%').padding(8).borderRadius(10).backgroundColor(AppColors.cardSoft)
        .alignItems(HorizontalAlign.Start)
      }, (n: NightPoint) => `${n.day}_${n.sleepMs}_${this.editDay}_${this.uiRev}`)
    }
    .width('100%').padding(12).borderRadius(AppMetrics.cardRadius)
    .backgroundColor(AppColors.card)
    .border({ width: 1, color: AppColors.line })
  }

  /** 最近有记录的五晚（新到旧）。 */
  private recentPoints(): NightPoint[] {
    const out: NightPoint[] = [];
    for (let i = this.points.length - 1; i >= 0 && out.length < 5; i--) {
      if (this.points[i].maxSessionMs > 0) {
        out.push(this.points[i]);
      }
    }
    return out;
  }

  /**
   * 鼾声中断提示（对齐原版 NightHome.BreakNotice）：放在这一夜报告的最上面，
   * 30 天最多一次，可以「不再提示」。文案与开关都在 NightBreak 里统一管。
   */
  @Builder
  breakNoticeCard() {
    Column({ space: 6 }) {
      Text(BREAK_NOTICE).fontSize(11).fontColor(AppColors.text).width('100%').lineHeight(17)
      Row() {
        Blank()
        Text('不再提示')
          .fontSize(10).fontColor(AppColors.primary)
          .onClick(() => {
            const ctx = getContext() as common.UIAbilityContext;
            NightBreak.mute(ctx);
            this.breakDay = '';
            this.breakId = '';
            this.msg = '已不再提示鼾声中断';
          })
      }.width('100%')
    }
    .width('100%').padding(10).backgroundColor(AppColors.primarySoft).borderRadius(10)
  }

  /** 一晚的补充指标：中断/缺口/翻身。任何一项为 0 都不写，免得每行都挂一串 0 次。 */
  private static nightDetail(n: NightPoint): string {
    const out: string[] = [];
    if (n.breaks > 0) {
      out.push(`疑似鼾声中断 ${n.breaks} 次`);
    }
    if (n.gapCount > 0) {
      out.push(`记录缺口 ${Math.round(n.gapMs / 60000)} 分`);
    }
    if (n.turns > 0) {
      out.push(`翻身 ${n.turns} 次`);
    }
    return out.join(' · ');
  }

  private saveEdit(n: NightPoint): void {
    const ctx = getContext() as common.UIAbilityContext;
    const onset: number = this.parseClock(n.day, this.editOnsetText, true);
    const wake: number = this.parseClock(n.day, this.editWakeText, false);
    if (onset <= 0 || wake <= 0) {
      this.msg = '时间格式写成 23:40 这样';
      return;
    }
    if (wake <= onset) {
      this.msg = '起床要晚于入睡';
      return;
    }
    NightTrend.saveOverride(ctx, n.day, onset, wake);
    this.editDay = '';
    this.msg = '已按你改的时间重算';
    this.load();
    this.uiRev++;
  }

  /** "23:40" → 毫秒。入睡在中午之后算前一晚（夜是跨日的），起床按起床日当天。 */
  private parseClock(day: string, text: string, isOnset: boolean): number {
    const m: RegExpMatchArray | null = text.trim().match(/^(\d{1,2})[:：](\d{1,2})$/);
    if (m === null) {
      return 0;
    }
    const h: number = Number.parseInt(m[1], 10);
    const mi: number = Number.parseInt(m[2], 10);
    if (h > 23 || mi > 59) {
      return 0;
    }
    const base: Date = new Date(`${day}T00:00:00`);
    if (isOnset && h >= 12) {
      base.setDate(base.getDate() - 1);
    }
    return base.getTime() + h * 3600000 + mi * 60000;
  }

  @Builder
  weekCard(r: NightWeekReport) {
    Column({ space: 4 }) {
      Row({ space: 6 }) {
        Text(`${r.label} · ${r.nights} 晚`).fontSize(11).fontColor(AppColors.violet).layoutWeight(1)
        Button('推送').height(24).fontSize(10).padding({ left: 10, right: 10 })
          .backgroundColor(AppColors.violetSoft).fontColor(AppColors.violet).borderRadius(12)
          .onClick(() => {
            this.pushWeek(r);
          })
      }.width('100%')
      Text(`平均睡眠 ${durText(r.avgSleepMs)} · 鼾声共 ${Math.round(r.snoreMs / 60000)} 分 · ` +
        `咳嗽 ${r.cough} 次 · 人声 ${r.talk} 段`).fontSize(10).fontColor(AppColors.sub).width('100%')
      Text(r.finding).fontSize(10).fontColor(AppColors.text).width('100%').maxLines(3)
    }
    .width('100%').padding(10).backgroundColor(AppColors.violetSoft).borderRadius(10)
  }

  @Builder
  doctorCard() {
    Column({ space: 8 }) {
      Text('给医生的一页').fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text).width('100%')
      Text(`最近 ${this.trendDays === 90 ? 30 : this.trendDays} 天的作息、鼾声、咳嗽，A4 报告（明细多时两页）；` +
        '写着「仅供参考，不是医疗检查结果」')
        .fontSize(10).fontColor(AppColors.sub).width('100%').maxLines(2)
      Row({ space: 8 }) {
        Button(this.pdfBusy ? '生成中…' : '生成 PDF').height(30).fontSize(11)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(15)
          .enabled(!this.pdfBusy)
          .onClick(() => {
            this.generatePdf();
          })
        if (this.pdfPath !== '') {
          Button('分享 / 保存').height(30).fontSize(11)
            .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(15)
            .onClick(() => {
              this.sharePdf();
            })
        }
        Button(this.snoreBusy ? '导出中…' : '分享一段鼾声').height(30).fontSize(11)
          .backgroundColor(AppColors.amberSoft).fontColor(AppColors.amber).borderRadius(15)
          .enabled(!this.snoreBusy)
          .onClick(() => {
            this.shareSnore();
          })
        Blank()
      }.width('100%')
      if (this.pdfThumbs.length > 0) {
        Row({ space: 8 }) {
          ForEach(this.pdfThumbs, (pm: image.PixelMap, i: number) => {
            Image(pm)
              .layoutWeight(1)
              .aspectRatio(595 / 842)
              .borderRadius(6)
              .border({ width: 1, color: AppColors.line })
          }, (pm: image.PixelMap, i: number) => `pdf_${i}_${this.pdfPath}`)
        }.width('100%')
      }
      if (this.pdfMsg !== '') {
        Text(this.pdfMsg).fontSize(9).fontColor(AppColors.faint).width('100%').maxLines(2)
      }
      if (this.snoreMsg !== '') {
        Text(this.snoreMsg).fontSize(9).fontColor(AppColors.faint).width('100%').maxLines(2)
      }
    }
    .width('100%').padding(12).borderRadius(AppMetrics.cardRadius)
    .backgroundColor(AppColors.card)
    .border({ width: 1, color: AppColors.line })
  }

  onBackPress(): boolean {
    Nav.backOrHome();
    return true;
  }

  build() {
    Column({ space: 10 }) {
      AppHeader({
        title: '夜间睡眠',
        subtitle: '鼾声 / 咳嗽 / 夜间人声，只存事件片段，不保存整夜音频；锁屏继续。',
        back: true,
        actionText: '刷新',
        onBack: () => {
          Nav.backOrHome();
        },
        onAction: () => {
          this.load();
        }
      })

      if (this.msg !== '') {
        Text(this.msg).fontSize(10).fontColor(AppColors.blue).width('100%').maxLines(3)
      }

      if (!this.loaded) {
        Text('读取报告…').fontSize(11).fontColor(AppColors.faint).width('100%').padding(12)
      } else if (this.sessions.length === 0) {
        EmptyState({
          title: '还没有夜间监测记录',
          hint: '回录音页点「开始睡眠监测」，今晚就能识别。'
        })
      }
      Scroll() {
        Column({ space: 10 }) {
          if (this.asrNote !== '') {
            Text(this.asrNote).fontSize(10).fontColor(AppColors.blue).width('100%')
              .padding({ left: 10, right: 10, top: 6, bottom: 6 })
              .backgroundColor(AppColors.blueSoft).borderRadius(8)
          }
          this.trendCard()
          if (this.dreamSession() !== undefined) {
            this.dreamCard()
          }
          this.nightsCard()
          this.doctorCard()
          if (this.weeks.length > 0) {
            Column({ space: 8 }) {
              Text('周报（周一起算，够 3 晚才出稿）')
                .fontSize(11).fontColor(AppColors.sub).width('100%')
              ForEach(this.weeks.slice(0, 4), (r: NightWeekReport) => {
                this.weekCard(r)
              }, (r: NightWeekReport) => `week_${r.label}_${r.at}`)
              Text(`本周 ${this.weekNote.split('/')[0]} 晚（可用 ${this.weekNote.split('/')[1]} 晚）`)
                .fontSize(9).fontColor(AppColors.faint).width('100%')
            }
            .width('100%').padding(12).borderRadius(AppMetrics.cardRadius)
            .backgroundColor(AppColors.card)
            .border({ width: 1, color: AppColors.line })
          } else {
            Column({ space: 6 }) {
              Text('周报').fontSize(11).fontColor(AppColors.sub).width('100%')
              Text(`本周 ${this.weekNote.split('/')[0]} 晚有记录，其中可用 ${this.weekNote.split('/')[1]} 晚；` +
                '满 3 个可用夜后，下周一 09:00 后自动出稿；推坚果云受「推送里包含夜里」控制。')
                .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
            }
            .width('100%').padding(12).borderRadius(AppMetrics.cardRadius)
            .backgroundColor(AppColors.card)
            .border({ width: 1, color: AppColors.line })
          }
          ForEach(this.shownSessions(), (s: SleepSession) => {
            Column({ space: 8 }) {
              Row({ space: 6 }) {
                Text(`${s.auto ? (s.confirmed ? '自动 · ' : '自动暂定 · ') : ''}${dateShort(s.startMs)} 起`)
                  .fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text).layoutWeight(1)
                StatusPill({
                  label: s.state === 'recording' ? '监测中' : (s.state === 'error' ? '异常' : '已完成'),
                  tone: s.state === 'recording' ? 'warn' : (s.state === 'error' ? 'danger' : 'success')
                })
              }.width('100%')
              Text(s.source === 'pcm-events' ? summaryText(s) : '旧版整夜录音（无事件分析）')
                .fontSize(11).fontColor(s.source === 'pcm-events' ? AppColors.violet : AppColors.faint)
                .width('100%').lineHeight(17)
              Text(`记录 ${durText(s.endMs - s.startMs)} · ${(s.events?.length ?? 0)} 个事件 · ${(s.chunks.length)} 个旧录音分片 · ${bytesText(s.bytes)}`)
                .fontSize(9).fontColor(AppColors.faint).width('100%')
              if (this.breakDay !== '' &&
                (this.breakId !== '' ? s.id === this.breakId : NightBreak.dayOfKey(s.id) === this.breakDay)) {
                this.breakNoticeCard()
              }
              if (s.auto === true && s.state === 'done') {
                Row({ space: 6 }) {
                  Text(s.feedback === 'slept' ? '早上已确认：睡了' :
                    (s.feedback === 'awake' ? '早上已确认：没睡/只是躺着' : '这夜算睡了吗？'))
                    .fontSize(11).fontColor(AppColors.violet).layoutWeight(1)
                  Button('睡了').height(28).width(54).fontSize(10).padding(0)
                    .backgroundColor(s.feedback === 'slept' ? AppColors.violet : AppColors.violetSoft)
                    .fontColor(s.feedback === 'slept' ? AppColors.onAccent : AppColors.violet).borderRadius(14)
                    .onClick(() => {
                      this.setFeedback(s, true);
                    })
                  Button('没睡').height(28).width(54).fontSize(10).padding(0)
                    .backgroundColor(s.feedback === 'awake' ? AppColors.sub : AppColors.cardSoft)
                    .fontColor(s.feedback === 'awake' ? AppColors.onAccent : AppColors.sub).borderRadius(14)
                    .onClick(() => {
                      this.setFeedback(s, false);
                    })
                }.width('100%')
              }
              Row({ space: 8 }) {
                // 自动转写跑完后这个按钮就是噪音：4 夜并排 4 个「重新转写」，
                // 每屏都在重复同一件事。只在真有欠账时才出现。
                if (SleepAsr.pending(s).length > 0) {
                  // 文案别说成“要你点”：页面一打开就在自动转，这个按钮只是失败后的补救口。
                  Button(this.transcribing ? '自动转写中…' : `还有 ${SleepAsr.pending(s).length} 段待转，点这里重试`)
                    .height(32).fontSize(11)
                    .backgroundColor(AppColors.cardSoft).fontColor(this.transcribing ? AppColors.faint : AppColors.primary)
                    .borderRadius(16)
                    .enabled(!this.transcribing)
                    .onClick(() => {
                      this.transcribeTalk(s);
                    })
                }
                Button('删除整夜').height(32).fontSize(11)
                  .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(16)
                  .onClick(() => {
                    this.remove(s);
                  })
                Blank()
              }.width('100%')
              if (s.events !== undefined && s.events.length > 0) {
                if (this.nightIsOpen(s.id)) {
                  this.nightMap(s)
                  if (this.pendingCount(s) > 0) {
                    this.pendingCard(s)
                  }
                  ForEach(this.mainEvents(s), (e: SleepEvent) => {
                    this.eventRow(s, e)
                  }, (e: SleepEvent) => `${s.id}_${e.kind}_${e.startMs}_${e.clip}_${e.text}_${e.mine}_${e.speaker}_${e.label}_${e.feedback ?? ''}`)
                  if (this.noiseEvents(s).length > 0) {
                    Row({ space: 6 }) {
                      Text(this.noiseText(s)).fontSize(9).fontColor(AppColors.faint).layoutWeight(1)
                      if (this.hasForeignPlayback(s)) {
                        Button('其实是我们说话').height(26).fontSize(10).padding({ left: 10, right: 10 })
                          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.primary).borderRadius(13)
                          .onClick(() => {
                            this.markPlaybackAsTalk(s);
                          })
                      }
                      if (this.noiseSpoken(s).length > 0) {
                        Button(this.noiseOpen.indexOf(s.id) >= 0 ? '收起' : '看内容')
                          .height(26).fontSize(10).padding({ left: 12, right: 12 })
                          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.primary).borderRadius(13)
                          .onClick(() => {
                            this.toggleNoise(s.id);
                          })
                      }
                    }.width('100%').padding(8).backgroundColor(AppColors.bg).borderRadius(10)
                    if (this.breakClips(s).length > 0) {
                      Row({ space: 6 }) {
                        Blank()
                        Button(this.breakOpen.indexOf(s.id) >= 0 ? '收起中断' : `听中断 ${this.breakClips(s).length} 段`)
                          .height(26).fontSize(10).padding({ left: 12, right: 12 })
                          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.violet).borderRadius(13)
                          .onClick(() => {
                            this.toggleBreak(s.id);
                          })
                      }.width('100%').padding(8).backgroundColor(AppColors.bg).borderRadius(10)
                      if (this.breakOpen.indexOf(s.id) >= 0) {
                        ForEach(this.breakClips(s), (e: SleepEvent) => {
                          this.eventRow(s, e)
                        }, (e: SleepEvent) => `${s.id}_br_${e.startMs}_${e.clip}`)
                      }
                    }
                    if (this.noiseOpen.indexOf(s.id) >= 0) {
                      ForEach(this.noiseSpoken(s), (e: SleepEvent) => {
                        this.eventRow(s, e)
                      }, (e: SleepEvent) => `${s.id}_sp_${e.startMs}_${e.text}`)
                    }
                  }
                  Row({ space: 6 }) {
                    Blank()
                    Button('收起这一夜').height(26).fontSize(10).padding({ left: 12, right: 12 })
                      .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(13)
                      .onClick(() => {
                        this.toggleNight(s.id);
                      })
                  }.width('100%')
                } else {
                  // 折叠态：一行说清“点开能看什么”，页面从每夜 ~200vp 缩到一行。
                  Row({ space: 6 }) {
                    Text(this.foldSummary(s)).fontSize(9).fontColor(AppColors.faint)
                      .layoutWeight(1).maxLines(2)
                    Button('展开这一夜').height(28).fontSize(10).padding({ left: 12, right: 12 })
                      .backgroundColor(AppColors.cardSoft).fontColor(AppColors.primary).borderRadius(14)
                      .onClick(() => {
                        this.toggleNight(s.id);
                      })
                  }.width('100%').padding(8).backgroundColor(AppColors.bg).borderRadius(10)
                }
              }
              if (s.chunks.length > 0) {
                Text('旧版整夜录音分片（仅回放）').fontSize(9).fontColor(AppColors.faint).width('100%')
                ForEach(s.chunks, (c: SleepChunk) => {
                  this.chunkRow(s, c)
                }, (c: SleepChunk) => `${s.id}_${c.index}_${c.bytes}`)
              }
            }
            .width('100%').padding(14).borderRadius(AppMetrics.cardRadius)
            .backgroundColor(AppColors.card)
            .border({ width: 1, color: AppColors.line })
          }, (s: SleepSession) => `${s.id}_${s.state}_${s.auto}_${s.confirmed}_${s.feedback}_${s.events?.length ?? 0}_${s.chunks.length}_${s.bytes}_${this.uiRev}_${this.openedNights.indexOf(s.id)}`)
          if (this.moreNights() > 0) {
            Button(`查看更早的 ${this.moreNights()} 夜`)
              .width('100%').height(40).fontSize(11)
              .backgroundColor(AppColors.card).fontColor(AppColors.primary).borderRadius(12)
              .border({ width: 1, color: AppColors.line })
              .onClick(() => {
                this.nightsShown = this.nightsShown + 5;
              })
          }
          if (this.emptyNights() > 0) {
            Text(`另有 ${this.emptyNights()} 条短记录（自动暂定或几分钟就结束，没听到鼾声和人声，不计入统计）`)
              .fontSize(9).fontColor(AppColors.faint).width('100%').padding({ left: 4, right: 4, bottom: 8 })
          }
          Text('夜里的录音只存在手机里，推送只带文字。没确认的录音 7 天后删除，确认过的留 90 天，统计一直保留。结果由手机自动统计，仅供参考，不是医疗检查。')
            .fontSize(9).fontColor(AppColors.faint).width('100%').padding({ left: 4, right: 4, top: 2, bottom: 8 }).lineHeight(14)
        }.width('100%')
      }
      .layoutWeight(1)
      .width('100%')
      .scrollBar(BarState.Auto)
    }
    .padding(AppMetrics.pagePadding)
    .width('100%')
    .height('100%')
    .alignItems(HorizontalAlign.Start)
    .backgroundColor(AppColors.bg)
  }
}
