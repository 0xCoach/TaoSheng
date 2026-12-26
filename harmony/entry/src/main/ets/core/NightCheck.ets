/**
 * 夜间采集连续性自检（复盘 P0-2，#150/#151 过夜验证）。
 *
 * 背景：12-10～12-19 多晚的问题不在“鼾声分得准不准”，而在采集拓扑与收口——
 * 互斥态停睡眠会连带停日常录音、起床后日常没自动恢复、已确认睡眠被时间窗硬停、
 * 心跳/overrun 异常要等 hilog 滚没了才发现。本模块把散在三处的持久化证据
 * （sleep/auto.log、heartbeats.jsonl、最近一夜 meta + night_times.json）
 * 汇总成一段人能直接拍照/转发的文本，不依赖电脑侧临时捞 hilog。
 *
 * 设计约束：
 * - 纯函数、不碰文件 IO：文件读取由 Diagnostics 负责，这里只吃字符串和数字，
 *   口径可用构造样本离线回归（见 selftest/d191_night_check_sim.py）。
 * - 宁少勿错：解析不了的行直接跳过，不因为一行坏 JSON 让整份诊断包失败。
 * - 心跳是 JS 定时器，系统 Doze 时可能被拖，因此“心跳间隔大”只表述为定时器间隔，
 *   不直接等同于音频断录；音频是否连续还要结合 recorder samples / 音频段。
 */

/** 一次心跳行（Record.heartbeat 落盘的 JSON）。字段均可选，缺了按 0 兜底。 */
interface NightHbRow {
  at?: number;
  seq?: number;
  running?: boolean;
  samples?: number;
  overrun?: number;
  watchdog?: number;
  bg?: boolean;
  screen?: number;
}

/** auto.log 一行：`<ISO时间> <key>=<value>`。 */
interface NightAutoEvent {
  t: number;
  key: string;
  value: string;
}

export interface NightCheckInput {
  nowMs: number;
  /** AppFlags.nightParallel：当前并行灰度开关。 */
  parallel: boolean;
  /** sleep/auto.log 文本（尾部即可）。 */
  autoLog: string;
  /** heartbeats.jsonl 文本（尾部即可）。 */
  heartbeats: string;
  /** 最近一个睡眠会话是否存在（SleepStore.list 第一条，含无事件夜）。 */
  hasSession: boolean;
  sessionId: string;
  sessionStartMs: number;
  sessionEndMs: number;
  /** meta.state：done / ending / interrupted / recording 等。 */
  sessionState: string;
  sessionAuto: boolean;
  sessionConfirmed: boolean;
  /** 该起床日是否存在手动修正；0 表示没有。 */
  overrideWakeMs: number;
  overrideDay: string;
}

const MINUTE_MS: number = 60000;
/** 心跳标称 60s 一次；超过 3 分钟算一次明显间隔（可能是系统冻结，也可能是采集停了）。 */
const HB_GAP_WARN_MS: number = 3 * MINUTE_MS;
/** 自动收口后日常录音经 worker 就绪再起，给 10 分钟宽限。 */
const RESUME_GRACE_MS: number = 10 * MINUTE_MS;
/** 没有会话时间窗时，只回看最近 14 小时的流水。 */
const FALLBACK_LOOKBACK_MS: number = 14 * 60 * MINUTE_MS;

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  if (ms <= 0 || Number.isNaN(ms)) {
    return '--:--';
  }
  const d: Date = new Date(ms);
  return `${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function spanMin(from: number, to: number): number {
  if (from <= 0 || to <= from) {
    return 0;
  }
  return Math.round((to - from) / MINUTE_MS);
}

/** 一段毫秒时长换算成分钟（区别于两个时间戳之差，允许从 0 起算）。 */
function durMin(ms: number): number {
  if (ms <= 0) {
    return 0;
  }
  return Math.round(ms / MINUTE_MS);
}

/** 解析 auto.log；坏行/无时间行跳过。 */
function parseAuto(text: string): NightAutoEvent[] {
  const out: NightAutoEvent[] = [];
  if (text.length === 0) {
    return out;
  }
  const lines: string[] = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    const line: string = lines[i].trim();
    if (line.length === 0) {
      continue;
    }
    const m: RegExpMatchArray | null = line.match(/^(\S+)\s+([A-Za-z0-9_]+)=(.*)$/);
    if (m === null) {
      continue;
    }
    const t: number = Date.parse(m[1]);
    if (Number.isNaN(t)) {
      continue;
    }
    out.push({ t: t, key: m[2], value: m[3] });
  }
  return out;
}

/** 从 `a=1:b=xx:reason=早上醒来` 里取某个字段；取不到返回空串。 */
function field(value: string, name: string): string {
  const m: RegExpMatchArray | null = value.match(new RegExp(`${name}=([^:]*)`));
  return m === null ? '' : m[1];
}

function countKey(events: NightAutoEvent[], key: string): number {
  let n: number = 0;
  for (let i = 0; i < events.length; i++) {
    if (events[i].key === key) {
      n += 1;
    }
  }
  return n;
}

function lastKey(events: NightAutoEvent[], key: string): NightAutoEvent | undefined {
  for (let i = events.length - 1; i >= 0; i--) {
    if (events[i].key === key) {
      return events[i];
    }
  }
  return undefined;
}

interface HbStat {
  count: number;
  firstAt: number;
  lastAt: number;
  maxGapMs: number;
  maxOverrun: number;
  maxWatchdog: number;
}

/** 统计时间窗内 running=true 的心跳；非 JSON / running=false 行跳过。 */
function parseHeartbeats(text: string, from: number, to: number): HbStat {
  const st: HbStat = {
    count: 0, firstAt: 0, lastAt: 0, maxGapMs: 0, maxOverrun: 0, maxWatchdog: 0,
  };
  if (text.length === 0) {
    return st;
  }
  let prevAt: number = 0;
  const lines: string[] = text.split('\n');
  for (let i = 0; i < lines.length; i++) {
    const line: string = lines[i].trim();
    if (line.length === 0 || line.charAt(0) !== '{') {
      continue;
    }
    let row: NightHbRow | undefined = undefined;
    try {
      row = JSON.parse(line) as NightHbRow;
    } catch (e) {
      continue;
    }
    if (row === undefined || row.running !== true || row.at === undefined) {
      continue;
    }
    const at: number = row.at;
    if (at < from || at > to) {
      continue;
    }
    if (st.count === 0) {
      st.firstAt = at;
    } else if (prevAt > 0 && at - prevAt > st.maxGapMs) {
      st.maxGapMs = at - prevAt;
    }
    st.lastAt = at;
    prevAt = at;
    st.count += 1;
    if (row.overrun !== undefined && row.overrun > st.maxOverrun) {
      st.maxOverrun = row.overrun;
    }
    if (row.watchdog !== undefined && row.watchdog > st.maxWatchdog) {
      st.maxWatchdog = row.watchdog;
    }
  }
  return st;
}

/** 睡眠结束原因的人话映射；返回空串表示无法识别。 */
function describeStopReason(reason: string, discard: string, confirmed: boolean): string {
  if (reason.length === 0) {
    return discard === '1' ? '暂定期间被取消（无具体原因）' : '';
  }
  if (reason.indexOf('早上醒来') >= 0 || reason.indexOf('本人已起床') >= 0) {
    return '醒来证据收口（亮屏/拿起/拔电/本人说话等 WakeRules）';
  }
  if (reason.indexOf('超长保护') >= 0) {
    return '达到 18 小时超长安全上限才结束（整夜未取到可靠醒来证据，需看 WakeRules 信号）';
  }
  if (reason.indexOf('到点自动结束') >= 0) {
    if (confirmed) {
      // 第 66 组已删除“已确认会话出窗硬停”。confirmed 夜再出现这条，要么是旧包，要么是回归。
      return '异常：已确认睡眠仍被时间窗硬停（第 66 组应已移除该分支，疑似旧包或回归）';
    }
    return '暂定期出窗自动取消（尚未确认入睡，属正常）';
  }
  if (reason.indexOf('切换到普通录音') >= 0) {
    return '用户手动切回普通录音';
  }
  if (reason.indexOf('进入安静时段') >= 0) {
    return '进入停录时段结束';
  }
  return `结束原因：${reason}`;
}

/**
 * 生成最近一夜的连续性自检文本。纯函数；任何输入缺失都给“证据不足”而不是抛错。
 */
export function buildNightCheck(input: NightCheckInput): string {
  const out: string[] = [];
  out.push('== 夜间采集自检（最近一夜）==');

  const hasWindow: boolean = input.hasSession && input.sessionStartMs > 0;
  const winFrom: number = hasWindow ? input.sessionStartMs - 30 * MINUTE_MS
    : input.nowMs - FALLBACK_LOOKBACK_MS;
  const winTo: number = hasWindow && input.sessionEndMs > 0
    ? input.sessionEndMs + 30 * MINUTE_MS : input.nowMs;

  if (hasWindow) {
    const sleepMin: number = spanMin(input.sessionStartMs, input.sessionEndMs);
    out.push(`会话 ${input.sessionId}：${clock(input.sessionStartMs)} → ${clock(input.sessionEndMs)}` +
      `（${sleepMin} 分，state=${input.sessionState}` +
      `${input.sessionAuto ? '，自动' : '，手动'}` +
      `${input.sessionConfirmed ? '·已确认' : '·暂定'}）`);
  } else {
    out.push('最近没有睡眠会话；以下为最近 14 小时自动流水。');
  }

  const eventsAll: NightAutoEvent[] = parseAuto(input.autoLog);
  const events: NightAutoEvent[] = [];
  for (let i = 0; i < eventsAll.length; i++) {
    if (eventsAll[i].t >= winFrom && eventsAll[i].t <= winTo) {
      events.push(eventsAll[i]);
    }
  }

  // ---- 拓扑：并行 / 互斥 / 无日常录音进入 ----
  const enter: NightAutoEvent | undefined = (() => {
    for (let i = events.length - 1; i >= 0; i--) {
      if (events[i].key === 'enter_from_record') {
        return events[i];
      }
    }
    return undefined;
  })();
  const uiParallel: NightAutoEvent | undefined = lastKey(events, 'sleep_ui_parallel');
  const cleanup: NightAutoEvent | undefined = lastKey(events, 'sleep_stop_record_cleanup');
  const enterParallel: boolean = enter !== undefined && enter.value.indexOf('parallel=1') >= 0;
  const enterMutex: boolean = enter !== undefined && enter.value.indexOf('parallel=0') >= 0;
  const hadDaily: boolean = enter !== undefined ||
    (uiParallel !== undefined && uiParallel.value === '1') || cleanup !== undefined;

  let topology: 'parallel' | 'mutex' | 'standalone' = 'standalone';
  if (input.parallel && (enterParallel || (hadDaily && cleanup === undefined))) {
    topology = 'parallel';
  } else if (enterMutex || cleanup !== undefined || !input.parallel) {
    // 开关关，或日志明确是互斥进入/兜底停日常，都按互斥口径判恢复。
    topology = hadDaily || !input.parallel ? 'mutex' : 'standalone';
  }

  if (input.parallel) {
    if (topology === 'parallel') {
      out.push('[正常] 并行拓扑：录音中转夜间未停日常、未卸转写 worker（parallel=1）。');
    } else if (hadDaily) {
      out.push('[注意] 开关为并行，但进入流水未明确带 parallel=1（可能是手动开夜或旧包），连续性以心跳为准。');
    } else {
      out.push('本次进入夜间时没有在跑的日常录音（独立夜间采集），不评估日常并行连续性。');
    }
  } else {
    out.push('当前为互斥拓扑（nightParallel=关）：夜间会暂停日常转写，收口后靠 pendingAutoStart 自动恢复。');
  }

  // ---- 心跳连续性 ----
  const hb: HbStat = parseHeartbeats(input.heartbeats, winFrom, winTo);
  const sleepMin: number = hasWindow ? spanMin(input.sessionStartMs, input.sessionEndMs) : 0;
  if (topology === 'parallel' && sleepMin >= 30) {
    const cover: number = sleepMin > 0 ? Math.round((hb.count / sleepMin) * 100) : 0;
    if (hb.count === 0) {
      out.push('[异常] 并行态睡眠窗口内没有日常心跳：日常采集/worker 可能未真正并行，查 enter_from_record 与 record_capture_shared。');
    } else if (cover < 50) {
      out.push(`[注意] 日常心跳仅 ${hb.count} 条 / 约 ${sleepMin} 分（覆盖 ${cover}%），日常转写可能被停或 JS 定时器被系统长时间冻结。`);
    } else {
      out.push(`[正常] 日常心跳覆盖约 ${hb.count} 分钟（${cover}%），最大间隔 ${durMin(hb.maxGapMs)} 分，` +
        `overrun=${hb.maxOverrun}，看门狗=${hb.maxWatchdog}。`);
    }
    if (hb.maxGapMs >= HB_GAP_WARN_MS && hb.count > 0) {
      out.push(`[注意] 心跳最大间隔 ${durMin(hb.maxGapMs)} 分；若同期音频段也缺失才是真断录，需结合会话音频核对。`);
    }
    if (hb.maxOverrun > 0 || hb.maxWatchdog > 0) {
      out.push(`[注意] 采集 overrun 峰值 ${hb.maxOverrun}、看门狗峰值 ${hb.maxWatchdog}，需关注后台保活/性能。`);
    }
  } else if (topology === 'mutex') {
    // 互斥态睡眠中 recording=false，heartbeat 直接 return，夜间无心跳是预期；只看结束后恢复。
    const stopEvt: NightAutoEvent | undefined = lastKey(events, 'stop');
    const stopT: number = stopEvt !== undefined ? stopEvt.t
      : (input.sessionEndMs > 0 ? input.sessionEndMs : 0);
    let recovered: boolean = false;
    if (stopT > 0) {
      for (let i = 0; i < events.length; i++) {
        if (events[i].key === 'record_start' && events[i].t >= stopT &&
          events[i].t <= stopT + RESUME_GRACE_MS) {
          recovered = true;
          break;
        }
      }
    }
    if (recovered) {
      out.push('[正常] 夜间收口后 10 分钟内日常录音已自动恢复（record_start）。');
    } else if (stopT > 0 && input.nowMs - stopT > RESUME_GRACE_MS) {
      const resumeEval: NightAutoEvent | undefined = lastKey(events, 'resume_eval');
      let why: string = '';
      if (resumeEval !== undefined) {
        why = `（resume_eval=${resumeEval.value}）`;
      }
      out.push(`[注意] 夜间结束后 10 分钟内未见日常录音自启${why}；若当时在暂停/停录时段属预期，否则是 #150 恢复缺口。`);
    }
  }

  // ---- 收口原因 ----
  const stopEvt: NightAutoEvent | undefined = lastKey(events, 'stop');
  const cancelEvt: NightAutoEvent | undefined = lastKey(events, 'sleep_auto_cancel');
  if (stopEvt !== undefined) {
    const reason: string = field(stopEvt.value, 'reason');
    const discard: string = field(stopEvt.value, 'discard');
    const desc: string = describeStopReason(reason, discard, input.sessionConfirmed);
    if (desc.length > 0) {
      const bad: boolean = desc.indexOf('异常') === 0;
      out.push(`${bad ? '[异常]' : '收口'} ${desc}。`);
    }
  } else if (cancelEvt !== undefined) {
    out.push(`收口：暂定期间撤销（${cancelEvt.value}）。`);
  } else if (hasWindow && input.sessionState !== 'done') {
    out.push(`[注意] 会话没有正常 stop 流水且 state=${input.sessionState}，可能被系统回收/强停（看上次退出标记）。`);
  }

  // ---- 手动修正 ----
  if (input.overrideWakeMs > 0) {
    out.push(`手动修正：${input.overrideDay} 起床时间被改为 ${clock(input.overrideWakeMs)}，统计以手改值为准（自动起床未采纳）。`);
  }

  // ---- 硬失败计数 ----
  const fails: string[] = [];
  const switchFail: number = countKey(events, 'sleep_auto_switch_fail') + countKey(events, 'switch_fail');
  if (switchFail > 0) {
    fails.push(`自动进入失败 ${switchFail} 次`);
  }
  const recErr: number = countKey(events, 'record_start_error');
  if (recErr > 0) {
    fails.push(`日常录音启动错误 ${recErr} 次`);
  }
  const stopErr: number = countKey(events, 'sleep_tracker_rec_stop_error');
  if (stopErr > 0) {
    fails.push(`夜间采集释放异常 ${stopErr} 次`);
  }
  if (fails.length > 0) {
    out.push(`[异常] ${fails.join('；')}（详见下方原始流水）。`);
  }

  if (events.length === 0 && hb.count === 0) {
    out.push('证据不足：时间窗内没有 auto.log 事件和心跳（可能日志已清或该夜未走自动链路）。');
  }
  return out.join('\n');
}
