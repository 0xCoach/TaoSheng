/**
 * 停录时段的「到点恢复」排程（R5-b）。
 *
 * 为什么必须交给系统：真机实测（2026-12-15 17:00–17:05，锁屏后台）证明，进入停录时段后
 * 常驻采集与录音都停了、长时任务也交还给了系统，进程虽然还驻留（ps 能看到 pid），但 JS
 * 定时器被冻结——17:05 时段结束后一声不响，录音没恢复，`recording_state.json` 也没重建。
 * 鸿蒙对三方应用没有"到点静默执行代码"的通道（AlarmManager 那套不存在），代理提醒
 * reminderAgentManager 是系统给的唯一定时能力：它由系统在到点拉起提醒，应用被冻结也能响。
 *
 * 所以这里的口径是：
 * 1. 进入停录时段就排一条日历型代理提醒，时刻 = 本段 endsAt；进程活着时定时器到点**静默
 *    恢复**（不打扰），恢复成功就把这条提醒取消，用户不会看到多余通知。
 * 2. 进程已被冻结（夜间/熄屏最常见）：到点由系统弹「安静时段结束 · 恢复录音」，点一下即
 *    回到 App 并立刻恢复录音（页面 tick 判定到已出窗会直接 startRecording）。
 * 3. 恢复时刻晚于 endsAt 就记 `quiet_resume_late`，缺口按 Quiet.recordingGaps 如实算，
 *    不假装"准点恢复"。
 *
 * 幂等靠 key = `quiet|ruleId|endsAt`：同一段只排一条，段变了重排、段结束取消。
 */
import { reminderAgentManager } from '@kit.BackgroundTasksKit';
import { notificationManager } from '@kit.NotificationKit';
import { common } from '@kit.AbilityKit';
import { BuildInfo } from './BuildInfo';
import { fileIo } from '@kit.CoreFileKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { QuietWindow } from './Quiet';
import { Reminders } from './Reminders';

const FILE: string = 'quiet_resume.json';
/** 距结束不到 60 秒再排提醒没有意义（系统会立刻弹），也来不及点。 */
export const MIN_LEAD_MS: number = 60 * 1000;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface Book {
  key: string;
  reminderId: number;
  at: number;
}

export class QuietResume {
  private static path: string = '';
  /**
   * 1700002 撞上之后多久不再试（毫秒）。
   * 真机取证（2026-12-15 17:18，HarmonyOS 真机）：系统侧 `VerifyCloudCapability failed, capability =
   * reminder_capability`，publishReminder 一律 1700002，而此时系统里有效提醒数为 **0** —— 不是配额
   * 满了，是本机没给这个应用「提醒」能力（受限能力要随签名/上架授权，调试包拿不到）。
   * 能力不会在运行期变，别每 10 秒撞一次；半小时重试一次，等正式签名换上来自然就通。
   */
  private static deniedUntil: number = 0;
  static readonly DENY_COOLDOWN_MS: number = 30 * 60 * 1000;

  static keyOf(w: QuietWindow): string {
    return `quiet|${w.rule.id}|${w.endsAt}`;
  }

  /** 是否值得排：离结束 >= MIN_LEAD_MS 才排 */
  static worthArm(w: QuietWindow, now: number): boolean {
    return w.endsAt - now >= MIN_LEAD_MS;
  }

  private static load(ctx: common.Context): Book {
    if (QuietResume.path === '') {
      QuietResume.path = `${ctx.filesDir}/${FILE}`;
    }
    if (!fileIo.accessSync(QuietResume.path)) {
      return { key: '', reminderId: 0, at: 0 };
    }
    try {
      const txt: string = fileIo.readTextSync(QuietResume.path);
      if (txt.trim() === '') {
        return { key: '', reminderId: 0, at: 0 };
      }
      const b: Book = JSON.parse(txt) as Book;
      return {
        key: typeof b.key === 'string' ? b.key : '',
        reminderId: typeof b.reminderId === 'number' ? b.reminderId : 0,
        at: typeof b.at === 'number' ? b.at : 0
      };
    } catch (e) {
      log('quiet_resume_load_error', `${e}`);
      return { key: '', reminderId: 0, at: 0 };
    }
  }

  private static save(ctx: common.Context, b: Book): void {
    if (QuietResume.path === '') {
      QuietResume.path = `${ctx.filesDir}/${FILE}`;
    }
    try {
      const f: fileIo.File = fileIo.openSync(QuietResume.path,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(b));
      fileIo.closeSync(f);
    } catch (e) {
      log('quiet_resume_save_error', `${e}`);
    }
  }

  /** 进入停录时段时调用：同一段只排一次；换了段先撤旧的 */
  static async arm(ctx: common.UIAbilityContext, w: QuietWindow, now: number): Promise<boolean> {
    const key: string = QuietResume.keyOf(w);
    const book: Book = QuietResume.load(ctx);
    if (book.key === key && book.reminderId > 0) {
      log('quiet_resume_keep', key);
      return true;
    }
    if (book.reminderId > 0) {
      await QuietResume.cancelId(book.reminderId);
    }
    if (!QuietResume.worthArm(w, now)) {
      // 进来时已经快结束了：排上去系统会立刻弹，反而像误报，交给定时器
      QuietResume.save(ctx, { key: key, reminderId: 0, at: w.endsAt });
      log('quiet_resume_too_late', w.endsAt - now);
      return false;
    }
    if (now < QuietResume.deniedUntil) {
      // 本机没提醒能力：留个"这一段睡着了"的记账，出段后开 App 靠 onOpen 认领迟到
      QuietResume.save(ctx, { key: key, reminderId: 0, at: w.endsAt });
      return false;
    }
    const d: Date = new Date(w.endsAt);
    const req: reminderAgentManager.ReminderRequestCalendar = {
      reminderType: reminderAgentManager.ReminderType.REMINDER_TYPE_CALENDAR,
      dateTime: {
        year: d.getFullYear(), month: d.getMonth() + 1, day: d.getDate(),
        hour: d.getHours(), minute: d.getMinutes(), second: d.getSeconds()
      },
      title: '安静时段结束 · 恢复录音',
      content: `「${w.rule.name}」到点了，点一下接着录`,
      ringDuration: 3,
      snoozeTimes: 0,
      timeInterval: 0,
      slotType: notificationManager.SlotType.SERVICE_INFORMATION,
      wantAgent: {
        pkgName: BuildInfo.bundle(),
        abilityName: 'EntryAbility'
      }
    };
    try {
      const id: number = await reminderAgentManager.publishReminder(req);
      QuietResume.save(ctx, { key: key, reminderId: id, at: w.endsAt });
      log('quiet_resume_arm', `${key}:${id}`);
      return true;
    } catch (e) {
      const err = e as BusinessError;
      // 配额/能力失败：不记 id，下次 tick 还会再试，但不刷屏。
      // 顺手把系统里当前有效提醒条数记下来：接近 30 = 真超配额；个位数 = 提醒能力
      // 没授权（华为侧要单独开），两者修法完全不同，别瞎猜。
      log('quiet_resume_arm_error', `${err.code}`);
      const n: number = await Reminders.count();
      log('quiet_resume_arm_count', n);
      if (err.code === 1700002) {
        QuietResume.deniedUntil = now + QuietResume.DENY_COOLDOWN_MS;
        log('quiet_resume_denied', `${n}:${QuietResume.deniedUntil}`);
      }
      // 记下这一段，出段后开 App 由 onOpen 认领迟到秒数
      QuietResume.save(ctx, { key: key, reminderId: 0, at: w.endsAt });
      return false;
    }
  }

  /** 到点恢复成功（或规则改了、时段没了）就撤掉，别再多响一次 */
  static async clear(ctx: common.Context): Promise<void> {
    const book: Book = QuietResume.load(ctx);
    if (book.reminderId > 0) {
      await QuietResume.cancelId(book.reminderId);
      log('quiet_resume_clear', book.key);
    }
    if (book.reminderId > 0 || book.key !== '') {
      QuietResume.save(ctx, { key: '', reminderId: 0, at: 0 });
    }
  }

  /**
   * 打开/回前台时认领"我睡着了"的停录段：返回到点后晚了多少秒（0 = 不用管）。
   * 为什么需要它：本机没有提醒能力（1700002），进程被冻结就没法自己醒；用户点亮打开
   * App 是唯一必然发生的动作，所以在这里把缺口算清楚并落日志，而不是假装准点。
   */
  static async onOpen(ctx: common.Context, active: QuietWindow | null, now: number): Promise<number> {
    const book: Book = QuietResume.load(ctx);
    if (book.key === '' || book.at <= 0) {
      return 0;
    }
    if (active !== null || now < book.at) {
      // 还在时段里（或时钟没到）：这段还没结束，记账先留着
      return 0;
    }
    const late: number = Math.max(1, Math.round((now - book.at) / 1000));
    await QuietResume.clear(ctx);
    log('quiet_resume_on_open', `${book.key}:${late}`);
    return late;
  }

  private static async cancelId(id: number): Promise<void> {
    try {
      await reminderAgentManager.cancelReminder(id);
    } catch (e) {
      const err = e as BusinessError;
      log('quiet_resume_cancel_error', `${id}:${err.code}`);
    }
  }

  /** 供自测与页面显示用：当前排着的恢复时刻（0 = 没排） */
  static armedAt(ctx: common.Context): number {
    const b: Book = QuietResume.load(ctx);
    return b.reminderId > 0 ? b.at : 0;
  }

  /**
   * 把"该排的排上、不该排的撤掉"对齐一次当前状态。
   * 调用时机：页面启动/回前台、改了停录规则、改了"跳过本段"——规则一变，
   * 原来那条恢复提醒就指着旧的 endsAt，必须重排。
   */
  static async sync(ctx: common.UIAbilityContext, active: QuietWindow | null, now: number): Promise<void> {
    if (active === null) {
      await QuietResume.clear(ctx);
      return;
    }
    await QuietResume.arm(ctx, active, now);
  }
}
