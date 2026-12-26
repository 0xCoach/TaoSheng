/**
 * 声纹设置页（对齐原版「设置 - 人物声纹」）。
 *
 * 人物：「我」固定首位，其余可添加多人；每人有学习进度（≥3 段且 ≥30 秒才自动认人）。
 * 支持：添加人物、录入 15 秒样本、改名、删除人物、清空我的声纹、按今天 / 7 天 / 30 天重新认一遍。
 * 样本：files/voiceprint/speakers.json（每人多条 192 维向量）。
 */
import { BusinessError } from '@kit.BasicServicesKit';
import { common, Permissions } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { promptAction } from '@kit.ArkUI';
import { MessageEvents, worker } from '@kit.ArkTS';
import { allAllowed, requestPermissions } from './Permission';
import { Recorder, PcmSink } from '../core/Recorder';
import { Voiceprint, PersonView, PersonOpResult } from '../core/Voiceprint';
import { Diarize } from '../core/Diarize';
import { Runtime } from '../core/Runtime';
import { AppColors, AppHeader, AppMetrics, SectionCard, StatusPill, EmptyState } from '../common/AppUi';
import { Nav } from '../common/Nav';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 录入时长（秒），对齐原版 RECORD_SECONDS=15。 */
const RECORD_SECONDS: number = 15;
/** 自动认人门槛：≥3 段且 ≥30 秒（与内核 isReady 一致）。 */
const MIN_SAMPLES: number = 3;
const MIN_SECONDS: number = 30;

/** 「我」朗读录入用的三段短文：日常口语，带数字、人名、问句和不同语气（对齐原版 READ_PASSAGES）。 */
const READ_PASSAGES: string[] = [
  '今天上午九点出门，先去公司开了个会，中午和同事一起吃了碗牛肉面，下午把上周的报告改完发了出去，忙到快六点才歇下来。',
  '这个方案我觉得还可以再想想。预算大概二十万左右，时间上最好下个月十五号之前定下来。你们看这样行不行？有问题直接跟我说。',
  '晚上回家路上顺便买了点水果，苹果、香蕉，还有一盒草莓。周末打算带家里人去公园走走，好久没出去放松了，真开心！',
];

/** 头像配色板：「我」用暖橙，其余按 id 循环。 */
const AVATAR_COLORS: ResourceColor[] = [AppColors.amber, AppColors.primary, AppColors.blue, AppColors.violet, AppColors.success];

class VpSink implements PcmSink {
  private host: VoiceprintPage;

  constructor(host: VoiceprintPage) {
    this.host = host;
  }

  onPcm(samples: Float32Array, seq: number): void {
    this.host.push(samples);
  }
}

@Entry
@Component
struct VoiceprintPage {
  @State people: PersonView[] = [];
  @State selectedName: string = '';
  @State status: string = '准备就绪';
  @State busy: boolean = false;
  @State recording: boolean = false;
  @State recName: string = '';
  @State recSec: number = 0;
  @State adding: boolean = false;
  @State newName: string = '';
  @State renaming: boolean = false;
  @State renameName: string = '';
  @State confirmKind: string = '';
  @State rejudgeDays: number = 1;
  @State rejudging: boolean = false;
  @State rejudgeResult: string = '';
  private recorder: Recorder = new Recorder();
  private chunks: Float32Array[] = [];
  private sink: VpSink | undefined = undefined;
  private rjWorker: worker.ThreadWorker | undefined = undefined;

  private avatarColor(p: PersonView): ResourceColor {
    if (p.me) {
      return AVATAR_COLORS[0];
    }
    return AVATAR_COLORS[((p.id % (AVATAR_COLORS.length - 1)) + AVATAR_COLORS.length) % (AVATAR_COLORS.length - 1) + 1];
  }

  private statusText(p: PersonView): string {
    if (p.samples === 0) {
      return '还没有声音';
    }
    if (p.ready) {
      return `已能认出 · ${p.samples} 段 · ${p.seconds} 秒`;
    }
    return `学习中 · ${p.samples} 段，再多录一些声音`;
  }

  private selected(): PersonView | undefined {
    return this.people.find((p: PersonView) => p.name === this.selectedName);
  }

  private refresh(): void {
    Voiceprint.load(getContext() as common.UIAbilityContext);
    this.people = Voiceprint.listPeople();
  }

  /** 重新认一遍：days 取 1 / 7 / 30；人工标过的行内核会原样保留。 */
  private startRejudge(): void {
    if (this.rejudging) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    this.rejudging = true;
    this.rejudgeResult = `正在按当前声纹重认最近 ${this.rejudgeDays} 天的原话…`;
    const w: worker.ThreadWorker = new worker.ThreadWorker('entry/ets/workers/SpeakerWorker.ets', {
      name: 'taosheng-rejudge',
    });
    this.rjWorker = w;
    w.onmessage = (e: MessageEvents) => {
      const m = e.data as Record<string, Object>;
      const type: string = `${m.msgType}`;
      if (type === 'ready') {
        w.postMessage({ msgType: 'rejudge', days: this.rejudgeDays });
        return;
      }
      if (type === 'rejudged') {
        const ok: boolean = m.ok === true;
        this.rejudgeResult = ok
          ? `重认完成：${m.rows} 行，认名 ${m.named} 行，用时 ${Math.round(Number(m.ms) / 1000)}s`
          : `重认失败：${m.err}`;
        this.rejudging = false;
        w.terminate();
        this.rjWorker = undefined;
      }
    };
    w.postMessage({ msgType: 'init', context: ctx });
  }

  aboutToAppear(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Voiceprint.load(ctx);
    this.refresh();
    log('vp_page_ready', Voiceprint.dim);
    if (Runtime.vpFile !== '') {
      this.status = `单文件自测：${Runtime.vpFile}`;
      setTimeout(() => {
        Voiceprint.testFile(Runtime.vpFile);
        this.status = '单文件自测完成，结果见 hilog vp_file';
      }, 600);
    }
    if (Runtime.vpTest) {
      this.status = '自测中：扫描已录音段…';
      setTimeout(() => {
        const day: string = Runtime.vpTestDay !== '' ? Runtime.vpTestDay : Voiceprint.today();
        Voiceprint.selfTest(ctx, day, 60);
        this.status = `自测完成（${day}），结果见 hilog vp_self`;
      }, 800);
    }
    if (Runtime.vpRepair) {
      setTimeout(() => {
        const n: number = Voiceprint.repairDay(ctx, Voiceprint.today());
        this.status = `已修正 ${n} 条误判为老婆的转写`;
      }, 1200);
    }
    if (Runtime.vpRebuildName !== '') {
      setTimeout(() => {
        const day: string = Runtime.vpRebuildDay !== '' ? Runtime.vpRebuildDay : Voiceprint.today();
        const r: string = Voiceprint.rebuildManual(ctx, Runtime.vpRebuildName, day);
        const p: string[] = r.split(':');
        this.status = `重建 ${Runtime.vpRebuildName}：${p[0]} 条模板 / ${p[1]} 秒（${day}）`;
        this.refresh();
      }, 1200);
    }
    if (Runtime.diarTest) {
      this.status = '分段自测中：扫描已录音段…';
      setTimeout(() => {
        Diarize.selfTest(ctx, Voiceprint.today(), 40);
        this.status = '分段自测完成，结果见 hilog diar_self';
      }, 1200);
    }
  }

  push(samples: Float32Array): void {
    if (this.recording) {
      this.chunks.push(samples.slice(0, samples.length));
    }
  }

  private async ensureMic(): Promise<boolean> {
    const permissions: Permissions[] = ['ohos.permission.MICROPHONE'];
    let ok: boolean = await allAllowed(permissions);
    if (!ok) {
      ok = await requestPermissions(permissions);
    }
    return ok;
  }

  private async startEnroll(name: string): Promise<void> {
    if (this.busy || this.recording) {
      return;
    }
    const granted: boolean = await this.ensureMic();
    if (!granted) {
      this.status = '麦克风权限被拒绝';
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    Voiceprint.load(ctx);
    this.busy = true;
    this.recording = true;
    this.chunks = [];
    this.recName = name;
    this.recSec = 0;
    this.status = `${name}：请用平常的音量和语速说话，录 ${RECORD_SECONDS} 秒…`;
    try {
      await this.recorder.init();
      this.sink = new VpSink(this);
      await this.recorder.start(this.sink);
    } catch (e) {
      const err = e as BusinessError;
      this.status = `启动失败：${err.message}`;
      this.busy = false;
      this.recording = false;
      return;
    }
    // 倒计时显示；到点停止并入库。
    const tick: number = setInterval(() => {
      this.recSec++;
      if (this.recSec >= RECORD_SECONDS) {
        clearInterval(tick);
      }
    }, 1000);
    await new Promise<void>((resolve) => {
      setTimeout(() => {
        resolve();
      }, RECORD_SECONDS * 1000);
    });
    clearInterval(tick);
    await this.recorder.release();
    let total: number = 0;
    for (let i = 0; i < this.chunks.length; i++) {
      total += this.chunks[i].length;
    }
    const all: Float32Array = new Float32Array(total);
    let off: number = 0;
    for (let i = 0; i < this.chunks.length; i++) {
      all.set(this.chunks[i], off);
      off += this.chunks[i].length;
    }
    const ok: boolean = Voiceprint.enroll(ctx, name, all);
    this.busy = false;
    this.recording = false;
    this.status = ok
      ? `已录入 ${name}（${(total / 16000).toFixed(1)}s 样本）`
      : '录入失败：有效人声太短，换安静环境再试一次';
    this.refresh();
    log('vp_enroll_result', `${name}:${ok ? 1 : 0}:${total}`);
  }

  private saveNewPerson(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const r: PersonOpResult = Voiceprint.addPerson(ctx, this.newName);
    if (!r.ok) {
      this.status = r.err;
      promptAction.showToast({ message: r.err });
      return;
    }
    this.adding = false;
    this.selectedName = this.newName.trim();
    this.newName = '';
    this.refresh();
    this.status = `已添加「${this.selectedName}」，可在下方录入声音或从原话标注`;
  }

  private saveRename(): void {
    const cur: PersonView | undefined = this.selected();
    if (cur === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const r: PersonOpResult = Voiceprint.renamePerson(ctx, cur.name, this.renameName);
    if (!r.ok) {
      this.status = r.err;
      promptAction.showToast({ message: r.err });
      return;
    }
    this.renaming = false;
    this.selectedName = this.renameName.trim();
    this.renameName = '';
    this.refresh();
    this.status = '已改名，原话上的称呼一并更新';
  }

  private confirmDelete(): void {
    const cur: PersonView | undefined = this.selected();
    if (cur === undefined) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const r: PersonOpResult = Voiceprint.deletePerson(ctx, cur.name);
    if (!r.ok) {
      this.status = r.err;
      promptAction.showToast({ message: r.err });
      return;
    }
    this.confirmKind = '';
    this.selectedName = '';
    this.refresh();
    this.status = `已删除「${cur.name}」，其原话称呼改回未知`;
  }

  private confirmResetMe(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Voiceprint.resetMe(ctx);
    this.confirmKind = '';
    this.refresh();
    this.status = '已清空「我」的声纹样本；原话文字记忆保留';
  }

  onBackPress(): boolean {
    Nav.backOrHome();
    return true;
  }

  build() {
    Column({ space: 12 }) {
      AppHeader({
        title: '人物声纹',
        subtitle: '认得出我和身边人；样本 ≥3 段且累计 30 秒才自动认人',
        back: true,
        onBack: () => {
          Nav.backOrHome();
        }
      })

      SectionCard({ title: `人物 · ${this.people.length}`, hint: '点人物录入或管理' }) {
        Row({ space: 8 }) {
          Text(this.status).fontSize(11).fontColor(AppColors.primary).layoutWeight(1).maxLines(2)
          Button(this.adding ? '收起' : '添加人物')
            .height(32).fontSize(12).padding({ left: 12, right: 12 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(16)
            .onClick(() => {
              this.adding = !this.adding;
              this.renaming = false;
              this.newName = '';
            })
        }.width('100%')

        if (this.adding) {
          Row({ space: 8 }) {
            TextInput({ placeholder: '输入人物名（1–30 字）', text: this.newName })
              .layoutWeight(1).height(38).fontSize(12)
              .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(19)
              .onChange((v: string) => {
                this.newName = v;
              })
            Button('保存')
              .height(38).fontSize(12).backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(19)
              .onClick(() => {
                this.saveNewPerson();
              })
          }.width('100%')
        }

        if (this.people.length === 0) {
          EmptyState({ title: '还没有注册人物', hint: '点「添加人物」先建一个，再录入声音；也可以在转写标注里直接存为新人。' })
        }

        List({ space: 8 }) {
          ForEach(this.people, (p: PersonView) => {
            ListItem() {
              Row({ space: 10 }) {
                Stack() {
                  Circle({ width: 40, height: 40 })
                    .fill(this.avatarColor(p))
                  Text(p.name.charAt(0))
                    .fontSize(16).fontWeight(FontWeight.Bold).fontColor('#FFFFFF')
                }.width(40).height(40)
                Column({ space: 3 }) {
                  Row({ space: 6 }) {
                    Text(p.name).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
                    if (p.me) {
                      StatusPill({ label: '本人', tone: 'primary' })
                    }
                  }
                  Text(this.statusText(p)).fontSize(11).fontColor(AppColors.sub)
                }.layoutWeight(1).alignItems(HorizontalAlign.Start)
                if (this.selectedName === p.name) {
                  Text('已选').fontSize(10).fontColor(AppColors.primary)
                }
              }.width('100%').padding(4)
              .onClick(() => {
                this.selectedName = this.selectedName === p.name ? '' : p.name;
                this.renaming = false;
                this.confirmKind = '';
              })
            }
          }, (p: PersonView) => `${p.id}:${p.name}`)
        }.layoutWeight(0).width('100%')
      }

      if (this.selected() !== undefined) {
        this.PersonDetail(this.selected() as PersonView)
      }

      SectionCard({ title: '重新认一遍', hint: '只改说话人，不动文字与音频；人工标过的保留' }) {
        Row({ space: 8 }) {
          this.DayChip('今天', 1)
          this.DayChip('7 天', 7)
          this.DayChip('30 天', 30)
        }.width('100%')
        Button(this.rejudging ? '重认中…' : '重新认一遍')
          .width('100%').height(44).fontSize(14)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22)
          .enabled(!this.rejudging && !this.busy)
          .onClick(() => {
            this.startRejudge();
          })
        if (this.rejudgeResult !== '') {
          Text(this.rejudgeResult).fontSize(11).fontColor(AppColors.sub).width('100%').lineHeight(18)
        }
        Text('按当前声纹与档案规则，把录音还在的原话重判一遍；拿不准的不会硬贴人名。')
          .fontSize(10).fontColor(AppColors.faint).width('100%')
      }
    }
    .padding(AppMetrics.pagePadding)
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
    .alignItems(HorizontalAlign.Start)
  }

  @Builder DayChip(label: string, days: number) {
    Button(label)
      .layoutWeight(1).height(34).fontSize(12)
      .backgroundColor(this.rejudgeDays === days ? AppColors.primary : AppColors.card)
      .fontColor(this.rejudgeDays === days ? AppColors.onAccent : AppColors.sub).borderRadius(10)
      .onClick(() => {
        this.rejudgeDays = days;
      })
  }

  @Builder PersonDetail(p: PersonView) {
    SectionCard({ title: p.name, hint: this.statusText(p), tone: p.me ? 'amber' : 'plain' }) {
      // 学习进度：段数 / 时长双门槛。
      Row({ space: 12 }) {
        Column({ space: 4 }) {
          Text(`${p.samples} / ${MIN_SAMPLES} 段`).fontSize(11).fontColor(AppColors.sub)
          Progress({ value: Math.min(p.samples / MIN_SAMPLES, 1) * 100, total: 100, type: ProgressType.Linear })
            .width(110).color(AppColors.primary)
        }.layoutWeight(1)
        Column({ space: 4 }) {
          Text(`${p.seconds} / ${MIN_SECONDS} 秒`).fontSize(11).fontColor(AppColors.sub)
          Progress({ value: Math.min(p.seconds / MIN_SECONDS, 1) * 100, total: 100, type: ProgressType.Linear })
            .width(110).color(AppColors.primary)
        }.layoutWeight(1)
      }.width('100%')

      if (p.me) {
        Text(`朗读：${READ_PASSAGES[p.samples % READ_PASSAGES.length]}`)
          .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(15)
      }

      Button(this.recording && this.recName === p.name ? `录入中 ${this.recSec} / ${RECORD_SECONDS} 秒…` : `录入 ${RECORD_SECONDS} 秒声音`)
        .width('100%').height(44).fontSize(14)
        .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(22)
        .enabled(!this.busy)
        .onClick(() => {
          this.startEnroll(p.name);
        })

      if (!p.me) {
        Row({ space: 8 }) {
          Button('改名')
            .layoutWeight(1).height(38).fontSize(12)
            .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(19)
            .onClick(() => {
              this.renaming = !this.renaming;
              this.renameName = p.name;
              this.confirmKind = '';
            })
          Button('删除人物')
            .layoutWeight(1).height(38).fontSize(12)
            .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(19)
            .onClick(() => {
              this.confirmKind = this.confirmKind === 'delete' ? '' : 'delete';
              this.renaming = false;
            })
        }.width('100%')
      } else {
        Button('清空我的声纹')
          .width('100%').height(38).fontSize(12)
          .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(19)
          .onClick(() => {
            this.confirmKind = this.confirmKind === 'reset' ? '' : 'reset';
          })
      }

      if (this.renaming && !p.me) {
        Row({ space: 8 }) {
          TextInput({ placeholder: '新名字', text: this.renameName })
            .layoutWeight(1).height(38).fontSize(12)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(19)
            .onChange((v: string) => {
              this.renameName = v;
            })
          Button('保存').height(38).fontSize(12).backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(19)
            .onClick(() => {
              this.saveRename();
            })
        }.width('100%')
      }

      if (this.confirmKind === 'delete' && !p.me) {
        Row({ space: 8 }) {
          Text(`删除「${p.name}」？其样本库清空，原话称呼改回未知。`).fontSize(11).fontColor(AppColors.danger).layoutWeight(1)
          Button('确认删除').height(34).fontSize(12).backgroundColor(AppColors.danger).fontColor(AppColors.onAccent).borderRadius(17)
            .onClick(() => {
              this.confirmDelete();
            })
        }.width('100%')
      }

      if (this.confirmKind === 'reset' && p.me) {
        Row({ space: 8 }) {
          Text('清空「我」的声纹样本与认人结果？原话文字记忆保留。').fontSize(11).fontColor(AppColors.danger).layoutWeight(1)
          Button('确认清空').height(34).fontSize(12).backgroundColor(AppColors.danger).fontColor(AppColors.onAccent).borderRadius(17)
            .onClick(() => {
              this.confirmResetMe();
            })
        }.width('100%')
      }

      Text('拿不准时会显示“可能是某人？”；至少 3 段、累计 30 秒声音才会自动认人。')
        .fontSize(10).fontColor(AppColors.faint).width('100%')
    }
  }
}
