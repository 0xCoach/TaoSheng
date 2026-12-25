/**
 * 数据与存储（P5 存储占用 + P1 备份历史/按日恢复）。
 * 一条原则：只让"可再生"的东西有删除按钮，转写/整理/备份连按钮都不给。
 */
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { picker } from '@kit.CoreFileKit';
import { AppColors, AppHeader, AppMetrics, SectionCard } from '../common/AppUi';
import { Nav } from '../common/Nav';
import { Backup, BackupResult, ExportOutcome } from '../core/Backup';
import { BackupEntry, BackupHistory, InspectResult, RestoreResult } from '../core/BackupHistory';
import { RestorePending, RestoreStatus } from '../core/RestorePending';
import { Storage, StorageUsage, UsageRow } from '../core/Storage';
import { Retention, RETAIN_OPTIONS, TrimPlan } from '../core/Retention';
import { Stars } from '../core/Stars';
import { Nutstore } from '../core/Nutstore';
import { Settings, AppFlags } from '../core/Settings';
import { BackupCrypto } from '../core/BackupCrypto';
import { AppRestart } from '../core/AppRestart';
import { coopTick } from '../core/Coop';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

@Entry
@Component
struct DataPage {
  @State rows: UsageRow[] = [];
  @State totalText: string = '';
  @State entries: BackupEntry[] = [];
  @State busy: boolean = false;
  @State msg: string = '';
  @State openName: string = '';
  @State inspectText: string = '';
  /** 备份包口令（留空=明文备份）。 */
  @State backupPass: string = '';
  /** 是否用包内凭据整文件覆盖本机（默认关：本机已填的邮箱/模型 Key 保留，仅补空字段）。 */
  @State replaceSecrets: boolean = false;
  /** 当前预览包是否带凭据（仅加密包可能有），决定是否展示覆盖勾选。 */
  @State inspectSecrets: boolean = false;
  /** 当前预览包是否需要恢复口令（鸿蒙外包加密 / 原版 bundle 内层加密都算）。 */
  @State inspectEncrypted: boolean = false;
  /** 上次恢复结果提示（成功/失败），来自 before-restore 标记，只读。 */
  @State restoreStatusText: string = '';
  /** 恢复口令（仅本次恢复用，不回写备份口令，除非勾选同时设为今后备份口令）。 */
  @State restorePass: string = '';
  /** 勾选：把本次恢复口令同时存为今后的备份口令。 */
  @State saveAsBackupPass: boolean = false;
  /** 恢复弹层（对齐原版 RestoreSheet）：口令/错误/二次确认都收在同一块里，不再散落在页面底部。 */
  @State restoreOpen: boolean = false;
  @State restoreTitle: string = '';
  @State restoreBody: string = '';
  @State restoreConfirm: boolean = false;
  @State restoreBusy: boolean = false;
  @State restoreFromPicked: boolean = false;
  /** 弹层内是否显示口令输入（加密包）。 */
  @State needRestorePass: boolean = false;
  /** 等待恢复的目标包本地路径与展示名。 */
  @State pendingPath: string = '';
  @State pendingName: string = '';
  /** 已暂存待重启完成：展示“立即重启”按钮。 */
  @State stagedReady: boolean = false;
  @State restarting: boolean = false;
  /** 恢复成功后显著提示：10 秒倒计时自动重启，也可稍后自己点。 */
  @State restartPromptOpen: boolean = false;
  @State restartCountdown: number = 0;
  @State restartFail: string = '';
  @State restartDetail: string = '';
  private restartTimer: number = -1;
  /** 本机文件选择器挑中的包（本地路径 + 展示名）。 */
  @State pickedPath: string = '';
  @State pickedLabel: string = '';
  @State remoteReady: boolean = false;
  /** 备份历史一次只摊 6 条，避免越备越多把页面拉成一条长龙 */
  @State showAllBackups: boolean = false;
  /** 原声保留策略：0 关；1/3/7/30 天。 */
  @State retainDays: number = 0;
  @State retainNote: string = '';
  @State retainText: string = '';
  @State retainAt: number = 0;
  /** 这一卡里的就地反馈：说清"刚才这一下发生了什么"，不用去页面底部找。 */
  @State retainMsg: string = '';
  /** 标了重点的原声一直留着（对齐原版 originalKeepStarred，默认开）。 */
  @State retainKeepStar: boolean = true;
  /** 一共标了几个重点，用来解释这个开关管着什么。 */
  @State starTotal: number = 0;
  /** #263：占用统计在后台分片跑，期间给一句“正在统计…”，不再卡着页面等 */
  @State scanning: boolean = false;
  /** 恢复口令错误（口令不对 / 缺口令）——对齐原版：留在口令区可重输 */
  @State restorePassErr: string = '';
  private static readonly PAGE: number = 6;
  /** 统计请求序号：并发刷新时只认最后一次结果（清理后旧扫描结果不会盖回来） */
  private usageSeq: number = 0;

  private visibleEntries(): BackupEntry[] {
    if (this.showAllBackups || this.entries.length <= DataPage.PAGE) {
      return this.entries;
    }
    return this.entries.slice(0, DataPage.PAGE);
  }

  aboutToDisappear(): void {
    this.stopRestartCountdown();
  }

  private stopRestartCountdown(): void {
    if (this.restartTimer !== -1) {
      clearInterval(this.restartTimer);
      this.restartTimer = -1;
    }
  }

  private startRestartCountdown(): void {
    this.stopRestartCountdown();
    this.restartCountdown = 10;
    this.restartTimer = setInterval(() => {
      if (!this.stagedReady || this.restarting) {
        this.stopRestartCountdown();
        return;
      }
      if (this.restartCountdown <= 1) {
        this.stopRestartCountdown();
        this.restartCountdown = 0;
        this.doRestart();
        return;
      }
      this.restartCountdown -= 1;
    }, 1000);
  }

  /** 用户选择稍后自己重启：停掉倒计时，保留暂存状态和卡片上的「立即重启」。 */
  private deferRestart(): void {
    this.stopRestartCountdown();
    this.restartPromptOpen = false;
    this.restartCountdown = 0;
    this.msg = '恢复已暂存。方便时点「立即重启」完成恢复；重启前新数据不会生效。';
  }

  aboutToAppear(): void {
    this.backupPass = AppFlags.backupPassphrase;
    this.refreshRestoreStatus();
    this.refreshUsage();
    this.refreshLocal();
    this.refreshRetain();
    this.pullRemote();
  }

  /** 把上次恢复的 done/failed 标记转成页面提示文案。 */
  private refreshRestoreStatus(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const st: RestoreStatus = RestorePending.lastRestoreStatus(ctx);
    if (st.kind === 'done') {
      this.restoreStatusText = `上次恢复已完成：应用 ${st.applied} 个文件、清理 ${st.removed} 个` +
        `${st.settings ? '，设置已导入' : ''}（${BackupHistory.stamp(st.at)}）`;
    } else if (st.kind === 'failed') {
      this.restoreStatusText = `上次恢复未完成：${st.err}；本机数据已按快照回滚，快照 ${st.snapshotZip}`;
    } else {
      this.restoreStatusText = '';
    }
  }

  private refreshRetain(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const p = Retention.load(ctx);
    this.retainDays = p.days;
    this.retainNote = p.lastNote;
    this.retainText = p.lastText;
    this.retainAt = p.lastAt;
    this.retainKeepStar = p.keepStarred;
    this.starTotal = Stars.load(ctx).length;
  }

  /** 关掉“重点原声一直留着”：确认后才生效，并立刻按新规则清一遍。 */
  private toggleKeepStar(on: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (on) {
      Retention.setKeepStarred(ctx, true);
      this.refreshRetain();
      this.retainMsg = '已开启：标了重点的原声以后不会再被自动清掉';
      return;
    }
    const plan: TrimPlan = Retention.plan(ctx, this.retainDays, Date.now(), false);
    AlertDialog.show({
      title: '连重点原声也清？',
      message: `关掉之后，标了重点的事所在的原声也会按保留时长清掉。\n` +
        (plan.segs > 0 ? `按当前保留 ${this.retainDays} 天，会一起删 ${plan.segs} 段、` +
          `约 ${Retention.human(plan.bytes)}。` : '现在没有到期的原声，暂时不会删东西。') +
        `\n文字、待办、整理、夜间数据都不动。`,
      autoCancel: true,
      primaryButton: {
        value: '还是留着',
        action: () => {
          this.retainKeepStar = true;
        },
      },
      secondaryButton: {
        value: '关掉并清理',
        fontColor: AppColors.danger,
        action: () => {
          Retention.setKeepStarred(ctx, false);
          const note: string = Retention.sweepNow(ctx, Date.now());
          this.retainMsg = '已关掉：重点原声也会按保留时长清';
          this.refreshRetain();
          this.refreshUsage();
          log('retain_keep_star_off', note);
        },
      },
    });
  }

  /** 选一档：会删东西就先给预估，确认后才生效。 */
  private pickRetain(days: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (days === this.retainDays) {
      return;
    }
    if (days <= 0) {
      Retention.setDays(ctx, 0);
      this.refreshRetain();
      this.retainMsg = '已关闭：以后不会再自动删原声';
      return;
    }
    const plan: TrimPlan = Retention.plan(ctx, days, Date.now(), this.retainKeepStar);
    const starBit: string = plan.starSegs > 0 ?
      `\n已标重点的 ${plan.starSegs} 段、约 ${Retention.human(plan.starBytes)} 会留着。` : '';
    const body: string = plan.days.length === 0 ?
      `保留 ${days} 天：现在没有到期的原声，暂时不会删任何东西。` + starBit :
      `保留 ${days} 天：会删掉 ${plan.days.length} 天里的 ${plan.segs} 段原声，` +
      `释放约 ${Retention.human(plan.bytes)}。\n文字、待办、整理、夜间数据都不动。` + starBit +
      (plan.kept !== '' ? `\n另有 ${plan.kept}，按规则保留。` : '');
    AlertDialog.show({
      title: '改保留时长',
      message: body,
      autoCancel: true,
      primaryButton: {
        value: '取消',
        action: () => {
        },
      },
      secondaryButton: {
        value: plan.days.length === 0 ? '就这样' : '改并清理',
        fontColor: plan.days.length === 0 ? AppColors.primary : AppColors.danger,
        action: () => {
          Retention.setDays(ctx, days);
          if (plan.days.length > 0) {
            const note: string = Retention.sweepNow(ctx, Date.now());
            this.retainMsg = `已改为保留 ${days} 天，清掉 ${plan.segs} 段、约 ${Retention.human(plan.bytes)}`;
            log('retain_apply', note);
          } else {
            this.retainMsg = `已改为保留 ${days} 天，这次没有到期的东西`;
          }
          this.refreshRetain();
          this.refreshUsage();
        },
      },
    });
  }

  private retainNow(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const plan: TrimPlan = Retention.plan(ctx, this.retainDays, Date.now(), this.retainKeepStar);
    if (plan.days.length === 0) {
      this.retainMsg = plan.starSegs > 0 ?
        `按保留 ${this.retainDays} 天算，到期的只剩重点原声，一段没删` :
        `按保留 ${this.retainDays} 天算，现在没有到期的原声`;
      return;
    }
    AlertDialog.show({
      title: '现在清理一次',
      message: `会删掉 ${plan.days.length} 天里的 ${plan.segs} 段原声，释放约 ${Retention.human(plan.bytes)}。` +
        (plan.starSegs > 0 ? `\n已标重点的 ${plan.starSegs} 段、约 ${Retention.human(plan.starBytes)} 会留着。` : '') +
        `\n文字、待办、整理、夜间数据都不动。`,
      autoCancel: true,
      primaryButton: {
        value: '取消',
        action: () => {
        },
      },
      secondaryButton: {
        value: '清理',
        fontColor: AppColors.danger,
        action: () => {
          const note: string = Retention.sweepNow(ctx, Date.now());
          this.retainMsg = `已清理 ${plan.segs} 段，释放约 ${Retention.human(plan.bytes)}`;
          this.refreshRetain();
          this.refreshUsage();
          log('retain_now', note);
        },
      },
    });
  }

  /**
   * #263：占用统计改为“缓存秒开 + 后台分片刷新”。
   * 以前 aboutToAppear 同步 Storage.scan + Storage.total（全树走 3 遍、10,300 次 stat）把 UI 线程按住 2.1~2.8 秒。
   */
  private refreshUsage(): void {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.rows.length === 0) {
      const cached: UsageRow[] = Storage.cached();
      if (cached.length > 0) {
        this.rows = cached;
        this.totalText = Storage.human(Storage.cachedTotal());
      }
    }
    if (this.rows.length === 0) {
      this.scanning = true;
    }
    this.usageSeq++;
    const seq: number = this.usageSeq;
    Storage.scanAsync(ctx).then((u: StorageUsage) => {
      if (seq !== this.usageSeq) {
        return;
      }
      this.rows = u.rows;
      this.totalText = Storage.human(u.total);
      this.scanning = false;
    }).catch((e: Error) => {
      if (seq === this.usageSeq) {
        this.scanning = false;
      }
      log('storage_scan_error', `${e}`);
    });
  }

  private refreshLocal(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const local: BackupEntry[] = BackupHistory.listLocal(ctx);
    const idx: BackupEntry[] = BackupHistory.readIndex(ctx);
    const merged: BackupEntry[] = [];
    for (let i = 0; i < local.length; i++) {
      merged.push(local[i]);
    }
    for (let i = 0; i < idx.length; i++) {
      let hit: boolean = false;
      for (let j = 0; j < local.length; j++) {
        if (local[j].name === idx[i].name) {
          hit = true;
        }
      }
      if (!hit) {
        merged.push(idx[i]);
      }
    }
    merged.sort((a: BackupEntry, b: BackupEntry) => b.at - a.at);
    this.entries = merged;
  }

  private async pullRemote(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    if (!Nutstore.load(ctx)) {
      this.remoteReady = false;
      return;
    }
    const n: number = await BackupHistory.pullIndex(ctx);
    this.remoteReady = n > 0;
    this.refreshLocal();
    log('data_pull_index', n);
  }

  private async runBackup(): Promise<void> {
    if (this.busy) {
      return;
    }
    this.busy = true;
    this.msg = '正在打包并上传…';
    const ctx = getContext() as common.UIAbilityContext;
    // #263：先让“正在打包并上传…”这一帧画出来，再进重活；收集/哈希内部按 8ms 时间片让出 UI 线程
    await coopTick();
    const r: BackupResult = await Backup.run(ctx);
    this.busy = false;
    if (!r.ok) {
      // bytes=0 表示还没走到打包/上传就在本地阶段失败了（如空文件哈希），别谎报“已备份到本地”。
      this.msg = r.bytes <= 0 ? `备份失败：${r.err}`
        : `已备份到本地 ${BackupHistory.human(r.bytes)}，上传失败：${r.err}`;
    } else if (r.unchanged) {
      this.msg = '数据跟上次备份一样，没有变化，不用再备份';
    } else if (r.incremental) {
      // 说清"这次是增量"：否则用户看到包变小会以为漏传了
      this.msg = `已增量备份 ${BackupHistory.human(r.bytes)}（比全量省 ${BackupHistory.human(r.saved)}）`;
    } else {
      this.msg = `已全量备份 ${BackupHistory.human(r.bytes)} · 已上传坚果云`;
    }
    this.refreshLocal();
    this.refreshUsage();
    log('data_backup', `${r.ok}:${r.bytes}`);
  }

  private async openEntry(e: BackupEntry): Promise<void> {
    if (this.busy) {
      return;
    }
    if (this.openName === e.name) {
      this.openName = '';
      this.inspectSecrets = false;
      this.inspectEncrypted = false;
      return;
    }
    this.pickedPath = '';
    this.pickedLabel = '';
    this.needRestorePass = false;
    this.inspectEncrypted = false;
    this.pendingPath = '';
    this.pendingName = '';
    this.busy = true;
    this.msg = e.local ? '正在解包预览…' : '正在从坚果云下载…';
    const ctx = getContext() as common.UIAbilityContext;
    const path: string = await BackupHistory.fetch(ctx, e.name);
    if (path === '') {
      this.busy = false;
      this.msg = '取包失败：本地没有，坚果云也下载不到';
      return;
    }
    const ir: InspectResult = await BackupHistory.inspect(ctx, path);
    this.busy = false;
    this.openName = e.name;
    if (!ir.ok) {
      this.inspectText = `预览失败：${ir.err}`;
      this.msg = '';
      return;
    }
    this.inspectSecrets = ir.hasSecrets === true;
    this.inspectEncrypted = ir.encrypted === true;
    this.inspectText = `备份时间 ${BackupHistory.stamp(ir.createdAt)} · ${ir.files} 个文件 · 解包后 ` +
      `${BackupHistory.human(ir.bytes)}\n${ir.lines.join('\n')}${ir.files > 6 ? '\n…' : ''}`;
    this.msg = '';
    this.refreshLocal();
  }

  private confirmRestore(e: BackupEntry): void {
    if (this.busy || this.restoreBusy) {
      return;
    }
    const inc: boolean = e.name.indexOf('resound-inc-') >= 0;
    // 增量包单独说清：它自己不全，得先在本地或云端找到对应的全量基准，否则恢复会直接报错。
    const head: string = inc
      ? `这份是增量备份（${BackupHistory.stamp(e.at)}），恢复时要先找到它对应的完整备份，找不到就不做任何改动。\n`
      : '';
    if (this.openName !== e.name) {
      this.inspectSecrets = false;
      this.inspectEncrypted = false;
    }
    this.restoreFromPicked = false;
    this.pendingPath = '';
    this.pendingName = e.name;
    this.restoreTitle = `恢复到 ${BackupHistory.stamp(e.at)}`;
    this.restoreBody = `${head}${this.restoreWarn()}`;
    this.restorePass = '';
    this.restorePassErr = '';
    this.restoreConfirm = false;
    this.saveAsBackupPass = false;
    this.needRestorePass = this.inspectEncrypted || e.name.endsWith('.zip.enc');
    this.restoreOpen = true;
  }

  /** 关闭恢复弹层（正在恢复时不允许关，避免中途把等待状态清掉）。 */
  private closeRestoreSheet(): void {
    if (this.restoreBusy) {
      return;
    }
    this.restoreOpen = false;
    this.restoreConfirm = false;
    this.needRestorePass = false;
    this.pendingPath = '';
    this.pendingName = '';
    this.restorePass = '';
    this.restorePassErr = '';
    this.saveAsBackupPass = false;
  }

  /** 弹层主按钮：对齐原版 RestoreSheet，点两次（“用这份恢复” → “确定恢复？再点一次”）。 */
  private tapRestoreSheet(): void {
    if (this.restoreBusy || this.busy) {
      return;
    }
    if (!this.restoreConfirm) {
      this.restoreConfirm = true;
      this.restorePassErr = '';
      return;
    }
    this.restoreConfirm = false;
    this.runRestoreFromSheet();
  }

  /**
   * 恢复说明（对齐原版口径，按本机实际如实写）：
   * 原版说“设置、密钥和账号也一起还原”——本机私有密钥按用户定的规矩永不进任何备份，这里不夸口。
   */
  private restoreWarn(): string {
    const secretNote: string = this.inspectSecrets
      ? '\n默认保留本机已填的邮箱/模型 Key；勾选“覆盖本机凭据”才会用包内值。' : '';
    return '用备份替换手机上的全部记录、设置与账号（备份里没有的保留手机上现在的；本机私有密钥不在备份里，仍保留）。' +
      '替换前会先在本机留一份快照，恢复后 App 会自动重启。\n音频原件与备份包不受影响。' + secretNote;
  }

  /** 从本机文件选择器挑中的包：打开同一个恢复弹层（对齐原版“用所选文件恢复”）。 */
  private confirmRestorePicked(): void {
    if (this.pickedPath === '') {
      return;
    }
    this.beginRestorePicked();
  }

  private beginRestorePicked(): void {
    if (this.pickedPath === '' || this.busy || this.restoreBusy) {
      return;
    }
    this.restoreFromPicked = true;
    this.pendingPath = this.pickedPath;
    this.pendingName = this.pickedLabel;
    this.restoreTitle = '用所选文件恢复';
    this.restoreBody = this.restoreWarn();
    this.restorePass = '';
    this.restorePassErr = '';
    this.restoreConfirm = false;
    this.saveAsBackupPass = false;
    this.needRestorePass = this.inspectEncrypted || BackupCrypto.isEncrypted(this.pickedPath);
    this.restoreOpen = true;
  }

  /** 弹层第二次点击后真正恢复：取包 → 口令校验 → 暂存/重启；错误就在口令框下方显示。 */
  private async runRestoreFromSheet(): Promise<void> {
    if (this.restoreBusy || this.busy) {
      return;
    }
    this.restoreBusy = true;
    this.busy = true;
    this.stagedReady = false;
    this.restorePassErr = '';
    const ctx = getContext() as common.UIAbilityContext;
    const supplied: string = this.restorePass.trim();
    await coopTick();
    const path: string = this.restoreFromPicked ? this.pickedPath : await BackupHistory.fetch(ctx, this.pendingName);
    if (path === '') {
      this.restoreBusy = false;
      this.busy = false;
      this.restorePassErr = '取包失败，未做任何改动';
      return;
    }
    this.pendingPath = path;
    if (!this.needRestorePass && BackupCrypto.isEncrypted(path)) {
      this.needRestorePass = true;
      this.restoreBusy = false;
      this.busy = false;
      this.restorePassErr = '这份备份加了密，请在上面输入口令后再恢复';
      return;
    }
    if (this.saveAsBackupPass && supplied !== '') {
      Settings.saveBackupPassphrase(ctx, supplied);
    }
    const r: RestoreResult = await BackupHistory.restore(ctx, path, supplied, this.replaceSecrets);
    this.restoreBusy = false;
    this.busy = false;
    if (!r.ok) {
      // 缺口令 / 口令不对（对齐原版 PASSPHRASE_ERRORS）：留在弹层口令框重输，不清掉等待恢复的包
      if (r.err.indexOf('口令') >= 0) {
        this.pendingPath = path;
        this.needRestorePass = true;
        this.restorePassErr = r.err.indexOf('这份备份加了密') >= 0
          ? '这份备份加了密，请在上面输入口令后再恢复' : r.err;
      } else {
        this.restorePassErr = `恢复中止：${r.err}（数据未被改动）`;
      }
      this.refreshUsage();
      this.refreshLocal();
      log('data_restore', `0:${r.err}:secret=${this.replaceSecrets ? 1 : 0}:pass=${supplied === '' ? 0 : 1}`);
      return;
    }
    this.restoreOpen = false;
    this.restoreConfirm = false;
    this.needRestorePass = false;
    this.pendingPath = '';
    this.pendingName = '';
    this.restorePass = '';
    this.restorePassErr = '';
    this.saveAsBackupPass = false;
    if (r.needRestart) {
      const secretNote: string = this.replaceSecrets ? '；将用包内凭据覆盖本机已填凭据' : '；本机已填的邮箱/模型 Key 保留';
      const origNote: string = r.summary !== undefined && r.summary !== '' ? `\n原版备份已转换：${r.summary}` : '';
      this.msg = `校验通过 ${r.verified} 个文件，恢复前快照已生成；10 秒后自动重启完成恢复` +
        `（也可自己点「立即重启」）${secretNote}。快照：${r.autoBackup}${origNote}`;
      this.restartDetail = `校验通过 ${r.verified} 个文件，恢复前快照已生成${secretNote}。` +
        `${origNote}${r.autoBackup !== '' ? `\n快照：${r.autoBackup}` : ''}`;
      this.stagedReady = true;
      this.restartFail = '';
      this.restartPromptOpen = true;
      this.restarting = false;
      this.startRestartCountdown();
    } else {
      this.msg = `已恢复 ${r.restored} 个文件（校验 ${r.verified} 个全通过）；恢复前已自动备份当前数据`;
    }
    this.refreshUsage();
    this.refreshLocal();
    this.refreshRestoreStatus();
    log('data_restore', `${r.ok}:${r.needRestart ? 'staged' : r.restored}:secret=${this.replaceSecrets ? 1 : 0}:pass=${supplied === '' ? 0 : 1}`);
  }

  /** 立即重启：暂存已在启动早期提交，重复进入幂等。 */
  private doRestart(): void {
    this.stopRestartCountdown();
    const ctx = getContext() as common.UIAbilityContext;
    this.restarting = true;
    this.restartFail = '';
    const ok: boolean = AppRestart.restart(ctx);
    if (!ok) {
      this.restarting = false;
      this.restartFail = '自动拉起失败，请彻底关闭后手动重新打开涛声；下次冷启动一样会完成恢复。';
      this.msg = this.restartFail;
    }
  }

  @Builder
  restartOverlay() {
    Column() {
      Column({ space: 12 }) {
        Text(this.restarting ? '正在重启…' : '恢复完成').fontSize(19).fontWeight(FontWeight.Bold)
          .fontColor(AppColors.text).width('100%')
        Text('备份已校验并暂存，重启涛声后新数据生效。').fontSize(13).fontColor(AppColors.sub)
          .width('100%').lineHeight(19)
        if (this.restartCountdown > 0 && !this.restarting) {
          Text(`将在 ${this.restartCountdown} 秒后自动重启`).fontSize(16).fontWeight(FontWeight.Medium)
            .fontColor(AppColors.primary).width('100%')
        }
        if (this.restartDetail !== '') {
          Text(this.restartDetail).fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(17)
        }
        if (this.restartFail !== '') {
          Text(this.restartFail).fontSize(12).fontColor(AppColors.danger).width('100%').lineHeight(18)
        }
        Row({ space: 10 }) {
          Button(this.restarting ? '重启中…' : '立即重启')
            .height(42).layoutWeight(1).fontSize(14)
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(21)
            .enabled(!this.restarting)
            .onClick(() => {
              this.doRestart();
            })
          if (!this.restarting) {
            Button('稍后自己重启')
              .height(42).layoutWeight(1).fontSize(14)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(21)
              .onClick(() => {
                this.deferRestart();
              })
          }
        }.width('100%').margin({ top: 4 })
      }
      .width('86%')
      .alignItems(HorizontalAlign.Start)
      .padding({ left: 22, right: 22, top: 22, bottom: 20 })
      .backgroundColor(AppColors.card)
      .borderRadius(20)
      .border({ width: 1, color: AppColors.line })
      .shadow({ radius: 24, color: '#55000000', offsetY: 8 })
    }
    .width('100%').height('100%')
    .justifyContent(FlexAlign.Center)
    .backgroundColor('#99000000')
  }

  /**
   * 对齐原版「导出一份」：系统保存选择器（CreateDocument("application/zip")，默认名
   * resound-YYYY-MM-DD.zip）→ 现打一份完整包（同备份口径，有口令就加密）写进所选位置 → 提示“已导出”。
   * 不再走分享面板：分享面板没有固定保存位置、文件名也是旧包名（resound-full-…-uuid.zip.enc）。
   */
  private async exportBackup(): Promise<void> {
    if (this.busy) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const d: Date = new Date();
    const name: string = `resound-${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}.zip`;
    let uri: string = '';
    try {
      const opts: picker.DocumentSaveOptions = new picker.DocumentSaveOptions();
      opts.newFileNames = [name];
      const p: picker.DocumentViewPicker = new picker.DocumentViewPicker(ctx);
      const uris: string[] = await p.save(opts);
      if (uris.length === 0 || uris[0] === undefined || uris[0] === '') {
        this.msg = '已取消导出';
        return;
      }
      uri = uris[0];
    } catch (e) {
      this.msg = `打开保存位置失败：${e}`;
      log('data_export_picker_error', `${e}`);
      return;
    }
    this.busy = true;
    this.msg = '正在导出…';
    await coopTick();
    const r: ExportOutcome = await Backup.exportPackage(ctx, uri);
    this.busy = false;
    this.msg = r.ok ? `已导出「${name}」${r.encrypted ? '（已加密）' : ''}` : `导出失败：${r.err}`;
    log('data_backup_export', `${r.ok}:${r.bytes}:${r.encrypted ? 1 : 0}`);
  }

  /** 从本机文件选择器挑一个备份 zip（含 .zip.enc），走同一 inspect→恢复链路。 */
  private async pickLocalBackup(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    try {
      const opts: picker.DocumentSelectOptions = new picker.DocumentSelectOptions();
      opts.maxSelectNumber = 1;
      opts.fileSuffixFilters = ['.zip', '.zip.enc'];
      const p: picker.DocumentViewPicker = new picker.DocumentViewPicker();
      const uris: string[] = await p.select(opts);
      if (!uris[0]) {
        return;
      }
      const dst: string = await BackupHistory.copyPickedToLocal(ctx, uris[0]);
      const ir: InspectResult = await BackupHistory.inspect(ctx, dst);
      if (!ir.ok) {
        this.msg = `选包失败：${ir.err}`;
        return;
      }
      this.pickedPath = dst;
      this.pickedLabel = '本机文件';
      this.openName = '(本机文件)';
      this.needRestorePass = false;
      this.restorePassErr = '';
      this.inspectSecrets = ir.hasSecrets === true;
      this.inspectEncrypted = ir.encrypted === true;
      this.inspectText = `本机文件 · 备份时间 ${BackupHistory.stamp(ir.createdAt)} · ${ir.files} 个文件 · 解包后 ` +
        `${BackupHistory.human(ir.bytes)}\n${ir.lines.join('\n')}`;
      this.msg = '已选中本机备份包，可点「恢复本机文件」。';
    } catch (e) {
      this.msg = `选择文件失败：${e}`;
    }
  }

  private purge(row: UsageRow): void {
    AlertDialog.show({
      title: `清理${row.label}`,
      message: `${row.hint}。\n本次将释放 ${Storage.human(row.bytes)}，不可撤销。`,
      autoCancel: true,
      primaryButton: {
        value: '取消',
        action: () => {
        },
      },
      secondaryButton: {
        value: '清理',
        fontColor: AppColors.danger,
        action: () => {
          const ctx = getContext() as common.UIAbilityContext;
          const freed: number = Storage.purge(ctx, row.key, row.bytes);
          this.msg = `已清理 ${row.label}，释放 ${Storage.human(freed)}`;
          this.refreshUsage();
          log('data_purge', `${row.key}:${freed}`);
        },
      },
    });
  }

  @Builder
  usageCard() {
    SectionCard({ title: '存储占用', hint: this.totalText === '' ? '正在统计…' : `合计 ${this.totalText}` }) {
      if (this.rows.length === 0) {
        Text(this.scanning ? '正在后台统计占用…' : '暂时读不到存储占用')
          .fontSize(11).fontColor(AppColors.faint).width('100%').padding({ top: 6, bottom: 6 })
      }
      ForEach(this.rows, (r: UsageRow) => {
        Row({ space: 8 }) {
          Column({ space: 2 }) {
            Text(r.label).fontSize(13).fontColor(AppColors.text)
            Text(r.hint).fontSize(9).fontColor(AppColors.faint).maxLines(2)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          Text(Storage.human(r.bytes)).fontSize(12).fontColor(AppColors.sub)
          if (r.purgeable && r.bytes > 0) {
            Button('清理').height(26).fontSize(10).padding({ left: 10, right: 10 })
              .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(13)
              .onClick(() => {
                this.purge(r);
              })
          }
        }.width('100%').padding({ top: 4, bottom: 4 })
        Divider().color(AppColors.line)
      }, (r: UsageRow) => `${r.key}|${r.bytes}`)
      Text('这里只有音频段、导出副本、试听临时文件可以清；转写、整理、夜间数据、备份没有清理入口——' +
        '要把原话连录音一起彻底删掉，用「设置 → 隐私 · 这段别记」或整理页事件卡上的「删」。')
        .fontSize(9).fontColor(AppColors.faint).width('100%')
    }
  }

  @Builder
  retainCard() {
    SectionCard({ title: '自动清理原声', hint: this.retainDays > 0 ? `保留 ${this.retainDays} 天` : '已关闭' }) {
      Text('只删能再听的音频段；文字、待办、整理、夜间数据一个字都不动。' +
        '还没转写完的那天、以及今天正在录的，一律不删。')
        .fontSize(9).fontColor(AppColors.faint).width('100%').lineHeight(15)
      Row({ space: 6 }) {
        ForEach(RETAIN_OPTIONS, (d: number) => {
          Text(d <= 0 ? '关' : `${d} 天`)
            .fontSize(11)
            .fontColor(this.retainDays === d ? Color.White : AppColors.sub)
            .backgroundColor(this.retainDays === d ? AppColors.primary : AppColors.cardSoft)
            .padding({ left: 12, right: 12, top: 5, bottom: 5 })
            .borderRadius(12)
            .onClick(() => {
              this.pickRetain(d);
            })
        }, (d: number) => `retain_${d}`)
      }.width('100%')
      if (this.retainDays > 0) {
        Row({ space: 8 }) {
          Column({ space: 2 }) {
            Text('标了重点的原声一直留着').fontSize(12).fontColor(AppColors.text)
            Text(this.starTotal > 0 ?
              `已标 ${this.starTotal} 处重点；在「记忆与待办 · 整理」里点 ☆ 就能标` :
              `还没有标过重点；在「记忆与待办 · 整理」里点 ☆ 就能标`)
              .fontSize(9).fontColor(AppColors.faint).lineHeight(14)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          // 自绘开关：视觉完全由 retainKeepStar 决定。用系统 Toggle 时，
          // 用户拨动后若在确认框里选“还是留着”，state 值没变 → 开关不会跟着回弹，
          // 会出现“看着是关的、实际还在保护”的假象（真机复现）。
          Row() {
            Row()
              .width(22).height(22).borderRadius(11)
              .backgroundColor(Color.White)
          }
          .width(46).height(28).borderRadius(14)
          .backgroundColor(this.retainKeepStar ? AppColors.primary : '#CFCFCF')
          .padding(3)
          .justifyContent(this.retainKeepStar ? FlexAlign.End : FlexAlign.Start)
          .onClick(() => {
            this.toggleKeepStar(!this.retainKeepStar);
          })
        }.width('100%').alignItems(VerticalAlign.Center)
      }
      if (this.retainDays > 0) {
        Row({ space: 8 }) {
          Text(this.retainText === '' ? '还没跑过清理' :
            `上次 ${Retention.whenOf(this.retainAt)}：${this.retainText}`)
            .fontSize(9).fontColor(AppColors.faint).layoutWeight(1).maxLines(2)
          Button('现在清理')
            .height(26).fontSize(10).padding({ left: 10, right: 10 })
            .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(13)
            .onClick(() => {
              this.retainNow();
            })
        }.width('100%')
      }
      if (this.retainMsg !== '') {
        Text(this.retainMsg).fontSize(10).fontColor(AppColors.primary).width('100%').lineHeight(15)
      }
      Text('每天由后台到点自动执行一次，不依赖打开这个页面；会话整段录音不在这一档，' +
        '仍用上面「会话整段录音」的清理按钮手动处理。')
        .fontSize(9).fontColor(AppColors.faint).width('100%').lineHeight(15)
    }
  }

  @Builder
  backupCard() {
    SectionCard({ title: '备份历史', hint: this.remoteReady ? '本地 + 坚果云' : '仅本地（坚果云未配置或索引为空）' }) {
      Row({ space: 8 }) {
        Button(this.busy ? '处理中…' : '立即备份').height(32).fontSize(12)
          .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(16)
          .enabled(!this.busy)
          .onClick(() => {
            this.runBackup();
          })
        Button('刷新索引').height(32).fontSize(12)
          .backgroundColor(AppColors.blueSoft).fontColor(AppColors.blue).borderRadius(16)
          .enabled(!this.busy)
          .onClick(() => {
            this.pullRemote();
            this.msg = '已刷新备份索引';
          })
      }.width('100%')
      Row({ space: 8 }) {
        Button('导出一份').height(32).fontSize(12)
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(16)
          .enabled(!this.busy)
          .onClick(() => {
            this.exportBackup();
          })
        Button('从本机文件恢复').height(32).fontSize(12)
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(16)
          .enabled(!this.busy)
          .onClick(() => {
            this.pickLocalBackup();
          })
      }.width('100%').margin({ top: 8 })
      if (this.msg !== '') {
        Text(this.msg).fontSize(11).fontColor(AppColors.primary).width('100%').lineHeight(16).margin({ top: 2 })
      }
      Row({ space: 8 }) {
        TextInput({ placeholder: '备份口令（留空则明文备份）', text: this.backupPass })
          .type(InputType.Password).height(36).layoutWeight(1).fontSize(12)
          .fontColor(AppColors.text).placeholderColor(AppColors.faint)
          .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(10)
          .onChange((v: string) => {
            this.backupPass = v;
            Settings.saveBackupPassphrase(getContext() as common.UIAbilityContext, v);
          })
        Text(this.backupPass === '' ? '不加密' : '加密备份')
          .fontSize(10).fontColor(AppColors.faint)
      }.width('100%').margin({ top: 6 })
      Text('留空时备份不包含邮箱授权码与自定义模型 Key；设置与记录仍会备份。')
        .fontSize(9).fontColor(AppColors.faint).width('100%').lineHeight(15)
      if (this.restoreStatusText !== '') {
        Text(this.restoreStatusText).fontSize(10).fontColor(AppColors.sub).width('100%').lineHeight(15)
      }
      if (this.stagedReady) {
        Row({ space: 8 }) {
          Text(this.stagedReady && this.restartCountdown > 0
            ? `已暂存，${this.restartCountdown} 秒后自动重启完成恢复；等不及可点右侧按钮。`
            : '恢复已暂存，重启涛声后生效；方便时点右侧按钮。').layoutWeight(1).fontSize(10).fontColor(AppColors.sub)
          Button(this.restarting ? '重启中…' : '立即重启')
            .height(32).fontSize(12).padding({ left: 12, right: 12 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(16)
            .enabled(!this.restarting)
            .onClick(() => {
              this.doRestart();
            })
        }.width('100%').margin({ top: 6 })
      }
      if (this.pickedPath !== '') {
        Row({ space: 8 }) {
          Text('已选中本机备份包').layoutWeight(1).fontSize(10).fontColor(AppColors.sub)
          Button('恢复本机文件')
            .height(32).fontSize(12).padding({ left: 12, right: 12 })
            .backgroundColor(AppColors.amberSoft).fontColor(AppColors.amber).borderRadius(16)
            .enabled(!this.busy)
            .onClick(() => {
              this.confirmRestorePicked();
            })
        }.width('100%').margin({ top: 6 })
      }
      if (this.entries.length === 0) {
        Text('还没有备份包。点「立即备份」生成第一份。').fontSize(11).fontColor(AppColors.faint).width('100%')
      }
      ForEach(this.visibleEntries(), (e: BackupEntry) => {
        Column({ space: 6 }) {
          Row({ space: 6 }) {
            Column({ space: 2 }) {
              Text(BackupHistory.stamp(e.at)).fontSize(13).fontColor(AppColors.text)
              Text(`${BackupHistory.human(e.bytes)} · ${e.local ? '已在本机' : '在坚果云'}` +
                `${e.name.indexOf('resound-inc-') >= 0 ? ' · 增量' : ''}` +
                `${e.name.endsWith('.zip.enc') ? ' · 加密' : ''}`)
                .fontSize(9).fontColor(AppColors.faint)
            }.alignItems(HorizontalAlign.Start).layoutWeight(1)
            Button(this.openName === e.name ? '收起' : '预览').height(26).fontSize(10)
              .padding({ left: 10, right: 10 })
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(13)
              .onClick(() => {
                this.openEntry(e);
              })
            Button('恢复').height(26).fontSize(10).padding({ left: 10, right: 10 })
              .backgroundColor(AppColors.amberSoft).fontColor(AppColors.amber).borderRadius(13)
              .enabled(!this.busy)
              .onClick(() => {
                this.confirmRestore(e);
              })
          }.width('100%')
          if (this.openName === e.name) {
            Text(this.inspectText).fontSize(10).fontColor(AppColors.sub).width('100%').lineHeight(15)
          }
        }.width('100%').padding({ top: 6, bottom: 6 })
        Divider().color(AppColors.line)
      }, (e: BackupEntry) => `${e.name}|${e.local}`)
      if (!this.showAllBackups && this.entries.length > DataPage.PAGE) {
        Button(`查看更早的 ${this.entries.length - DataPage.PAGE} 份`)
          .height(30).fontSize(11).width('100%')
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(15)
          .onClick(() => {
            this.showAllBackups = true;
          })
      }
    }
  }

  @Builder
  restoreSheet() {
    Column() {
      Column({ space: 10 }) {
        Row() {
          Row().width(36).height(5).borderRadius(2.5).backgroundColor(AppColors.line)
        }.width('100%').justifyContent(FlexAlign.Center)
        Text(this.restoreTitle).fontSize(18).fontWeight(FontWeight.Bold).fontColor(AppColors.text).width('100%')
        Text(this.restoreBody).fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(19)
        if (this.needRestorePass) {
          TextInput({ placeholder: '备份口令（本机记得的话可以不填）', text: this.restorePass })
            .type(InputType.Password).height(42).fontSize(13).width('100%')
            .fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
            .enabled(!this.restoreBusy)
            .onChange((v: string) => {
              this.restorePass = v;
              if (this.restorePassErr !== '') {
                this.restorePassErr = '';
              }
            })
        }
        if (this.restorePassErr !== '') {
          Text(this.restorePassErr).fontSize(12).fontColor(AppColors.danger).width('100%').lineHeight(18)
        }
        if (this.needRestorePass) {
          Row({ space: 8 }) {
            Row() {
              Row().width(22).height(22).borderRadius(11).backgroundColor(Color.White)
            }
            .width(46).height(28).borderRadius(14)
            .backgroundColor(this.saveAsBackupPass ? AppColors.primary : '#CFCFCF')
            .padding(3)
            .justifyContent(this.saveAsBackupPass ? FlexAlign.End : FlexAlign.Start)
            .onClick(() => {
              this.saveAsBackupPass = !this.saveAsBackupPass;
            })
            Text('同时设为今后备份口令').fontSize(11).fontColor(AppColors.sub)
          }.width('100%')
        }
        if (this.inspectSecrets) {
          Row({ space: 8 }) {
            Column({ space: 2 }) {
              Text('用备份里的邮箱/模型 Key 覆盖本机').fontSize(12).fontColor(AppColors.text)
              Text('默认关闭：本机已填的凭据保留，只补空字段；开启后整文件用包内值替换。')
                .fontSize(10).fontColor(AppColors.faint).lineHeight(15)
            }.alignItems(HorizontalAlign.Start).layoutWeight(1)
            Row() {
              Row().width(22).height(22).borderRadius(11).backgroundColor(Color.White)
            }
            .width(46).height(28).borderRadius(14)
            .backgroundColor(this.replaceSecrets ? AppColors.primary : '#CFCFCF')
            .padding(3)
            .justifyContent(this.replaceSecrets ? FlexAlign.End : FlexAlign.Start)
            .onClick(() => {
              this.replaceSecrets = !this.replaceSecrets;
            })
          }.width('100%').alignItems(VerticalAlign.Center)
        }
        Button(this.restoreBusy ? '正在恢复…' : (this.restoreConfirm ? '确定恢复？再点一次' : '用这份恢复'))
          .height(44).fontSize(14).width('100%').margin({ top: 4 })
          .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(14)
          .enabled(!this.restoreBusy && !this.busy)
          .onClick(() => {
            this.tapRestoreSheet();
          })
        if (this.restoreConfirm) {
          Text('点「确定恢复」后，会用这份备份替换手机上的记录；替换前会先在本机留一份快照，恢复后 App 会自动重启。')
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        }
        Button(this.restoreBusy ? '正在恢复…' : '取消')
          .height(40).fontSize(13).width('100%')
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(14)
          .enabled(!this.restoreBusy && !this.busy)
          .onClick(() => {
            this.closeRestoreSheet();
          })
        if (this.needRestorePass) {
          Text('不勾选时，恢复口令只用于本次恢复，不会写成今后的备份口令。')
            .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
        }
      }
      .width('100%')
      .alignItems(HorizontalAlign.Start)
      .padding({ left: 20, right: 20, top: 8, bottom: 26 })
      .backgroundColor(AppColors.card)
      .borderRadius({ topLeft: 22, topRight: 22 })
      .border({ width: { top: 1 }, color: AppColors.line })
    }
    .width('100%').height('100%')
    .backgroundColor('#66000000')
    .justifyContent(FlexAlign.End)
  }

  /** 系统返回键优先关闭恢复弹层，不直接退出页面；恢复完成提示按「稍后自己重启」收起。 */
  onBackPress(): boolean {
    if (this.restartPromptOpen) {
      if (!this.restarting) {
        this.deferRestart();
      }
      return true;
    }
    if (this.restoreOpen) {
      this.closeRestoreSheet();
      return true;
    }
    return false;
  }

  build() {
    Stack({ alignContent: Alignment.Bottom }) {
      Column({ space: AppMetrics.gap }) {
        AppHeader({
          title: '数据与存储',
          subtitle: '看占用 · 清可再生数据 · 按日恢复备份',
          onBack: () => {
            Nav.backOrHome();
          },
        })
        Scroll() {
          Column({ space: AppMetrics.gap }) {
            this.usageCard()
            this.retainCard()
            this.backupCard()
          }.width('100%')
        }.layoutWeight(1).width('100%').scrollBar(BarState.Off)
      }
      .width('100%').height('100%')
      .padding(AppMetrics.pagePadding)
      .backgroundColor(AppColors.bg)
      .alignItems(HorizontalAlign.Start)
      if (this.restoreOpen) {
        this.restoreSheet()
      }
      if (this.restartPromptOpen && this.stagedReady) {
        this.restartOverlay()
      }
    }
    .width('100%').height('100%')
    .backgroundColor(AppColors.bg)
  }
}
