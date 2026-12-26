/**
 * #202 设置体检卡（P4-c，对齐原版 health/HealthContract + HealthRules + SettingsHome.HealthCard）。
 *
 * 纯规则：不读文件、不碰系统 API、不改任何设置；所有状态由设置页采集后传入。
 * 卡片与跳转由 SettingsPage 执行（只读体检：点“去处理”只做跳转/系统授权弹窗，不改任何设置值）。
 *
 * 与原版的差异（鸿蒙无对应数据源的一律不伪造，宁缺不假）：
 *  - 省电策略白名单 / 通知代发通道：鸿蒙无 Android 的电池优化白名单 API，不做假检查；
 *  - 余额：鸿蒙没有钱包余额查询，不查网络（原版余额规则整条省略）；
 *  - 转录失败数：鸿蒙 asr_pending.json 是“待转写队列”没有 failed 计数，asr_failed.jsonl 只增不删，
 *    因此改为“排队超过 10 分钟还没转写”的积压段数（可重试、可点开看，不冒充失败段数）；
 *  - 备份失败：鸿蒙没有 lastError 持久标记，改为按“自动备份已开 + 已过最近一个备份点 1 小时仍没成功”
 *    的事实判定（lastBackupAt 上次成功时间戳）；
 *  - 连续稳定天数 / 今日中断次数：鸿蒙看门狗计数只在 Record 页内存里、不落盘，无统计源 → 恒 null（不显示）。
 *  - 额外保留原版“备份失败”语义的两条推送提示（推送通道没配好 / 最近一次推送失败），数据都来自本地真实状态。
 */

export enum HealthSeverity {
  Critical = 'critical',
  Warning = 'warning',
}

/** 点“去处理”后的动作；设置页按它跳转或拉起系统授权弹窗。 */
export type HealthFix = 'permissions' | 'notify' | 'startListening' | 'openModel' | 'openTranscript' | 'openBackup' | 'openPush' | 'openLocation';

export interface HealthInputs {
  now: number;
  /** 麦克风权限是否已授予。 */
  micGranted: boolean;
  /** 通知总开关是否打开（查询失败/未返回前传 true，避免闪报）。 */
  notifGranted: boolean;
  /** 是否开启了“记录全天位置”（备份设置项，备份导入后可能为 true）。 */
  locationOn: boolean;
  /** 应用是否拿到定位权限（LocationStore.hasPermission）。 */
  locationPermitted: boolean;
  /** 手机系统定位总开关是否打开（LocationStore.systemOn）。 */
  locationSystemOn: boolean;
  /** 现在是否在录（录音中或夜间监测中，见 TabNav recordRunning / sleepMonitorOn）。 */
  listening: boolean;
  /** 是否处在停录时段（Quiet.active(now) 命中）。 */
  inQuietPeriod: boolean;
  /** 是否手动暂停中（Pause.active(now)）。 */
  manualPaused: boolean;
  /** 转写是否就绪（AsrRouter.ready）。 */
  transcriptReady: boolean;
  /** 待转写队列里排队超过 STALE_PENDING_MS 还没转写的段数。 */
  stalePending: number;
  /** 整理模型是否已配置（Digest.providers.length > 0）。 */
  modelReady: boolean;
  autoBackup: boolean;
  /** 自动备份时刻 'HH:mm'（非法按 23:00）。 */
  autoBackupAt: string;
  /** 上次成功备份时间戳（0 = 从未成功）。 */
  lastBackupAt: number;
  autoPush: boolean;
  /** 推送渠道：'nutstore' | 'mail'。 */
  pushChannel: string;
  /** 邮件通道是否可用（开启且配置齐全，mailReady）。 */
  mailReady: boolean;
  /** 坚果云通道是否已配置（secrets.json 可读且字段齐全）。 */
  nutstoreReady: boolean;
  /** 最近一次每日推送是否成功（还没推过传 true）。 */
  lastPushOk: boolean;
}

export interface HealthIssue {
  id: string;
  severity: HealthSeverity;
  /** 一句话说影响（如“录音没开”）。 */
  title: string;
  /** 说原因（如“现在不会录任何声音”）。 */
  detail: string;
  fix: HealthFix;
  /** 按钮文字（如“去设置”“去看看”）。 */
  fixLabel: string;
}

/** 一切正常时显示的三个健康数字；拿不到的为 null，界面不显示那一格。 */
export interface HealthFacts {
  stableDays: number | null;
  interruptionsToday: number | null;
  nextBackupAt: number | null;
}

export interface HealthReport {
  /** 按严重程度排好，Critical 在前；最多 HEALTH_MAX_ISSUES 条。 */
  issues: HealthIssue[];
  facts: HealthFacts;
  checkedAt: number;
}

/** 卡片最多列几条（原版 HealthRules 同口径）。 */
export const HEALTH_MAX_ISSUES: number = 3;
/** 待转写段排队超过 10 分钟才算积压（避免刚录完正在转写的瞬时排队闪报）。 */
export const STALE_PENDING_MS: number = 10 * 60 * 1000;
/** 到备份点后给 1 小时宽限（备份可能正在跑或刚打开 App 还没补跑完）。 */
export const BACKUP_GRACE_MS: number = 60 * 60 * 1000;

const DEFAULT_BACKUP_MIN: number = 23 * 60;

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

/** 'HH:mm' → 当天分钟数；非法返回 fallback。 */
export function clockMinute(text: string, fallback: number): number {
  const s: string = text.trim();
  const i: number = s.indexOf(':');
  if (i <= 0 || i === s.length - 1 || s.indexOf(':', i + 1) >= 0) {
    return fallback;
  }
  const h: number = Number(s.substring(0, i));
  const m: number = Number(s.substring(i + 1));
  if (Number.isNaN(h) || Number.isNaN(m)) {
    return fallback;
  }
  if (h < 0 || h > 23 || m < 0 || m > 59 || Math.floor(h) !== h || Math.floor(m) !== m) {
    return fallback;
  }
  return h * 60 + m;
}

/** now 所在自然日的 HH:mm 时刻（毫秒）。 */
function atClock(dayMs: number, minute: number): number {
  const d: Date = new Date(dayMs);
  d.setHours(0, 0, 0, 0);
  d.setMinutes(minute);
  return d.getTime();
}

/** 最近一次已到点的 HH:mm（≤ now）。 */
export function mostRecentClock(at: string, now: number): number {
  const min: number = clockMinute(at, DEFAULT_BACKUP_MIN);
  const today: number = atClock(now, min);
  if (today <= now) {
    return today;
  }
  const d: Date = new Date(today);
  d.setDate(d.getDate() - 1);
  return d.getTime();
}

/** 下一次 HH:mm（> now）。 */
export function nextClock(at: string, now: number): number {
  const min: number = clockMinute(at, DEFAULT_BACKUP_MIN);
  const today: number = atClock(now, min);
  if (today > now) {
    return today;
  }
  const d: Date = new Date(today);
  d.setDate(d.getDate() + 1);
  return d.getTime();
}

function sameDay(a: Date, b: Date): boolean {
  return a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate();
}

/** 下次备份时刻的人话写法（照原版 nextBackupText：凌晨 <6 点写“凌晨 H:MM”，今天 HH:MM，明天“明天 HH:MM”）。 */
export function nextBackupText(at: number, now: number): string {
  const d: Date = new Date(at);
  const hm: string = `${d.getHours()}:${pad2(d.getMinutes())}`;
  if (d.getHours() < 6) {
    return `凌晨 ${hm}`;
  }
  const n: Date = new Date(now);
  if (sameDay(d, n)) {
    return hm;
  }
  const tm: Date = new Date(n.getTime());
  tm.setDate(tm.getDate() + 1);
  if (sameDay(d, tm)) {
    return `明天 ${hm}`;
  }
  return `${d.getMonth() + 1}/${d.getDate()} ${hm}`;
}

/** 备份时间短写：M/D HH:MM。 */
export function shortTime(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getMonth() + 1}/${d.getDate()} ${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

/** 一切正常时那行摘要（原版 facts 拼接口径）。 */
export function factsText(f: HealthFacts, now: number): string {
  const parts: string[] = [];
  if (f.stableDays !== null) {
    parts.push(`连续稳定 ${f.stableDays} 天`);
  }
  if (f.interruptionsToday !== null) {
    parts.push(`今天中断 ${f.interruptionsToday} 次`);
  }
  if (f.nextBackupAt !== null) {
    parts.push(`下次备份 ${nextBackupText(f.nextBackupAt, now)}`);
  }
  return parts.join(' · ');
}

export function emptyHealthReport(): HealthReport {
  return {
    issues: [],
    facts: { stableDays: null, interruptionsToday: null, nextBackupAt: null },
    checkedAt: 0,
  };
}

/**
 * 体检规则（对齐原版 HealthRules）：Critical 在前，同严重级别保持登记顺序，最多取 3 条。
 * 严重级别排序用两段过滤拼接，稳定不依赖 sort 实现细节。
 */
export function healthReport(input: HealthInputs): HealthReport {
  const now: number = input.now;
  const issues: HealthIssue[] = [];

  // 1. 麦克风权限：没有就完全录不了音（Critical）。
  if (!input.micGranted) {
    issues.push({
      id: 'permissions', severity: HealthSeverity.Critical,
      title: '录不了音', detail: '缺少麦克风权限', fix: 'permissions', fixLabel: '去开启',
    });
  }
  // 1b. 位置足迹：开了“记录全天位置”，但没授权或系统定位总开关关着 → 一个点都不会记（对齐原版 LocationPage 两种提示）。
  //     备份导入会带回 locationOn=true，换机后权限/系统开关不会跟着来，必须在体检卡上主动提醒，不能显示“一切正常”。
  if (input.locationOn && (!input.locationPermitted || !input.locationSystemOn)) {
    let why: string = '没有定位权限';
    if (!input.locationPermitted && !input.locationSystemOn) {
      why = '没有定位权限，系统定位也没开';
    } else if (input.locationPermitted) {
      why = '系统定位没开';
    }
    issues.push({
      id: 'location', severity: HealthSeverity.Warning,
      title: '位置足迹没在记录', detail: why, fix: 'openLocation', fixLabel: '去看看',
    });
  }
  // 2. 通知权限：影响待办/到点提醒，鸿蒙上不影响录音采集本身，按 Warning 提示（原版是 Critical 合并项）。
  if (!input.notifGranted) {
    issues.push({
      id: 'notify', severity: HealthSeverity.Warning,
      title: '提醒可能收不到', detail: '通知权限没开', fix: 'notify', fixLabel: '去开启',
    });
  }
  // 3. 录音没开：停录时段与手动暂停是用户自己选的，不算故障（同原版口径）。
  if (!input.listening && !input.inQuietPeriod && !input.manualPaused) {
    issues.push({
      id: 'listening', severity: HealthSeverity.Critical,
      title: '录音没开', detail: '现在不会录任何声音', fix: 'startListening', fixLabel: '打开',
    });
  }
  // 4. 整理模型没配：录音转写都在，但不会自动整理成事件/待办。
  if (!input.modelReady) {
    issues.push({
      id: 'model', severity: HealthSeverity.Critical,
      title: '不会自动整理', detail: '还没设置整理模型', fix: 'openModel', fixLabel: '去设置',
    });
  }
  // 5. 转写没配：有录音也出不来原话。
  if (!input.transcriptReady) {
    issues.push({
      id: 'transcript', severity: HealthSeverity.Warning,
      title: '原话转不出来', detail: '转写还没设置好', fix: 'openTranscript', fixLabel: '去设置',
    });
  }
  // 6. 待转写积压：排队超 10 分钟还没转写（离线整夜/服务异常）。不冒充“失败段数”。
  if (input.stalePending > 0) {
    issues.push({
      id: 'transcript-pending', severity: HealthSeverity.Warning,
      title: `有 ${input.stalePending} 段录音还没转写`, detail: '排队超过 10 分钟，点开看看',
      fix: 'openTranscript', fixLabel: '去看看',
    });
  }
  // 7. 备份：自动备份已开、已过最近一个备份点 1 小时仍没有成功记录（备份失败/没跑成）。
  let nextBackupAt: number | null = null;
  if (input.autoBackup) {
    const due: number = mostRecentClock(input.autoBackupAt, now);
    nextBackupAt = nextClock(input.autoBackupAt, now);
    if (now - due > BACKUP_GRACE_MS && input.lastBackupAt < due) {
      issues.push({
        id: 'backup', severity: HealthSeverity.Warning,
        title: '备份没成功',
        detail: input.lastBackupAt > 0 ? `上次成功：${shortTime(input.lastBackupAt)}` : '还没成功备份过',
        fix: 'openBackup', fixLabel: '去看看',
      });
    }
  }
  // 8. 推送通道配置：开了自动推送但所选渠道没配好 → 到点必然发不出去。
  if (input.autoPush) {
    if (input.pushChannel === 'mail') {
      if (!input.mailReady) {
        issues.push({
          id: 'push-config', severity: HealthSeverity.Warning,
          title: '每日推送发不出去', detail: '邮件通道还没配好', fix: 'openPush', fixLabel: '去设置',
        });
      }
    } else if (!input.nutstoreReady) {
      issues.push({
        id: 'push-config', severity: HealthSeverity.Warning,
        title: '每日推送发不出去', detail: '坚果云还没配置', fix: 'openPush', fixLabel: '去设置',
      });
    }
    // 9. 最近一次推送失败（同原版“备份没成功”的最近一次失败语义）。
    if (!input.lastPushOk) {
      issues.push({
        id: 'push-failed', severity: HealthSeverity.Warning,
        title: '推送没成功', detail: '最近一次推送失败', fix: 'openPush', fixLabel: '去看看',
      });
    }
  }

  const critical: HealthIssue[] = [];
  const warning: HealthIssue[] = [];
  for (let i = 0; i < issues.length; i++) {
    if (issues[i].severity === HealthSeverity.Critical) {
      critical.push(issues[i]);
    } else {
      warning.push(issues[i]);
    }
  }
  const sorted: HealthIssue[] = critical.concat(warning);
  const top: HealthIssue[] = sorted.length > HEALTH_MAX_ISSUES ? sorted.slice(0, HEALTH_MAX_ISSUES) : sorted;
  return {
    issues: top,
    facts: { stableDays: null, interruptionsToday: null, nextBackupAt: nextBackupAt },
    checkedAt: now,
  };
}
