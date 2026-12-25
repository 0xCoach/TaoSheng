/**
 * P4 到点任务：让"该出稿、该推送"不依赖用户恰好去点开某个页面。
 *
 * 为什么需要这一层：夜报原来只在「睡眠报告」页 onPageShow 时补齐
 * （SleepPage → NightWeek.ensure），而人不会每周一准点去点夜间睡眠——
 * 那一周就永远不出稿，也永远不推送。定时任务不是“再加一个模块”，
 * 而是给“到点该发生的事”一个统一、幂等的入口。
 *
 * 三处入口，共用同一份幂等逻辑：
 *   1. App 回前台（EntryAbility.onForeground，延后 3 秒避开首帧）；
 *   2. 整夜录音的 30 秒心跳（SleepTracker.tick）——熄屏时这是唯一还在动的节拍，
 *      因为夜间监测持有音频长时任务，进程和主线程都活着（昨晚 9 小时 16458 个 2 秒窗就是证据）；
 *   3. 录音页/睡眠页在前台时的同一条心跳（同上调用点）。
 *
 * 纪律：beat() 只做一次时间比较和置位，IO 与网络全部交给 setTimeout(0) 之后的异步任务，
 * 不阻塞音频回调（和 Recorder.readData 同一个原则）。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { DigestResult } from './Digest';
import { NightPoint, NightTrend } from './NightTrend';
import { NightWeek, NightWeekReport } from './NightWeek';
import { MailPush } from './MailPush';
import { MailResult } from './Smtp';
import { Retention } from './Retention';
import { StarWatch } from './StarWatch';
import { FootprintPushResult, PushDaily, PushRecord, PushResult, PushSub, PushTiming, PUSH_ALL_KINDS } from './PushDaily';
import { Backup, BackupResult } from './Backup';
import { Diary, ReviewDoc } from './Diary';
import { DayDiary, DiarySyncOut } from './DayDiary';
import { MemoryStore } from './MemoryStore';
import { SkillEngine } from './SkillEngine';
import { SleepRetention } from './SleepRetention';
import { NightNotify } from './NightNotify';
import { NightThread } from './NightThread';
import { Settings, AppFlags } from './Settings';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

/** 两次检查之间最少隔 5 分钟：心跳是 30 秒一次，但周报这种任务不需要那么勤。 */
const BEAT_MIN_MS: number = 5 * 60 * 1000;

/** 没出稿时，隔多久留一条“检查过了”的痕迹（一天一条，避免日志刷屏）。 */
const WATCH_MIN_MS: number = 12 * 60 * 60 * 1000;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 一轮周报检查的结果：note 为空表示这一轮没有新稿。 */
interface WeekPass {
  note: string;
  points: NightPoint[];
}

interface SchedState {
  /** 已经发过邮件的周（2026-W50），避免重复打扰。 */
  mail: string[];
  /** #245 已经发过本机通知的周，避免重复提醒。 */
  weekNotify?: string[];
  /** 已经推过足迹的日期（2026-12-15 / 2026-12-15:none），一天一条，避免节拍重复推。 */
  fp: string[];
  /** 上次真正做了事的时间。 */
  lastMs: number;
  /** 上次做了什么的简短记录，设置页/日志用。 */
  lastNote: string;
}

export class Sched {
  private static lastBeat: number = 0;
  private static busy: boolean = false;

  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/sched.json`;
  }

  static load(ctx: common.Context): SchedState {
    try {
      if (fileIo.accessSync(Sched.path(ctx))) {
        const s: SchedState = JSON.parse(fileIo.readTextSync(Sched.path(ctx))) as SchedState;
        if (s.mail === undefined) {
          s.mail = [];
        }
        if (s.weekNotify === undefined) {
          s.weekNotify = [];
        }
        if (s.fp === undefined) {
          s.fp = [];
        }
        if (s.lastMs === undefined) {
          s.lastMs = 0;
        }
        if (s.lastNote === undefined) {
          s.lastNote = '';
        }
        return s;
      }
    } catch (e) {
      log('sched_load_error', `${e}`);
    }
    return { mail: [], weekNotify: [], fp: [], lastMs: 0, lastNote: '' };
  }

  private static save(ctx: common.Context, s: SchedState): void {
    try {
      const f: fileIo.File = fileIo.openSync(Sched.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(s));
      fileIo.closeSync(f);
    } catch (e) {
      log('sched_save_error', `${e}`);
    }
  }

  /** 上次检查时间与结果，给页面显示“什么时候查过”，也可用来判断定时到底有没有跑。 */
  static lastNote(ctx: common.Context): string {
    const s: SchedState = Sched.load(ctx);
    return s.lastNote;
  }

  /**
   * 到点了就做事。任何线程都能调：只比较时间、置位，然后排一次异步任务。
   * force=true 用于用户手动点“立即检查”（不受 5 分钟节流限制）。
   */
  static beat(ctx: common.Context, force: boolean = false): void {
    const now: number = Date.now();
    if (!force && now - Sched.lastBeat < BEAT_MIN_MS) {
      return;
    }
    if (Sched.busy) {
      return;
    }
    Sched.lastBeat = now;
    Sched.busy = true;
    setTimeout(() => {
      Sched.run(ctx).then((r: string) => {
        Sched.busy = false;
        if (r !== '') {
          log('sched_run', r);
        }
      }).catch((e: Error) => {
        Sched.busy = false;
        log('sched_error', `${e.message}`);
      });
    }, 0);
  }

  private static async run(ctx: common.Context): Promise<string> {
    const st: SchedState = Sched.load(ctx);
    const now: number = Date.now();
    // 原声保留：每天一次，内部自己判断“是否关闭 / 今天是否已跑过”。
    const retain: string = Retention.sweep(ctx, now);
    // #245 夜间片段保留：确认过 90 天、其余 7 天，只删片段不删统计。
    try {
      SleepRetention.prune(ctx, now);
    } catch (e) {
      log('sleep_retention_error', `${e}`);
    }
    // #245 起床后 30 分钟内问一句“要记一下梦吗？”（受 nightDreamPrompt 开关控制）。
    let dreamN: number = 0;
    try {
      dreamN = await NightNotify.promptDreams(ctx, now);
    } catch (e) {
      log('night_dream_prompt_error', `${e}`);
    }
    // 重点三天没进展：跟到点任务同一个节拍，不需要用户恰好打开记忆页。
    let starN: number = 0;
    try {
      starN = await StarWatch.check(ctx, now);
    } catch (e) {
      log('star_check_error', `${e}`);
    }
    const pass: WeekPass = await Sched.weekly(ctx, st);
    const dailyNote: string = await Sched.daily(ctx, now, false);
    const fpNote: string = await Sched.footprint(ctx, st, now);
    const notes: string[] = [];
    if (retain !== '') {
      notes.push(retain);
    }
    if (dreamN > 0) {
      notes.push(`dream=${dreamN}`);
    }
    if (dailyNote !== '') {
      notes.push(dailyNote);
    }
    if (starN > 0) {
      notes.push(`star=${starN}`);
    }
    if (pass.note !== '') {
      notes.push(pass.note);
    }
    if (fpNote !== '') {
      notes.push(fpNote);
    }
    if (notes.length > 0) {
      st.lastMs = now;
      st.lastNote = notes.join(',');
      Sched.save(ctx, st);
      return st.lastNote;
    }
    // 什么都没做也留个痕迹：每天第一条检查记下“算到哪了”，
    // 否则从日志和界面上都看不出定时到底有没有在跑。
    if (now - st.lastMs >= WATCH_MIN_MS) {
      const note: string = Sched.watch(pass.points, now);
      st.lastMs = now;
      st.lastNote = note;
      Sched.save(ctx, st);
      return note;
    }
    return '';
  }

  /**
   * 每日三件事（对齐原版的到点行为，时间都可在设置里改，默认 23:00）：
   *   1. 自动备份：到点备份一次，今天没备过就补；跨天回来也能补做，不只认“整点那一刻”。
   *   2. 每日回顾（日记）：到点生成当天的回顾；当天还没整理就先整理一次再出回顾。
   *   3. 每日文档推送：到点把当天文档推到选定的那个渠道（坚果云或邮件，二选一）。
   * 全部一天只做一次；失败的备份不记“已做”，下一轮节拍会重试。
   */
  private static async daily(ctx: common.Context, now: number, force: boolean): Promise<string> {
    const notes: string[] = [];
    const day: string = Sched.dateOf(now);
    const head: number = Sched.dayStart(now);
    if (AppFlags.autoBackup) {
      const due: number = Sched.todayAt(AppFlags.autoBackupAt, now);
      // 到点后：今天没备过就做；还没到今天到点（凌晨/上午）时，若昨天那个点也错过了（上次成功早于昨天到点），
      // 立刻补做昨天那次——否则一次错过要等到今晚 23:00 才再有备份（2026-12-18 夜失败后整天没补的根因之二）。
      // lastBackupAt=0（从没备份过）不触发跨天补做，仍等今天到点或手动备。
      const missedYesterday: boolean = AppFlags.lastBackupAt > 0 && AppFlags.lastBackupAt < due - 86400000;
      const go: boolean = force ? AppFlags.lastBackupAt < head
        : (now >= due ? AppFlags.lastBackupAt < due : missedYesterday);
      if (go) {
        const b: BackupResult = await Backup.run(ctx);
        if (b.ok) {
          Settings.saveLastBackupAt(ctx, now);
          // 对齐原版：每晚自动备份成功后才顺带同步日记（昨天+今天，不含原话）；失败不影响备份结果。
          try {
            const ds: DiarySyncOut = await DayDiary.syncCloud(ctx, now);
            if (!ds.skipped) {
              notes.push(`dsync=${ds.ok}:${ds.failed}`);
              log('sched_diary_sync', `${ds.ok}:${ds.failed}`);
            }
          } catch (e) {
            log('sched_diary_sync_error', `${e}`);
          }
        }
        notes.push(`bk=${b.ok ? 1 : 0}:${b.unchanged ? 1 : 0}:${b.code}:${b.bytes}`);
        log('sched_backup', `${b.ok ? 1 : 0}:${b.unchanged ? 1 : 0}:${b.code}`);
      }
    }
    if (AppFlags.autoDiary) {
      const due: number = Sched.todayAt(AppFlags.autoDiaryAt, now);
      const old: ReviewDoc | undefined = Diary.load(ctx, day);
      const done: boolean = old !== undefined && old.ok;
      const gate: boolean = force || now >= due;
      if (gate && !done && MemoryStore.transcripts(ctx, day).length > 0) {
        let events: number = MemoryStore.loadDay(ctx, day).events.length;
        if (events === 0) {
          try {
            if (force) {
              // 手动补做仍整理当天全部原话（force 语义）。
              const dg: DigestResult = await MemoryStore.runDigest(ctx, day);
              events = dg.events.length;
            } else {
              // #246 自动回顾前的补整理也遵守 gap/maxWait；未说稳就不强行出半截回顾。
              const readyIds: string[] = MemoryStore.autoReadyIds(ctx, day, now);
              if (readyIds.length === 0) {
                log('sched_diary_digest_wait', `${day}:not_settled`);
              } else {
                const dg: DigestResult = await MemoryStore.runDigest(ctx, day, readyIds);
                events = dg.events.length;
              }
            }
          } catch (e) {
            log('sched_diary_digest_error', `${e}`);
          }
        }
        if (events > 0) {
          const d: ReviewDoc = await Diary.generate(ctx, day);
          notes.push(`diary=${d.ok ? 1 : 0}`);
          log('sched_diary', `${day}:${d.ok ? 1 : 0}:${d.sections.length}`);
        }
      }
    }
    if (AppFlags.autoPush || force) {
      const pn: string = await Sched.pushDue(ctx, day, now, force);
      if (pn !== '') {
        notes.push(pn);
      }
    }
    SkillEngine.runDue(ctx).catch((e: Error) => {
      log('sched_skill_due_error', e.message);
    });
    return notes.join(',');
  }

  /** 手动/自测触发一次每日三件事：忽略时间点，但同一件事当天做过就不再重做。 */
  static async dailyNow(ctx: common.Context): Promise<string> {
    return Sched.daily(ctx, Date.now(), true);
  }

  /** 一条推送记录是否包含某类内容；老记录没有 kinds 字段，按全量算。 */
  private static recHasKind(rec: PushRecord, kind: string): boolean {
    if (rec.kinds === undefined || rec.kinds === null || rec.kinds.length === 0) {
      return true;
    }
    return rec.kinds.indexOf(kind) >= 0;
  }

  private static lastOk(ctx: common.Context, day: string, kind: string): PushRecord | undefined {
    const hist: PushRecord[] = PushDaily.history(ctx);
    for (let i = 0; i < hist.length; i++) {
      if (hist[i].day === day && hist[i].ok && Sched.recHasKind(hist[i], kind)) {
        return hist[i];
      }
    }
    return undefined;
  }

  private static minuteOf(now: number): number {
    const d: Date = new Date(now);
    return d.getHours() * 60 + d.getMinutes();
  }

  private static isoWeekday(now: number): number {
    const d: Date = new Date(now);
    const w: number = d.getDay();
    return w === 0 ? 7 : w;
  }

  private static weekdayAllowed(days: number[], now: number): boolean {
    if (days === undefined || days === null || days.length === 0 || days.length >= 7) {
      return true;
    }
    return days.indexOf(Sched.isoWeekday(now)) >= 0;
  }

  /** 当天定时 / 有变化就推：判断今天此刻是否该推这一类内容（对齐原版 PushTiming）。 */
  private static timingDueToday(t: PushTiming, now: number, last: PushRecord | undefined,
    changed: boolean, hasData: boolean): boolean {
    if (!hasData || t === undefined || t === null) {
      return false;
    }
    if (t.type === 'change') {
      if (!changed) {
        return false;
      }
      if (last === undefined) {
        return true;
      }
      const gap: number = t.gap !== undefined && t.gap >= 5 ? t.gap : 30;
      return now - last.at >= gap * 60000;
    }
    if (t.type === 'today') {
      if (!Sched.weekdayAllowed(t.weekdays, now)) {
        return false;
      }
      const cur: number = Sched.minuteOf(now);
      const times: number[] = t.times !== undefined && t.times !== null ? t.times : [];
      let lastSlot: number = -1;
      for (let i = 0; i < times.length; i++) {
        if (times[i] <= cur && times[i] > lastSlot) {
          lastSlot = times[i];
        }
      }
      if (lastSlot < 0) {
        return false;
      }
      const slotMs: number = Sched.midnightOf(now) + lastSlot * 60000;
      return last === undefined || last.at < slotMs;
    }
    return false;
  }

  /** 每天一次推前一天：今天到点且昨天已有原话、该内容还没推过。 */
  private static yesterdayDue(t: PushTiming, now: number, last: PushRecord | undefined,
    hasData: boolean): boolean {
    if (!hasData || t === undefined || t === null || t.type !== 'yesterday') {
      return false;
    }
    const at: number = t.at >= 0 && t.at < 1440 ? t.at : 8 * 60;
    const slotMs: number = Sched.midnightOf(now) + at * 60000;
    if (now < slotMs) {
      return false;
    }
    return last === undefined || last.at < slotMs;
  }

  /**
   * 按「什么时候推」逐类判断并推送（对齐原版 PushTiming）：
   * records / lines / topics / things 各自 change/today/yesterday/manual；睡眠 null=整理完就推 或 定时；
   * 回顾与提醒生成后随下一次推送带走。只推本次到点的内容，避免一类到点把另一类提前送出去。
   */
  private static async pushDue(ctx: common.Context, day: string, now: number, force: boolean): Promise<string> {
    const sub: PushSub = PushDaily.loadSub(ctx);
    const yday: string = Sched.dateOf(now - 86400000);
    const rows = MemoryStore.transcripts(ctx, day);
    const yrows = MemoryStore.transcripts(ctx, yday);
    const events: number = MemoryStore.loadDay(ctx, day).events.length;
    const yevents: number = MemoryStore.loadDay(ctx, yday).events.length;
    const todayKinds: string[] = [];
    const ydayKinds: string[] = [];
    if (force) {
      if (sub.records.length > 0) {
        todayKinds.push('records');
      }
      if (sub.lines !== 'off') {
        todayKinds.push('lines');
      }
      if (sub.topics) {
        todayKinds.push('topics');
      }
      if (sub.things) {
        todayKinds.push('things');
      }
      if (sub.sleep) {
        todayKinds.push('sleep');
      }
      if (sub.dailyReview || sub.weeklyReview || sub.skillCards || sub.reminders) {
        todayKinds.push('summaries');
      }
    } else {
      if (sub.records.length > 0) {
        const last: PushRecord | undefined = Sched.lastOk(ctx, day, 'records');
        const changed: boolean = last === undefined || last.rows === undefined || last.rows !== rows.length ||
          last.events !== events;
        if (sub.recordsTiming !== undefined && sub.recordsTiming.type === 'yesterday') {
          if (Sched.yesterdayDue(sub.recordsTiming, now, Sched.lastOk(ctx, yday, 'records'), yrows.length > 0)) {
            ydayKinds.push('records');
          }
        } else if (Sched.timingDueToday(sub.recordsTiming, now, last, changed, rows.length > 0)) {
          todayKinds.push('records');
        }
      }
      if (sub.lines !== 'off') {
        const last: PushRecord | undefined = Sched.lastOk(ctx, day, 'lines');
        const changed: boolean = last === undefined || last.rows === undefined || last.rows !== rows.length;
        if (sub.linesTiming !== undefined && sub.linesTiming.type === 'yesterday') {
          if (Sched.yesterdayDue(sub.linesTiming, now, Sched.lastOk(ctx, yday, 'lines'), yrows.length > 0)) {
            ydayKinds.push('lines');
          }
        } else if (Sched.timingDueToday(sub.linesTiming, now, last, changed, rows.length > 0)) {
          todayKinds.push('lines');
        }
      }
      if (sub.topics) {
        const last: PushRecord | undefined = Sched.lastOk(ctx, day, 'topics');
        const changed: boolean = last === undefined || last.rows === undefined || last.rows !== rows.length;
        if (Sched.timingDueToday(sub.topicsTiming, now, last, changed, rows.length > 0)) {
          todayKinds.push('topics');
        }
      }
      if (sub.things) {
        const last: PushRecord | undefined = Sched.lastOk(ctx, day, 'things');
        const changed: boolean = last === undefined || last.rows === undefined || last.rows !== rows.length;
        if (Sched.timingDueToday(sub.thingsTiming, now, last, changed, rows.length > 0)) {
          todayKinds.push('things');
        }
      }
      if (sub.sleep && rows.length > 0) {
        const last: PushRecord | undefined = Sched.lastOk(ctx, day, 'sleep');
        let hasNight: boolean = false;
        try {
          hasNight = NightThread.forDay(ctx, day) !== '';
        } catch (e) {
          hasNight = false;
        }
        if (hasNight && (sub.sleepAt === undefined || sub.sleepAt === null || sub.sleepAt < 0)) {
          // 整理完就推：醒来后整理出昨晚内容且今天还没推过睡眠摘要，就推一次
          if (last === undefined) {
            todayKinds.push('sleep');
          }
        } else if (hasNight) {
          const slotMs: number = Sched.midnightOf(now) + sub.sleepAt * 60000;
          if (now >= slotMs && (last === undefined || last.at < slotMs)) {
            todayKinds.push('sleep');
          }
        }
      }
      if (sub.dailyReview || sub.weeklyReview || sub.skillCards || sub.reminders) {
        const due: number = Sched.todayAt(AppFlags.autoDiaryAt, now);
        const last: PushRecord | undefined = Sched.lastOk(ctx, day, 'summaries');
        if (now >= due && (last === undefined || last.at < due)) {
          todayKinds.push('summaries');
        }
      }
    }
    const notes: string[] = [];
    if (todayKinds.length > 0) {
      const fresh: boolean = MemoryStore.loadDay(ctx, day).events.length === 0;
      const r: PushResult = await PushDaily.run(ctx, day, fresh, undefined, false,
        force ? undefined : todayKinds);
      notes.push(`push=${r.ok ? 1 : 0}:${r.record.dailyCode}:${r.record.targets ?? ''}`);
      log('sched_push', `${day}:${todayKinds.join('+')}:${r.ok ? 1 : 0}:${r.record.dailyCode}:${r.record.targets ?? ''}`);
    }
    if (ydayKinds.length > 0) {
      const freshY: boolean = yevents === 0;
      const ry: PushResult = await PushDaily.run(ctx, yday, freshY, undefined, false, ydayKinds);
      notes.push(`push_y=${ry.ok ? 1 : 0}:${ry.record.dailyCode}:${ry.record.targets ?? ''}`);
      log('sched_push_yesterday', `${yday}:${ydayKinds.join('+')}:${ry.ok ? 1 : 0}:${ry.record.dailyCode}:${ry.record.targets ?? ''}`);
    }
    return notes.join(',');
  }

  /** 今天 00:00。 */
  private static dayStart(now: number): number {
    const d: Date = new Date(now);
    d.setHours(0, 0, 0, 0);
    return d.getTime();
  }

  /** 今天这个时间点（毫秒）。时间串非法时按 23:00。 */
  private static todayAt(at: string, now: number): number {
    const min: number = Settings.clockMin(at);
    const m: number = min < 0 ? 23 * 60 : min;
    const d: Date = new Date(now);
    d.setHours(0, 0, 0, 0);
    return d.getTime() + m * 60000;
  }

  /** 今天这个时间点之后，是不是已经成功推过一次（失败的不算，下一轮还能补）。 */
  private static pushedOk(ctx: common.Context, day: string, fromMs: number): boolean {
    const hist = PushDaily.history(ctx);
    for (let i = 0; i < hist.length; i++) {
      if (hist[i].day === day && hist[i].ok && hist[i].at >= fromMs) {
        return true;
      }
    }
    return false;
  }

  /**
   * 每日足迹到点推（对齐原版 FootprintPushWork + subscription.footprint/footprintAt）：
   * 原版是独立通道、到点单推，不依赖你有没有点开每日文档；鸿蒙这边同样给一条独立节拍，
   * 否则「每日足迹」只在手动重推当天时顺带上一次，到点不会自己发。
   * 去重用 sched.json 里的 fp 名单（记「日期」或「日期:none」），同一天只推一次。
   */
  private static async footprint(ctx: common.Context, st: SchedState, now: number): Promise<string> {
    const sub: PushSub = PushDaily.loadSub(ctx);
    if (!sub.footprint) {
      return '';
    }
    const day: string = Sched.dateOf(now);
    const dueToday: number = Sched.midnightOf(now) + sub.footprintAt * 60000;
    // 没到点就等；过了点（哪怕已经跨到第二天凌晨被节拍追上）仍然补当天的，别让人白等一天
    if (now < dueToday) {
      return '';
    }
    if (st.fp.indexOf(day) >= 0 || st.fp.indexOf(`${day}:none`) >= 0) {
      return '';
    }
    let note: string = '';
    try {
      const r: FootprintPushResult = await PushDaily.pushFootprint(ctx, day);
      if (r.empty) {
        st.fp.push(`${day}:none`);
        note = `fp=${day}:none`;
      } else if (r.ok) {
        st.fp.push(day);
        note = `fp=${day}:ok`;
      } else {
        // 失败不记已推：下一轮节拍要能重试
        note = `fp=${day}:fail:${r.err}`;
      }
    } catch (e) {
      note = `fp=${day}:err:${e}`;
    }
    while (st.fp.length > 7) {
      st.fp.shift();
    }
    return note;
  }

  /** 2026-12-15（本地时区）。 */
  private static dateOf(ms: number): string {
    const d: Date = new Date(ms);
    return `${d.getFullYear()}-${Sched.p2(d.getMonth() + 1)}-${Sched.p2(d.getDate())}`;
  }

  private static midnightOf(ms: number): number {
    const d: Date = new Date(ms);
    d.setHours(0, 0, 0, 0);
    return d.getTime();
  }

  private static p2(n: number): string {
    return n < 10 ? `0${n}` : `${n}`;
  }

  /** “本周几晚、上周几晚”，给没出稿时的日志与页面说明用。 */
  private static watch(points: NightPoint[], now: number): string {
    const m0: number = NightWeek.monday(now);
    const cur: string = NightWeek.nightsIn(points, m0);
    const prev: string = NightWeek.nightsIn(points, m0 - 7 * 86400000);
    return `watch=${NightWeek.labelOf(m0)}:${cur},${NightWeek.labelOf(m0 - 7 * 86400000)}:${prev}`;
  }

  /**
   * 周报：补齐所有“整周已过完、有效夜 ≥3、还没有稿”的周，出稿后推坚果云并发邮件。
   * 出稿本身幂等（NightWeek.ensure 不覆盖已有周），所以重复跑不会重复出稿；
   * 邮件另外用 sched.json 里的 mail 名单去重，坚果云 put 覆盖同一路径天然幂等。
   */
  private static async weekly(ctx: common.Context, st: SchedState): Promise<WeekPass> {
    const points: NightPoint[] = NightTrend.load(ctx);
    if (!AppFlags.nightWeeklyReport) {
      return { note: '', points: points };
    }
    const now: number = Date.now();
    const includeNight: boolean = AppFlags.nightIncludeInPush;
    // #245 周一 09:00 之后才出上周稿；是否推坚果云由“推送里包含夜里”决定。
    const made: NightWeekReport[] = await NightWeek.ensure(ctx, points, now, includeNight);
    // 邮件只认“最新一份稿有没有发过”，不认“这一轮是不是我出的”。
    // 否则用户早上先点开睡眠报告（页面 onPageShow 也会 ensure 出稿），定时这边看到
    // 没有新稿，那封夜报就永远发不出去。
    const all: NightWeekReport[] = NightWeek.list(ctx);
    let sent: number = 0;
    let notified: number = 0;
    let fail: string = '';
    if (all.length > 0 && includeNight) {
      const r: NightWeekReport = all[0];
      if (st.weekNotify === undefined) {
        st.weekNotify = [];
      }
      if (!st.weekNotify.includes(r.label) && (made.length > 0 || Math.abs(now - r.at) <= 10 * 60 * 1000)) {
        try {
          if (await NightNotify.weeklyReport(ctx, r)) {
            st.weekNotify.push(r.label);
            notified = 1;
          }
        } catch (e) {
          log('night_week_notify_error', `${e}`);
        }
      }
      if (!st.mail.includes(r.label)) {
        const mr: MailResult = await MailPush.sendDoc(ctx, r.label, r.md, '夜报');
        // 220 = SMTP 链路通但还没填授权码：不是故障，也不能记成“已发”，配好后要能补发。
        if (mr.ok) {
          st.mail.push(r.label);
          sent = 1;
        } else if (mr.code !== 220) {
          fail = `${mr.code}:${mr.err}`;
        }
      }
    }
    if (made.length === 0 && sent === 0 && notified === 0 && fail === '') {
      return { note: '', points: points };
    }
    let out: string = `weekly=${made.length}`;
    if (notified > 0) {
      out += `:notify=${notified}`;
    }
    if (sent > 0) {
      out += `:mail=${sent}`;
    }
    if (fail !== '') {
      out += `:mailfail=${fail}`;
    }
    return { note: out, points: points };
  }
}
