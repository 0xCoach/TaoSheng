/**
 * 夜间睡眠检测会话：AudioCapturer PCM（不是 AVRecorder/AAC）+ SleepDetectWorker。
 * 原版同一路 PCM 上做 2 秒窗音频分类和 VAD；这里保留同样的边界：
 *  - 不保存整夜音频，只保存鼾声/咳嗽/梦话事件片段；
 *  - App 被杀最多丢当前未落盘的事件片段，已完成事件仍在 meta.json。
 */
import { worker, MessageEvents, ErrorEvent } from '@kit.ArkTS';
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { PcmSink, Recorder } from './Recorder';
import { SleepEvent, SleepSession, SleepStore, SleepSummary } from './SleepStore';
import { EnvPoint, NightEnv } from './NightEnv';
import { SleepAudioDsp } from './SleepAudioDsp';
import { SleepLabelQueue } from './SleepLabelQueue';
import { Settings } from './Settings';
import { Sched } from './Sched';
import { NightBreak } from './NightBreak';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const MAX_SESSION_MS: number = 12 * 60 * 60 * 1000;
const READY_TIMEOUT_MS: number = 30000;
const STOP_TIMEOUT_MS: number = 20000;
/** 报告后处理版本：4 = 鼾声证据优先 + 强人声/媒体/待确认分离 + 用户确认反馈。 */
const LABEL_VERSION: number = 9;

/** 外放判定门槛：说话清楚、周期性低、鼾声分低，才算“像人声”的候选。 */
const MEDIA_SPEECH_MIN: number = 0.85;
const MEDIA_PER_MAX: number = 0.40;
const MEDIA_SNORE_MAX: number = 0.20;
const MEDIA_DUR_MIN: number = 2500;
/** 密度窗：前后各 5 分钟；窗内同性质段数够多才判外放。 */
const MEDIA_WIN_MS: number = 300000;
const MEDIA_NEAR_MIN: number = 5;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function stamp(ms: number): string {
  const d: Date = new Date(ms);
  const p = (n: number): string => n < 10 ? `0${n}` : `${n}`;
  return `${d.getFullYear()}${p(d.getMonth() + 1)}${p(d.getDate())}-${p(d.getHours())}${p(d.getMinutes())}${p(d.getSeconds())}`;
}

interface ReadyMsg {
  msgType: string;
  ok: boolean;
  loadMs: number;
  modelPath: string;
  windowSize: number;
  err: string;
}

interface InitMsg {
  msgType: string;
  context: common.Context;
  sessionDir: string;
  startMs: number;
  /** 用户确认反馈微调后的鼾声门槛。 */
  snoreVeto: number;
}

interface AudioPostMsg {
  msgType: string;
  samples: Float32Array;
  seq: number;
}

interface CtrlMsg {
  msgType: string;
}

interface EventMsg {
  msgType: string;
  kind: string;
  startMs: number;
  endMs: number;
  score: number;
  aboveDb: number;
  clip: string;
  bytes: number;
  text: string;
  snoreScore?: number;
  speechScore?: number;
  periodicity?: number;
}

interface DoneMsg {
  msgType: string;
  ok: boolean;
  snoreMs: number;
  coughCount: number;
  talkCount: number;
  loudCount: number;
  windows: number;
  err: string;
}

interface ErrorMsg {
  msgType: string;
  where: string;
  message: string;
}

interface TagMsg {
  msgType: string;
  w: number;
  db: number;
  bg: number;
  above: number;
  snore: number;
  cough: number;
  speech: number;
  rhythm: number;
  mod: number;
}

/** 检测线程每 5 秒推一条的响度点（整夜声音地图用）。 */
interface EnvMsg {
  msgType: string;
  at: number;
  peak: number;
  bg: number;
}

export class SleepTracker implements PcmSink {
  private recorder: Recorder = new Recorder();
  private ownsRecorder: boolean = true;
  private workerInstance: worker.ThreadWorker | undefined = undefined;
  private session: SleepSession | undefined = undefined;
  private active: boolean = false;
  /** 当前是否有一段“亮屏”还开着（熄屏时补结束时间）。 */
  private screenOpen: boolean = false;
  private ready: boolean = false;
  private stopping: boolean = false;
  /** 页面传下来的真实起床时刻；0 表示没传，收尾就用当前时间。 */
  private endAtHint: number = 0;
  private statusTimer: number = -1;
  private maxTimer: number = -1;
  private readyResolve: ((ok: boolean) => void) | undefined = undefined;
  private doneResolve: (() => void) | undefined = undefined;
  private onStatus: (s: string) => void = (_s: string): void => {};
  /** 录音时就判出“本人在说话”时回调（毫秒），用于当夜判断本人是否已起床。 */
  onSelfTalk: (durMs: number) => void = (_d: number): void => {};
  /** 每落一段鼾声就回调一次（结束时间），用于“本人醒着还在不在睡”的判定。 */
  onSnore: (atMs: number) => void = (_a: number): void => {};
  /** 翻身：传感器每秒都可能报，只做内存累加，30 秒 tick 才落一次盘。 */
  private turnPending: number = 0;
  /** 整夜响度点缓冲（5 秒一格），攒够 12 格写一次 env.jsonl。 */
  private envBuf: EnvPoint[] = [];

  isActive(): boolean {
    return this.active;
  }

  current(): SleepSession | undefined {
    return this.session;
  }

  onPcm(samples: Float32Array, seq: number): void {
    if (!this.active || !this.ready || this.workerInstance === undefined) {
      return;
    }
    const msg: AudioPostMsg = { msgType: 'audio', samples: samples, seq: seq };
    this.workerInstance.postMessage(msg);
  }

  private dbg(ctx: common.Context, key: string, value: string | number): void {
    if (this.session !== undefined) {
      SleepStore.debug(ctx, this.session.id, key, value);
    }
  }

  async start(ctx: common.Context, onStatus: (s: string) => void, auto: boolean = false,
    shared?: Recorder): Promise<boolean> {
    if (this.active) {
      return true;
    }
    this.onStatus = onStatus;
    const start: number = Date.now();
    const id: string = stamp(start);
    const dir: string = SleepStore.dir(ctx, id);
    try {
      if (!fileIo.accessSync(dir)) {
        fileIo.mkdirSync(dir, true);
      }
      for (const sub of ['events', 'talk']) {
        const p: string = `${dir}/${sub}`;
        if (!fileIo.accessSync(p)) {
          fileIo.mkdirSync(p, true);
        }
      }
    } catch (e) {
      log('sleep_tracker_dir_error', `${e}`);
      return false;
    }
    this.session = {
      id: id, startMs: start, endMs: start, chunks: [], bytes: 0, state: 'recording',
      events: [], summary: { snoreMs: 0, coughCount: 0, talkCount: 0, loudCount: 0, windows: 0 },
      source: 'pcm-events', auto: auto, confirmed: !auto,
    };
    SleepStore.save(ctx, this.session);
    // 新的一夜从空地图开始：上一夜的响度点不能混进来。
    this.envBuf = [];
    NightEnv.reset(ctx, id);
    this.dbg(ctx, 'start', `auto=${auto ? 1 : 0}:shared=${shared !== undefined ? 1 : 0}:dir=${dir}`);
    this.active = true;
    this.stopping = false;
    this.endAtHint = 0;
    this.ready = false;
    // 常驻采集时直接复用已激活的 AudioCapturer，锁屏/后台也能挂分析，不再新建麦克风。
    this.ownsRecorder = shared === undefined;
    if (shared !== undefined) {
      this.recorder = shared;
    } else {
      this.recorder = new Recorder();
    }
    try {
      if (shared !== undefined && shared.isRunning()) {
        shared.addSink(this);
        log('sleep_tracker_capture_shared', 1);
      } else {
        await this.recorder.init();
        await this.recorder.start(this);
        log('sleep_tracker_capture_started', 1);
      }
    } catch (e) {
      log('sleep_tracker_capture_error', `${e}`);
      this.active = false;
      if (this.session !== undefined) {
        this.session.state = 'error';
        SleepStore.save(ctx, this.session);
      }
      return false;
    }
    this.workerInstance = new worker.ThreadWorker('entry/ets/workers/SleepDetectWorker.ets', {
      name: 'taosheng-sleep',
    });
    this.workerInstance.onmessage = (e: MessageEvents) => {
      this.onWorkerMessage(e, ctx);
    };
    this.workerInstance.onerror = (e: ErrorEvent) => {
      log('sleep_worker_error', e.message);
      this.onStatus(`夜间检测线程异常：${e.message}`);
    };

    const readyOk: boolean = await new Promise<boolean>((resolve: (v: boolean) => void) => {
      this.readyResolve = resolve;
      const init: InitMsg = {
        msgType: 'init', context: ctx, sessionDir: dir, startMs: start,
        snoreVeto: Settings.effectiveSnoreVeto(),
      };
      this.workerInstance?.postMessage(init);
      setTimeout(() => {
        if (!this.ready) {
          resolve(false);
        }
      }, READY_TIMEOUT_MS);
    });
    if (!readyOk || this.workerInstance === undefined || this.session === undefined) {
      log('sleep_tracker_ready_fail', 1);
      if (this.session !== undefined) {
        this.session.state = 'error';
        SleepStore.save(ctx, this.session);
      }
      this.workerInstance?.terminate();
      this.workerInstance = undefined;
      this.active = false;
      if (this.ownsRecorder) {
        await this.recorder.release();
      } else {
        this.recorder.removeSink(this);
      }
      return false;
    }

    this.statusTimer = setInterval(() => {
      this.tick(ctx);
    }, 30000);
    this.maxTimer = setTimeout(() => {
      log('sleep_tracker_max', MAX_SESSION_MS);
      this.stop(ctx).then((s: SleepSession | undefined) => {
        this.onStatus(s !== undefined ? `已到 12 小时上限，自动停止：${s.events?.length ?? 0} 个事件` : '已到上限');
      });
    }, MAX_SESSION_MS);
    this.onStatus('夜间监测中：识别鼾声 / 咳嗽 / 梦话，锁屏继续');
    log('sleep_tracker_start', `${id}:${dir}`);
    return true;
  }

  private onWorkerMessage(e: MessageEvents, ctx: common.Context): void {
    const type: string = (e.data as Record<string, string>).msgType;
    if (type === 'ready') {
      const m: ReadyMsg = e.data as ReadyMsg;
      this.ready = m.ok;
      log('sleep_tracker_ready', `${m.ok ? 1 : 0}:${m.loadMs}:${m.err}`);
      this.dbg(ctx, 'ready', `${m.ok ? 1 : 0}:${m.loadMs}:${m.err}`);
      if (this.readyResolve !== undefined) {
        this.readyResolve(m.ok);
        this.readyResolve = undefined;
      }
      if (m.ok) {
        this.onStatus(`夜间模型就绪（${m.loadMs}ms），开始监测`);
      } else {
        this.onStatus(`夜间模型加载失败：${m.err}`);
      }
      return;
    }
    if (type === 'tag') {
      const m: TagMsg = e.data as TagMsg;
      // 每 30 秒一行的分类分数，落盘后不依赖 hilog 环形缓冲。
      this.dbg(ctx, 'tag', `w=${m.w}:db=${m.db}:bg=${m.bg}:above=${m.above}:` +
        `snore=${m.snore}:cough=${m.cough}:speech=${m.speech}:rhythm=${m.rhythm}:mod=${m.mod}`);
      return;
    }
    if (type === 'event') {
      const m: EventMsg = e.data as EventMsg;
      this.addEvent(ctx, m);
      return;
    }
    if (type === 'env') {
      const m: EnvMsg = e.data as EnvMsg;
      this.envBuf.push({ at: m.at, peak: m.peak, bg: m.bg });
      // 12 格 = 1 分钟写一次：一夜 480 次写文件，比每格都写省得多，
      // 被系统杀掉最多丢最后不到一分钟的响度，不影响地图形状。
      if (this.envBuf.length >= 12) {
        NightEnv.append(ctx, this.session !== undefined ? this.session.id : '', this.envBuf);
        this.envBuf = [];
      }
      return;
    }
    if (type === 'done') {
      const m: DoneMsg = e.data as DoneMsg;
      log('sleep_tracker_done', `${m.snoreMs}:${m.coughCount}:${m.talkCount}:${m.windows}`);
      this.dbg(ctx, 'done', `${m.snoreMs}:${m.coughCount}:${m.talkCount}:${m.windows}:${m.err}`);
      if (this.session !== undefined) {
        this.session.summary = {
          snoreMs: m.snoreMs, coughCount: m.coughCount, talkCount: m.talkCount,
          loudCount: m.loudCount, windows: m.windows,
        };
        SleepStore.save(ctx, this.session);
      }
      if (this.doneResolve !== undefined) {
        this.doneResolve();
        this.doneResolve = undefined;
      }
      return;
    }
    if (type === 'error') {
      const m: ErrorMsg = e.data as ErrorMsg;
      log('sleep_tracker_worker_error', `${m.where}:${m.message}`);
      this.dbg(ctx, 'worker_error', `${m.where}:${m.message}`);
      this.onStatus(`夜间检测异常：${m.where}`);
    }
  }

  /**
   * 录音时就给一段人声候选定人，不等用户打开报告页：
   *   命中我 → 梦话（并回调给页面，用于判断“本人是否已起床/在打电话”）；
   *   命中老婆或其他人 → 他人说话；
   *   没命中但声音明显高于背景、时长又短 → 疑似外放/音箱播报（语音助手在另一台手机上，
   *   通过音箱放出来的就是这种：响度大、一两句、后面没有对话延续）；
   *   其余留给报告侧复核。
   */
  private classifyNow(ctx: common.Context, e: SleepEvent): void {
    if (e.clip === '' || this.session === undefined) {
      return;
    }
    const dur: number = Math.max(0, e.endMs - e.startMs);
    const clipPath: string = SleepStore.clipAbs(ctx, this.session, e.clip);
    // 推理在 Worker 中完成；回包时事件可能已经入盘，因此这里更新后再显式保存一次。
    SleepLabelQueue.analyze(ctx, clipPath).then((feat) => {
      if (!feat.ok || !feat.vpReady || this.session === undefined) {
        return;
      }
      if (e.feedback !== undefined && e.feedback !== '') {
        return;
      }
      if (feat.name !== '') {
        e.speaker = feat.name;
        e.mine = feat.name === '我';
        e.label = e.mine ? 'talk' : 'other';
        if (e.mine) {
          this.onSelfTalk(dur);
        }
        log('sleep_talk_self', `${feat.name}:${feat.score.toFixed(3)}:${dur}`);
      } else if ((e.aboveDb ?? 0) >= 15 && dur <= 4000) {
        // 外部音箱播报：相对背景 ≥15dB、单句不超过 4 秒、声纹不命中。
        e.label = 'media';
        e.speaker = '疑似播报';
        log('sleep_talk_loud_media', `${e.aboveDb}:${dur}:${feat.score.toFixed(3)}`);
      } else {
        return;
      }
      SleepStore.save(ctx, this.session);
    }).catch((err: Error) => {
      log('sleep_talk_vp_now_error', `${err}`);
    });
  }

  private addEvent(ctx: common.Context, m: EventMsg): void {
    if (this.session === undefined) {
      return;
    }
    const events: SleepEvent[] = this.session.events ?? [];
    if (events.some((x: SleepEvent) => x.kind === m.kind && x.startMs === m.startMs && x.clip === m.clip)) {
      return;
    }
    const item: SleepEvent = {
      kind: m.kind, startMs: m.startMs, endMs: m.endMs, score: m.score,
      aboveDb: m.aboveDb, clip: m.clip, bytes: m.bytes, text: m.text, mine: false,
      snoreScore: m.snoreScore ?? 0, speechScore: m.speechScore ?? m.score,
      periodicity: m.periodicity ?? 0,
    };
    if (m.kind === 'talk') {
      // 录音时先只当候选；报告侧证据够才升为“夜间人声”，不够就请用户确认，
      // 不能像旧版那样把所有 VAD 段直接算成梦话。
      item.label = 'pending';
      // 落盘即判人：不等打开报告页。两人同床时，对方的说话不能算到本人头上。
      this.classifyNow(ctx, item);
    }
    events.push(item);
    events.sort((a: SleepEvent, b: SleepEvent) => a.startMs - b.startMs);
    this.session.events = events;
    this.session.bytes = (this.session.bytes ?? 0) + m.bytes;
    this.session.endMs = Math.max(this.session.endMs, m.endMs);
    SleepStore.save(ctx, this.session);
    const n: number = events.length;
    const s: SleepSummary = this.session.summary ?? { snoreMs: 0, coughCount: 0, talkCount: 0, loudCount: 0, windows: 0 };
    if (m.kind === 'snore') {
      s.snoreMs += Math.max(0, m.endMs - m.startMs);
      this.onSnore(m.endMs);
    } else if (m.kind === 'cough') {
      s.coughCount += 1;
    } else if (m.kind === 'talk') {
      s.pendingCount = (s.pendingCount ?? 0) + 1;
    } else if (m.kind === 'loud') {
      s.loudCount += 1;
    } else if (m.kind === 'snore_break') {
      // 中断带整段录音（安静前 5 秒 → 爆响后 8 秒），报告里可以直接回听确认，
      // 不再只是一个“用户没法核实”的次数（对齐原版卡 210 的 saveBreakClip）。
      s.snoreBreaks = (s.snoreBreaks ?? 0) + 1;
    }
    this.session.summary = s;
    SleepStore.save(ctx, this.session);
    this.onStatus(`夜间监测中：${n} 个事件（鼾 ${s.coughCount === 0 && s.snoreMs === 0 ? 0 : Math.round(s.snoreMs / 60000)} 分 / 咳 ${s.coughCount} / 夜间人声 ${s.talkCount} / 待确认 ${s.pendingCount ?? 0}）`);
    log('sleep_tracker_event', `${m.kind}:${m.startMs}:${m.endMs}:${n}`);
    this.dbg(ctx, 'event', `${m.kind}:${m.startMs}:${m.endMs}:${m.score}:${m.bytes}:${m.clip}`);
  }

  private tick(ctx: common.Context): void {
    if (!this.active || this.session === undefined) {
      return;
    }
    this.session.endMs = Date.now();
    if (this.turnPending > 0) {
      const s: SleepSummary = this.session.summary ?? { snoreMs: 0, coughCount: 0, talkCount: 0, loudCount: 0, windows: 0 };
      s.turnCount = (s.turnCount ?? 0) + this.turnPending;
      this.turnPending = 0;
      this.session.summary = s;
    }
    SleepStore.save(ctx, this.session);
    // 整夜录音是熄屏时唯一还在走的节拍：夜报到点出稿、推送就靠这里触发。
    // beat() 只做一次时间比较，IO 排到下一个事件循环，不会拖慢 30 秒心跳。
    Sched.beat(ctx);
  }

  /**
   * 记一次翻身。
   * 加速度计每 3 秒就能报一次动作，整夜上万次；如果每次落盘，事件文件会膨胀到几 MB、
   * 写 IO 把夜间录音拖慢。翻身只需要次数，不需要每一条时间点，所以只在内存累加。
   */
  markTurn(): void {
    if (!this.active || this.session === undefined) {
      return;
    }
    this.turnPending += 1;
  }

  /** 自动睡眠暂定期/确认后亮屏用机：只记一段 awake，不删整夜会话。 */
  markAwake(ctx: common.Context, startMs: number, endMs: number): boolean {
    if (this.session === undefined || !this.active || endMs <= startMs) {
      return false;
    }
    const events: SleepEvent[] = this.session.events ?? [];
    if (events.some((x: SleepEvent) => x.kind === 'awake' && x.startMs === startMs)) {
      return false;
    }
    const item: SleepEvent = {
      kind: 'awake', startMs: startMs, endMs: endMs, score: 0,
      aboveDb: 0, clip: '', bytes: 0, text: '', mine: false,
    };
    events.push(item);
    events.sort((a: SleepEvent, b: SleepEvent) => a.startMs - b.startMs);
    this.session.events = events;
    this.session.endMs = Math.max(this.session.endMs, endMs);
    const s: SleepSummary = this.session.summary ?? { snoreMs: 0, coughCount: 0, talkCount: 0, loudCount: 0, windows: 0 };
    s.awakeCount = (s.awakeCount ?? 0) + 1;
    s.awakeMillis = (s.awakeMillis ?? 0) + Math.max(0, endMs - startMs);
    this.session.summary = s;
    SleepStore.save(ctx, this.session);
    log('sleep_tracker_awake', `${startMs}:${endMs}:${s.awakeCount}`);
    this.dbg(ctx, 'awake', `${startMs}:${endMs}:${s.awakeCount}:${s.awakeMillis}`);
    return true;
  }

  /** 亮屏开始：先落一条占位，持续亮着就延长它，熄屏时由 closeScreen 收尾。 */
  markScreen(ctx: common.Context, startMs: number): boolean {
    if (this.session === undefined || !this.active) {
      return false;
    }
    const events: SleepEvent[] = this.session.events ?? [];
    if (this.screenOpen) {
      // 还亮着：只把内存里的结束时间往后推，不每次 tick 都写盘
      for (let i = events.length - 1; i >= 0; i--) {
        if (events[i].kind === 'screen') {
          events[i].endMs = startMs + 2000;
          return false;
        }
      }
    }
    const item: SleepEvent = {
      kind: 'screen', startMs: startMs, endMs: startMs + 2000, score: 0,
      aboveDb: 0, clip: '', bytes: 0, text: '', mine: false,
    };
    events.push(item);
    events.sort((a: SleepEvent, b: SleepEvent) => a.startMs - b.startMs);
    this.session.events = events;
    this.screenOpen = true;
    SleepStore.save(ctx, this.session);
    log('sleep_tracker_screen', `on:${startMs}`);
    return true;
  }

  /** 熄屏：把最后一条 screen 的结束时间补上（原版要求亮屏 ≥30 秒才算醒来证据）。 */
  closeScreen(ctx: common.Context, endMs: number): boolean {
    if (this.session === undefined || !this.screenOpen) {
      return false;
    }
    this.screenOpen = false;
    const events: SleepEvent[] = this.session.events ?? [];
    for (let i = events.length - 1; i >= 0; i--) {
      if (events[i].kind === 'screen') {
        if (endMs > events[i].endMs) {
          events[i].endMs = endMs;
          SleepStore.save(ctx, this.session);
        }
        log('sleep_tracker_screen', `off:${events[i].startMs}:${events[i].endMs}`);
        return true;
      }
    }
    return false;
  }

  /**
   * 落一条“醒来方向的信号”：拿起手机 pickup、拔掉充电线 unplug。
   * 原版起床判定靠的就是这类动作（WakeRules.POINT_KINDS），不是靠音频——
   * 人醒来会先动手机，这一下比任何声音特征都准。不落盘就等于每次都只能猜。
   */
  markSignal(ctx: common.Context, kind: string, startMs: number, endMs: number = 0): boolean {
    if (this.session === undefined || !this.active) {
      return false;
    }
    const s: number = startMs;
    const e: number = endMs > startMs ? endMs : startMs + 2000;
    const events: SleepEvent[] = this.session.events ?? [];
    // 同一动作重复上报（传感器连续帧）不重复记
    if (events.some((x: SleepEvent) => x.kind === kind && Math.abs(x.startMs - s) < 5000)) {
      return false;
    }
    const item: SleepEvent = {
      kind: kind, startMs: s, endMs: e, score: 0,
      aboveDb: 0, clip: '', bytes: 0, text: '', mine: false,
    };
    events.push(item);
    events.sort((a: SleepEvent, b: SleepEvent) => a.startMs - b.startMs);
    this.session.events = events;
    SleepStore.save(ctx, this.session);
    log('sleep_tracker_signal', `${kind}:${s}:${e}`);
    return true;
  }

  /** 自动进入后 20 分钟仍熄屏、未操作：从“暂定”转为“已确认”。 */
  markConfirmed(ctx: common.Context): boolean {
    if (this.session === undefined) {
      return false;
    }
    this.session.confirmed = true;
    this.session.auto = true;
    SleepStore.save(ctx, this.session);
    log('sleep_auto_confirm', this.session.id);
    this.dbg(ctx, 'confirmed', this.session.id);
    return true;
  }

  /** 700Hz 一阶低通能量占比；实现已移到 SleepAudioDsp，供睡眠标注 Worker 共用。 */
  static lowFreqRatio(x: Float32Array): number {
    return SleepAudioDsp.lowFreqRatio(x);
  }

  /** 10ms RMS 包络自相关峰值；实现已移到 SleepAudioDsp，供睡眠标注 Worker 共用。 */
  static periodicityOf(x: Float32Array): number {
    return SleepAudioDsp.periodicityOf(x);
  }

  /**
   * 疑似外放定性：认不出是谁 + 说话清楚 + 周期性低 + 鼾声分低，且处在语音密集时段。
   * 只动 label / speaker，绝不改 kind、startMs、endMs，睡眠时长与入睡点不受影响。
   * 两人聊天会被声纹认出来（命中我/老婆），不走这条，所以“密集”只作用在无主语音上。
   */
  static rejudgeMedia(list: SleepEvent[]): number {
    const pool: SleepEvent[] = list.filter((x: SleepEvent) => {
      if (x.kind !== 'talk' || (x.feedback !== undefined && x.feedback !== '')) {
        return false;
      }
      // 留着待确认的段是在问人“这到底像鼾声还是像人声”，不能被密度判据抢答。
      if (x.label === 'pending') {
        return false;
      }
      const sp: string = x.speaker ?? '';
      if (sp !== '' && sp !== '未识别声音' && sp !== '未识别人声') {
        return false;
      }
      return (x.speechScore ?? x.score) >= MEDIA_SPEECH_MIN &&
        (x.periodicity ?? 1) <= MEDIA_PER_MAX &&
        (x.snoreScore ?? 0) <= MEDIA_SNORE_MAX &&
        (x.endMs - x.startMs) >= MEDIA_DUR_MIN;
    });
    if (pool.length < MEDIA_NEAR_MIN) {
      return 0;
    }
    let made: number = 0;
    for (let i = 0; i < pool.length; i++) {
      const e: SleepEvent = pool[i];
      let near: number = 0;
      for (let j = 0; j < pool.length; j++) {
        if (Math.abs(pool[j].startMs - e.startMs) <= MEDIA_WIN_MS) {
          near++;
        }
      }
      if (near < MEDIA_NEAR_MIN) {
        continue;
      }
      e.label = 'media';
      e.speaker = '疑似外放';
      e.mine = false;
      made++;
    }
    if (made > 0) {
      log('sleep_media_rejudge', `${list.length}:${pool.length}:${made}`);
    }
    return made;
  }

  /**
   * 待确认最多留 3 条：超过的按“像人声又像鼾声”的强度排序，其余归档。
   * 归档一律记 'other'（未识别声音），绝不改判 snore：鼾声标签会把这段从“人声”里剔除，
   * 直接把入睡点往前推（12-14 实测从 02:26 变成 00:28）。收敛只能少问人，不能改睡眠结论。
   * 唯一的例外：本身带着外放线索的候选，归档成“疑似外放”而不是“未识别声音”——
   * 旧版在这里把 187 段外放抹成未识别，报告才变得没法读。
   */
  static capPending(list: SleepEvent[]): number {
    const pend: SleepEvent[] = list.filter((x: SleepEvent) =>
      x.kind === 'talk' && x.label === 'pending' && (x.feedback === undefined || x.feedback === ''));
    if (pend.length <= 3) {
      return 0;
    }
    pend.sort((a: SleepEvent, b: SleepEvent) => {
      const sa: number = (a.speechScore ?? a.score) + (a.periodicity ?? 0) * 1.5;
      const sb: number = (b.speechScore ?? b.score) + (b.periodicity ?? 0) * 1.5;
      return sb - sa;
    });
    let moved: number = 0;
    for (let i: number = 3; i < pend.length; i++) {
      const e: SleepEvent = pend[i];
      if (e.mediaHint === true) {
        // 外放候选不写成“未识别声音”：那不是“不知道是什么”，而是“知道它在放音”。
        e.label = 'media';
        e.speaker = '疑似外放';
      } else {
        e.label = 'other';
        e.speaker = '未识别声音';
      }
      e.mine = false;
      moved++;
    }
    log('sleep_pending_capped', `${pend.length}:${moved}`);
    return moved;
  }

  /**
   * 只按已落盘的分数把旧的待确认收敛到 3 条以内，不重跑声纹/ASR。
   * 打开报告页时调用，成本几乎为零；用于把 12-14 那种 186 段的历史报告收干净。
   * 同样只记 'other'，不动鼾声/人声的判定，睡眠时长与入睡点保持原结论。
   */
  static convergePending(session: SleepSession): boolean {
    const list: SleepEvent[] = session.events ?? [];
    let changed: boolean = false;
    // 先把“无主 + 清楚 + 密集”的段定性成疑似外放，再把剩下的待确认收到 3 条以内。
    // 顺序不能反：pending 一旦被收成 other，就再也看不出它本来是密集外放。
    if (SleepTracker.rejudgeMedia(list) > 0) {
      changed = true;
    }
    for (let i: number = 0; i < list.length; i++) {
      const e: SleepEvent = list[i];
      if (e.kind !== 'talk' || e.label !== 'pending') {
        continue;
      }
      if (e.feedback !== undefined && e.feedback !== '') {
        continue;
      }
      const sp: number = e.speechScore ?? e.score;
      const per: number = e.periodicity ?? 0;
      if (sp >= 0.88 && per >= 0.25) {
        continue;
      }
      e.label = 'other';
      e.speaker = '未识别声音';
      e.mine = false;
      changed = true;
    }
    if (SleepTracker.capPending(list) > 0) {
      changed = true;
    }
    if (changed) {
      SleepTracker.recount(session);
      session.labelVersion = LABEL_VERSION;
    }
    return changed;
  }

  /** 报告摘要重算：只有 label=talk 才算夜间人声；pending/media 单独计数。 */
  static recount(session: SleepSession): void {
    const list: SleepEvent[] = session.events ?? [];
    let snoreMs: number = 0;
    let coughCount: number = 0;
    let talkCount: number = 0;
    let pendingCount: number = 0;
    let mediaCount: number = 0;
    let awakeCount: number = 0;
    let awakeMillis: number = 0;
    let snoreBreaks: number = 0;
    for (let i = 0; i < list.length; i++) {
      const e: SleepEvent = list[i];
      if (e.kind === 'snore') {
        snoreMs += Math.max(0, e.endMs - e.startMs);
      } else if (e.kind === 'cough') {
        coughCount += 1;
      } else if (e.kind === 'snore_break') {
        snoreBreaks += 1;
      } else if (e.kind === 'awake') {
        awakeCount += 1;
        awakeMillis += Math.max(0, e.endMs - e.startMs);
      } else if (e.kind === 'talk') {
        if (e.label === 'talk' || (e.label === undefined && (e.mine || (e.speaker !== undefined && e.speaker !== '')))) {
          talkCount += 1;
        } else if (e.label === 'media' || e.speaker === '疑似媒体' || e.speaker === '疑似外放') {
          mediaCount += 1;
        } else if (e.label !== 'ignored' && e.label !== 'other') {
          pendingCount += 1;
        }
      }
    }
    const old: SleepSummary = session.summary ?? { snoreMs: 0, coughCount: 0, talkCount: 0, loudCount: 0, windows: 0 };
    session.summary = {
      snoreMs: snoreMs, coughCount: coughCount, talkCount: talkCount,
      loudCount: old.loudCount, windows: old.windows,
      pendingCount: pendingCount, mediaCount: mediaCount,
      awakeCount: awakeCount, awakeMillis: awakeMillis,
      snoreBreaks: snoreBreaks,
    };
    // 翻身次数只随 tick 记在 summary（不落事件），recount 不能把它清零。
    if (old.turnCount !== undefined) {
      session.summary.turnCount = old.turnCount;
    }
  }

  /** 停止后/旧报告打开时自动过声纹：区分“我/老婆”，避免把伴侣说话都算成我的梦话。 */
  static async labelSession(ctx: common.Context, session: SleepSession): Promise<number> {
    const events: SleepEvent[] = session.events ?? [];
    if (events.length === 0) {
      return 0;
    }
    // 先按高置信鼾声互斥清理旧报告：VAD 段与已确认鼾声重叠时，它在录音时就不该落成 talk。
    const snoreSpans: SleepEvent[] = events.filter((x: SleepEvent) =>
      x.kind === 'snore' && x.score >= 0.7);
    const kept: SleepEvent[] = [];
    let removedTalk: number = 0;
    for (let i = 0; i < events.length; i++) {
      const e: SleepEvent = events[i];
      if (e.kind === 'talk' && snoreSpans.some((x: SleepEvent) =>
        x.startMs < e.endMs && x.endMs > e.startMs)) {
        removedTalk += 1;
        continue;
      }
      kept.push(e);
    }
    session.events = kept;

    const lfrMap: Map<string, number> = new Map();
    let vpStateLogged: boolean = false;
    // 声纹嵌入和 DSP 都是毫秒级以上的同步原生计算，必须在 SleepLabelWorker 内执行。
    // 每段 await 一次 Worker 回包，UI 线程可以正常响应；不能只靠 setTimeout 让出循环，
    // 因为单个长片段内部最多 6 个 3s 窗，一次 compute 就可能触发 THREAD_BLOCK_6S。
    try {
      for (let i = 0; i < kept.length; i++) {
        const e: SleepEvent = kept[i];
        if (e.kind !== 'talk' || e.clip === '') {
          continue;
        }
        try {
          const feat = await SleepLabelQueue.analyze(
            ctx, SleepStore.clipAbs(ctx, session, e.clip));
          if (!feat.ok || feat.samples <= 0) {
            continue;
          }
          e.periodicity = feat.periodicity;
          lfrMap.set(e.clip, feat.lowFreqRatio);
          if (!feat.vpReady) {
            if (!vpStateLogged) {
              log('sleep_vp_unavailable', `${session.id}: 继续按声学证据标注`);
              vpStateLogged = true;
            }
            continue;
          }
          e.speaker = feat.name;
          e.mine = feat.name === '我';
          log('sleep_vp_event', `${session.id}:${e.startMs}:${feat.name}:${feat.score.toFixed(3)}:` +
            `period=${(e.periodicity ?? 0).toFixed(3)}`);
        } catch (e2) {
          log('sleep_vp_event_error', `${e2}`);
        }
      }
    } finally {
      SleepLabelQueue.release();
    }

    const veto: number = Settings.effectiveSnoreVeto();
    let convertedSnore: number = 0;
    // 1) 录音时 2 秒窗已有明确鼾声证据的，直接归鼾声；Speech 分高也不能翻案。
    for (let i = 0; i < kept.length; i++) {
      const e: SleepEvent = kept[i];
      if (e.kind !== 'talk' || (e.feedback !== undefined && e.feedback !== '')) {
        continue;
      }
      const sn: number = e.snoreScore ?? 0;
      if (sn >= veto) {
        e.kind = 'snore';
        e.label = 'snore';
        e.speaker = '';
        e.mine = false;
        convertedSnore += 1;
      }
    }

    // 2) 疑似外放：只看“认不出是谁、却说话很清楚、周期性又低”的段，落在语音密集时段就判外放。
    // 12-14 实测：187 段 speech 中位 1.00、periodicity 中位 0.21、snore 全 0，且 98% 落在
    // 5 分钟内≥5 段的密集区 —— 一个人睡着不可能连续说两个多小时，只能是另一台手机/电视在放音。
    // 旧口径把密度候选先记 pending 等 ASR 确认，结果全被 capPending 收成“未识别声音”，
    // 报告里堆出 187 段没人看得懂的东西；现在改成结构证据直接定性，ASR 只负责补文字。
    const convertedMedia: number = SleepTracker.rejudgeMedia(kept);

    // 3) 没有声纹命中时的定案口径（2026-12-12 用户逐条回听后的结论）：
    //    - ≤2.5 秒的人声候选，连一个完整音节都放不满，实测是短促呼噜/翻身气流：
    //      周期性或鼾声分够就计鼾声，否则记“未识别声音”，都不再进待确认；
    //    - >2.5 秒且周期性高，同样按鼾声处理（媒体先排除）。
    for (let i: number = 0; i < kept.length; i++) {
      const e: SleepEvent = kept[i];
      if (e.kind !== 'talk' || e.label === 'media' || e.mediaHint === true ||
        (e.feedback !== undefined && e.feedback !== '')) {
        continue;
      }
      if (e.speaker !== undefined && e.speaker !== '') {
        continue;
      }
      const per: number = e.periodicity ?? 0;
      const sn: number = e.snoreScore ?? 0;
      const dur: number = e.endMs - e.startMs;
      const lfr: number = lfrMap.get(e.clip) ?? 0;
      const shortSnore: boolean = dur <= 2500 && (per >= 0.40 || sn >= 0.10 || lfr >= 0.80);
      const longPeriodic: boolean = dur > 2500 && per >= 0.45;
      if (shortSnore || longPeriodic) {
        e.kind = 'snore';
        e.label = 'snore';
        e.speaker = '';
        e.mine = false;
        convertedSnore += 1;
      }
    }

    // 4) 只有声纹明确命中才算“夜间人声”：命中我 → 梦话；命中老婆/其他人 → 他人说话，
    //    不算我的梦话、也不进待确认（两人同床时对方的起床、说话都不该算到我头上）。
    //    剩下既不是鼾声、又不是短段、又没人声证据的，才留给待确认。
    for (let i: number = 0; i < kept.length; i++) {
      const e: SleepEvent = kept[i];
      if (e.kind !== 'talk') {
        continue;
      }
      if (e.feedback === 'snore') {
        e.kind = 'snore';
        e.label = 'snore';
        continue;
      }
      if (e.feedback === 'talk') {
        e.label = 'talk';
        continue;
      }
      if (e.label === 'media' || e.mediaHint === true) {
        continue;
      }
      const sp: number = e.speechScore ?? e.score;
      const per: number = e.periodicity ?? 0;
      const dur: number = e.endMs - e.startMs;
      if (e.speaker === '我' && sp >= 0.8 && per < 0.5) {
        e.label = 'talk';
        e.mine = true;
      } else if (e.speaker !== undefined && e.speaker !== '') {
        e.label = 'other';
        e.mine = false;
      } else if (dur <= 2500) {
        e.label = 'ignored';
      } else if (sp >= 0.95 && per < 0.4) {
        // 长段、语音明确、周期性低，但声纹没命中：可能是不认识的人声或远场，
        // 记“其他人声”，不再堆到“待确认”。
        e.label = 'other';
        e.speaker = '未识别人声';
        e.mine = false;
      } else if (sp >= 0.88 && per >= 0.25) {
        // 既像人声、周期性也不低：两种解释都成立，这才是真正该问人的段。
        e.label = 'pending';
      } else if (per >= 0.45 || (e.snoreScore ?? 0) >= 0.25) {
        // 周期性够、鼾声分够：按鼾声收，不问人。
        e.kind = 'snore';
        e.label = 'snore';
        e.speaker = '';
        e.mine = false;
      } else {
        // 剩下的归不了类，记“未识别声音”。绝不能全丢进待确认：
        // 12-14 那夜因此堆出 186 段，用户明确说过一个人最多只确认三条。
        e.label = 'other';
        e.speaker = '未识别声音';
        e.mine = false;
      }
    }

    // 待确认硬上限 3 条：只问最不确定的几段，其余按证据自动归档。
    SleepTracker.capPending(kept);

    session.labelVersion = LABEL_VERSION;
    SleepTracker.recount(session);
    log('sleep_vp_done', `${session.id}:${kept.length}:removed=${removedTalk}:snore=${convertedSnore}:media=${convertedMedia}`);
    return removedTalk + convertedSnore;
  }

  /**
   * 结束时刻口径：
   * 页面判定“人已经起床但还在补一次 tick”时，会把真实起床时刻当作 endAt 传进来，
   * 这样报告里的“起床 HH:MM”就是用户真正起身的时间，而不是收尾那一下的时间。
   * 没传就还是取现在。
   */
  private static settleEnd(startMs: number, cur: number, hint: number): number {
    const floor: number = startMs + 60 * 1000;
    if (hint > 0) {
      return Math.max(floor, Math.min(hint, Date.now()));
    }
    return Math.max(startMs + 1000, cur, Date.now());
  }

  async stop(ctx: common.Context, endAt: number = 0): Promise<SleepSession | undefined> {
    if (!this.active) {
      return this.session;
    }
    if (endAt > 0) {
      this.endAtHint = endAt;
    }
    this.active = false;
    this.stopping = true;
    // 先把“要收尾了”落到盘上：worker 冲刷/编码最长要等几十秒，这段时间里 App 被
    // 上滑退出、被系统回收，磁盘状态还停在 recording，下次启动 repair 就会把正常
    // 结束的一夜标成 interrupted（12-14 早上就这么被误标过）。ending 是明确的收尾意向。
    if (this.session !== undefined) {
      this.session.endMs = SleepTracker.settleEnd(this.session.startMs, this.session.endMs, this.endAtHint);
      this.session.state = 'ending';
      SleepStore.save(ctx, this.session);
      log('sleep_tracker_ending', `${this.session.id}:${this.session.endMs}`);
    }
    if (this.statusTimer !== -1) {
      clearInterval(this.statusTimer);
      this.statusTimer = -1;
    }
    if (this.maxTimer !== -1) {
      clearTimeout(this.maxTimer);
      this.maxTimer = -1;
    }
    try {
      if (this.ownsRecorder) {
        await this.recorder.stop();
        await this.recorder.release();
      } else {
        this.recorder.removeSink(this);
      }
    } catch (e) {
      log('sleep_tracker_rec_stop_error', `${e}`);
    }
    if (this.workerInstance !== undefined) {
      const done: Promise<void> = new Promise<void>((resolve: () => void) => {
        this.doneResolve = resolve;
      });
      const stopMsg: CtrlMsg = { msgType: 'stop' };
      this.workerInstance.postMessage(stopMsg);
      await Promise.race([
        done,
        new Promise<void>((resolve: () => void) => {
          setTimeout(() => {
            resolve();
          }, STOP_TIMEOUT_MS);
        }),
      ]);
      try {
        const bye: CtrlMsg = { msgType: 'shutdown' };
        this.workerInstance.postMessage(bye);
        this.workerInstance.terminate();
      } catch (e) {
        log('sleep_tracker_worker_close_error', `${e}`);
      }
      this.workerInstance = undefined;
    }
    this.ready = false;
    this.stopping = false;
    // worker 已把最后一桶推上来（onStop 里 envFlush），这里把缓冲里剩下的写盘，
    // 否则整夜最后不到 1 分钟的响度会丢。
    if (this.session !== undefined) {
      NightEnv.append(ctx, this.session.id, this.envBuf);
      this.envBuf = [];
    }
    if (this.session !== undefined) {
      this.session.endMs = SleepTracker.settleEnd(this.session.startMs, this.session.endMs, this.endAtHint);
      this.session.state = 'done';
      await SleepTracker.labelSession(ctx, this.session);
      SleepStore.save(ctx, this.session);
      log('sleep_tracker_stop', `${this.session.id}:${this.session.events?.length ?? 0}:${this.session.bytes}`);
      this.dbg(ctx, 'stop', `${this.session.events?.length ?? 0}:${this.session.bytes}:${this.session.state}`);
      // 整夜结算完才判“要不要提示做一次睡眠检查”：原版也是在 maintain() 里拿近 7 夜算，
      // 不能一有中断就提示——一两晚的波动不该吓人。
      try {
        NightBreak.evaluate(ctx);
      } catch (e) {
        log('break_notice_eval_error', `${e}`);
      }
    }
    return this.session;
  }
}
