/**
 * 整理模型设置页（D5 + P7）。
 *
 * 两件事放一页：
 * 1. 模型：看得到当前用哪家、主备顺序、能不能连、Key 对不对、模型名对不对；
 * 2. 用量：这个月整理了多少次、成没成、多慢、最近一次为什么失败。
 *
 * 不做“余额”数字：MiniMax / 火山方舟的计费接口不对个人开放，凑一个数只会误导排障。
 * 能通、多快、错在哪，才是这里要回答的问题。
 */
import { common } from '@kit.AbilityKit';
import { router } from '@kit.ArkUI';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppColors, AppHeader, AppMetrics, SectionCard, StatusPill } from '../common/AppUi';
import { Nav } from '../common/Nav';
import { Providers, ProviderRec, TestResult } from '../core/Providers';
import { Usage, UsageSummary, ProviderUsage } from '../core/Usage';
import { Digest } from '../core/Digest';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

@Entry
@Component
struct ProviderPage {
  @State recs: ProviderRec[] = [];
  @State primaryId: string = '';
  @State editingId: string = '';
  @State eName: string = '';
  @State eBase: string = '';
  @State eModel: string = '';
  @State eKey: string = '';
  @State revealId: string = '';
  @State testingId: string = '';
  @State testMsg: string = '';
  @State msg: string = '';
  // 正在编辑但还没保存过的新卡；取消时要从内存里撤掉，避免留下“半张空卡”。
  private draftId: string = '';
  // 用量是聚合结果，按对象整体替换触发刷新。
  @State total: number = 0;
  @State okN: number = 0;
  @State failN: number = 0;
  @State avgMs: number = 0;
  @State evN: number = 0;
  @State itemN: number = 0;
  @State daily: number[] = [];
  @State month: string = '';
  @State lastFail: string = '';
  @State perProvider: ProviderUsage[] = [];

  aboutToAppear(): void {
    this.reload();
  }

  private ctx(): common.UIAbilityContext {
    return getContext() as common.UIAbilityContext;
  }

  private reload(): void {
    const ctx: common.UIAbilityContext = this.ctx();
    Providers.load(ctx);
    this.refreshList();
    this.refreshUsage();
  }

  private refreshList(): void {
    this.recs = Providers.items.slice(0, Providers.items.length);
    this.primaryId = Providers.primary;
  }

  private refreshUsage(): void {
    const s: UsageSummary = Usage.summary(this.ctx(), Date.now());
    this.month = s.month;
    this.total = s.total;
    this.okN = s.ok;
    this.failN = s.fail;
    this.avgMs = s.avgMs;
    this.evN = s.events;
    this.itemN = s.items;
    this.daily = s.daily.slice(0, s.daily.length);
    this.lastFail = s.lastFail;
    this.perProvider = s.providers.slice(0, s.providers.length);
  }

  /** 任何一次改动都要同步整理链路，否则改完不重启还用老配置。 */
  private afterChange(text: string): void {
    Digest.refreshProviders(this.ctx());
    this.refreshList();
    this.msg = text;
    log('provider_changed', `${Providers.primary}/${Providers.items.length}`);
  }

  private startEdit(r: ProviderRec): void {
    this.editingId = r.id;
    this.eName = r.name;
    this.eBase = r.baseUrl;
    this.eModel = r.model;
    this.eKey = r.apiKey;
    this.testMsg = '';
  }

  private saveEdit(): void {
    const rec: ProviderRec = {
      id: this.editingId, name: this.eName, baseUrl: this.eBase,
      apiKey: this.eKey, model: this.eModel, enabled: true,
    };
    const old: ProviderRec | undefined = Providers.byId(this.editingId);
    if (old !== undefined) {
      rec.enabled = old.enabled;
    }
    if (!Providers.upsert(this.ctx(), rec)) {
      this.msg = '保存失败：名称、地址、模型、Key 都要填，地址以 http(s):// 开头';
      return;
    }
    this.editingId = '';
    this.draftId = '';
    this.afterChange('已保存，下一次整理生效');
  }

  private async runTest(r: ProviderRec): Promise<void> {
    if (this.testingId !== '') {
      return;
    }
    this.testingId = r.id;
    this.testMsg = `${r.id}|测试中…`;
    const res: TestResult = await Providers.test(r);
    this.testingId = '';
    this.testMsg = `${r.id}|${res.ok ? '通过' : '失败'}：${res.msg}`;
  }

  private newCustom(): void {
    const rec: ProviderRec = Providers.addCustom(this.ctx());
    // 新卡插到最前：表单就在卡里展开，放列表末尾用户得滚到底才看得见。
    Providers.items.unshift(rec);
    this.draftId = rec.id;
    this.startEdit(rec);
    this.refreshList();
    this.msg = '填完四项后点保存';
  }

  /** 取消编辑；如果这张卡是还没保存的草稿，直接从内存里撤掉。 */
  private cancelEdit(): void {
    const id: string = this.editingId;
    this.editingId = '';
    if (this.draftId !== '' && id === this.draftId) {
      Providers.remove(this.ctx(), this.draftId);
      this.draftId = '';
      this.refreshList();
    }
  }

  /**
   * ForEach 的 key 必须带内容指纹。
   *
   * 卡片的 r 是普通对象（不是 @Observed），保存时 upsert 会替换 items 里的对象实例；
   * 若 key 只用 r.id，ArkUI 判定“同一个 key”就复用旧节点、不重跑 itemGenerator，
   * 结果就是配置已落盘、界面还显示旧值（空卡、旧 Key），点编辑也拿到旧对象。
   * 把会变的字段和页面级状态一起编进 key，内容一变就重建这张卡。
   */
  private static keyOf(r: ProviderRec, primaryId: string, editingId: string): string {
    return `${r.id}|${r.name}|${r.baseUrl}|${r.model}|${r.enabled ? 1 : 0}|${r.apiKey.length}` +
      `|${primaryId === r.id ? 1 : 0}|${editingId === r.id ? 1 : 0}`;
  }

  private barHeight(n: number): number {
    let max: number = 0;
    for (let i = 0; i < this.daily.length; i++) {
      if (this.daily[i] > max) {
        max = this.daily[i];
      }
    }
    if (max <= 0 || n <= 0) {
      return 2;
    }
    return Math.max(2, Math.round((n / max) * 34));
  }

  private sec(n: number): string {
    return `${(n / 1000).toFixed(1)}s`;
  }

  onBackPress(): boolean {
    Nav.backOrHome();
    return true;
  }

  @Builder
  cardHead(r: ProviderRec) {
    Row({ space: 8 }) {
      Text(r.name === '' ? '新模型' : r.name).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
      if (r.id === this.primaryId) {
        StatusPill({ label: '主用', tone: 'primary' })
      } else {
        StatusPill({ label: r.enabled ? '备用' : '已停用', tone: r.enabled ? 'neutral' : 'warn' })
      }
      Blank()
      Text(r.model).fontSize(11).fontColor(AppColors.sub).maxLines(1)
    }.width('100%')
    Text(r.baseUrl).fontSize(10).fontColor(AppColors.faint)
      .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
    Row({ space: 6 }) {
      Text(this.revealId === r.id ? r.apiKey : Providers.mask(r.apiKey))
        .fontSize(10).fontColor(AppColors.faint).layoutWeight(1).maxLines(1)
      Text(this.revealId === r.id ? '隐藏' : '显示')
        .fontSize(10).fontColor(AppColors.primary)
        .onClick(() => {
          this.revealId = this.revealId === r.id ? '' : r.id;
        })
    }.width('100%')
  }

  @Builder
  cardActions(r: ProviderRec) {
    Row({ space: 8 }) {
      if (r.id !== this.primaryId && r.enabled) {
        Button('设为主用')
          .layoutWeight(1).height(34).fontSize(12).padding(0)
          .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(17)
          .onClick(() => {
            Providers.setPrimary(this.ctx(), r.id);
            this.afterChange(`主用已切到 ${r.name}`);
          })
      }
      Button(this.testingId === r.id ? '测试中…' : '测连通')
        .layoutWeight(1).height(34).fontSize(12).padding(0)
        .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(17)
        .enabled(this.testingId === '')
        .onClick(() => {
          this.runTest(r);
        })
      Button('编辑')
        .layoutWeight(1).height(34).fontSize(12).padding(0)
        .backgroundColor(AppColors.cardSoft).fontColor(AppColors.text).borderRadius(17)
        .onClick(() => {
          this.startEdit(r);
        })
      Button(r.enabled ? '停用' : '启用')
        .layoutWeight(1).height(34).fontSize(12).padding(0)
        .backgroundColor(AppColors.cardSoft).fontColor(AppColors.faint).borderRadius(17)
        .onClick(() => {
          const ok: boolean = Providers.toggle(this.ctx(), r.id, !r.enabled);
          if (!ok) {
            this.msg = '至少要留一个可用模型';
            return;
          }
          this.afterChange(`${r.name}${r.enabled ? '已停用' : '已启用'}`);
        })
    }.width('100%')
    if (this.testMsg.startsWith(`${r.id}|`)) {
      Text(this.testMsg.substring(r.id.length + 1))
        .fontSize(11)
        .fontColor(this.testMsg.includes('通过') ? AppColors.success : AppColors.danger)
        .width('100%')
    }
  }

  @Builder
  editForm() {
    Column({ space: 8 }) {
      Text('名称').fontSize(11).fontColor(AppColors.faint).width('100%')
      TextInput({ text: $$this.eName, placeholder: '例如 火山方舟' })
        .height(40).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line })
      Text('接口地址（不带 /chat/completions）').fontSize(11).fontColor(AppColors.faint).width('100%')
      TextInput({ text: $$this.eBase, placeholder: 'https://…/v1' })
        .height(40).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).type(InputType.URL)
      Text('模型名').fontSize(11).fontColor(AppColors.faint).width('100%')
      TextInput({ text: $$this.eModel, placeholder: '例如 MiniMax-M3.1-Flash' })
        .height(40).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line })
      Text('API Key').fontSize(11).fontColor(AppColors.faint).width('100%')
      TextInput({ text: $$this.eKey, placeholder: '粘贴 Key' })
        .height(40).fontSize(13).backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).type(InputType.Password)
        .showPasswordIcon(true)
      // 底部只留删除：保存/取消在卡片顶部（键盘弹起时底部会被键盘盖住，点不到）。
      Row({ space: 8 }) {
        Button('删除这个模型')
          .width('100%').height(38).fontSize(13)
          .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(19)
          .onClick(() => {
            // 用配置里的名字，不用输入框的：用户可能改了名又删，提示要指代原对象。
            const old: ProviderRec | undefined = Providers.byId(this.editingId);
            const name: string = old !== undefined ? old.name : this.eName;
            Providers.remove(this.ctx(), this.editingId);
            this.editingId = '';
            this.draftId = '';
            this.afterChange(name === '' ? '已删除' : `已删除 ${name}`);
          })
      }.width('100%')
    }.width('100%').alignItems(HorizontalAlign.Start)
  }

  /** 编辑态的头部：保存/取消放在最上面，键盘弹起也点得到。 */
  @Builder
  editHead(r: ProviderRec) {
    Row({ space: 8 }) {
      Text('编辑模型').fontSize(14).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
      Blank()
      Button('取消')
        .height(32).fontSize(12).padding({ left: 14, right: 14 })
        .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(16)
        .onClick(() => {
          this.cancelEdit();
        })
      Button('保存')
        .height(32).fontSize(12).padding({ left: 14, right: 14 })
        .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(16)
        .onClick(() => {
          this.saveEdit();
        })
    }.width('100%')
  }

  build() {
    Column() {
      Scroll() {
        Column({ space: AppMetrics.gap }) {
          AppHeader({
            title: '整理模型',
            subtitle: '主备顺序、接口、Key 与本月用量',
            back: true,
            actionText: '新增',
            onAction: () => {
              this.newCustom();
            },
            onBack: () => {
              Nav.backOrHome();
            }
          })

          if (this.msg !== '') {
            Text(this.msg)
              .width('100%').fontSize(11).fontColor(AppColors.primary)
              .backgroundColor(AppColors.primarySoft).padding(10).borderRadius(10)
          }

          ForEach(this.recs, (r: ProviderRec) => {
            SectionCard({ title: '', hint: '' }) {
              if (this.editingId === r.id) {
                this.editHead(r)
              }
              this.cardHead(r)
              if (this.editingId === r.id) {
                this.editForm()
              } else {
                this.cardActions(r)
              }
            }
          }, (r: ProviderRec) => ProviderPage.keyOf(r, this.primaryId, this.editingId))

          if (this.recs.length === 0) {
            SectionCard({ title: '还没有可用模型', hint: '' }) {
              Text('随包密钥没读到，也没有自定义配置。点右上角“新增”填一个 OpenAI 兼容接口即可。')
                .fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(18)
            }
          }

          SectionCard({ title: `本月用量 · ${this.month}`, hint: '只统计整理与问答的真实调用' }) {
            Row({ space: 10 }) {
              Column({ space: 2 }) {
                Text(`${this.total}`).fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
                Text('调用').fontSize(10).fontColor(AppColors.faint)
              }.alignItems(HorizontalAlign.Start).layoutWeight(1)
              Column({ space: 2 }) {
                Text(`${this.okN}`).fontSize(20).fontWeight(FontWeight.Bold).fontColor(AppColors.success)
                Text('成功').fontSize(10).fontColor(AppColors.faint)
              }.alignItems(HorizontalAlign.Start).layoutWeight(1)
              Column({ space: 2 }) {
                Text(`${this.failN}`).fontSize(20).fontWeight(FontWeight.Bold)
                  .fontColor(this.failN > 0 ? AppColors.danger : AppColors.faint)
                Text('失败').fontSize(10).fontColor(AppColors.faint)
              }.alignItems(HorizontalAlign.Start).layoutWeight(1)
              Column({ space: 2 }) {
                Text(this.avgMs > 0 ? this.sec(this.avgMs) : '—').fontSize(20)
                  .fontWeight(FontWeight.Bold).fontColor(AppColors.text)
                Text('均耗时').fontSize(10).fontColor(AppColors.faint)
              }.alignItems(HorizontalAlign.Start).layoutWeight(1)
            }.width('100%')

            Row({ space: 10 }) {
              Text(`产出 事件 ${this.evN} · 待办 ${this.itemN}`).fontSize(11).fontColor(AppColors.sub)
              Blank()
              Text(this.total > 0 ? `${Math.round(this.okN * 100 / Math.max(1, this.total))}% 成功率` : '本月还没有调用')
                .fontSize(11).fontColor(AppColors.faint)
            }.width('100%')

            // 每日调用柱：只看形状就知道哪几天没跑起来。
            if (this.daily.length > 0) {
              Row({ space: 2 }) {
                ForEach(this.daily, (n: number, i: number) => {
                  Column() {
                    Blank()
                    Column()
                      .width('100%').height(this.barHeight(n))
                      .backgroundColor(n > 0 ? AppColors.primary : AppColors.line)
                      .borderRadius(2)
                  }.layoutWeight(1).height(36).justifyContent(FlexAlign.End)
                }, (n: number, i: number) => `${i}_${n}`)
              }.width('100%').height(36)
              Text('1 号 → 今天').fontSize(9).fontColor(AppColors.faint).width('100%')
            }

            if (this.lastFail !== '') {
              Text(`最近失败：${this.lastFail}`).fontSize(11).fontColor(AppColors.danger).width('100%')
            }

            ForEach(this.perProvider, (p: ProviderUsage) => {
              Row({ space: 8 }) {
                Text(p.name).fontSize(11).fontColor(AppColors.text).width(80).maxLines(1)
                Text(`成 ${p.ok} / 败 ${p.fail}`).fontSize(11).fontColor(AppColors.sub)
                Blank()
                Text(p.avgMs > 0 ? `均 ${this.sec(p.avgMs)}` : '—').fontSize(11).fontColor(AppColors.faint)
              }.width('100%')
            }, (p: ProviderUsage) => p.name)

            Text('余额没有数字：两家都不公开个人计费接口。想确认“还能不能用”，用上面的测连通；想看“贵不贵”，看调用次数与耗时。')
              .fontSize(10).fontColor(AppColors.faint).width('100%').lineHeight(16)
          }

          SectionCard({ title: '恢复随包默认', hint: '会丢掉自定义与主备顺序' }) {
            Button('恢复内置 MiniMax / 火山方舟')
              .width('100%').height(40).fontSize(13)
              .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(20)
              .onClick(() => {
                Providers.reset(this.ctx());
                this.afterChange('已恢复随包默认');
              })
          }

          Text('改完这里不用重启：下一次整理直接按新顺序、新地址走。')
            .fontSize(10).fontColor(AppColors.faint).width('100%')
        }
        .padding({
          left: AppMetrics.pagePadding,
          right: AppMetrics.pagePadding,
          top: AppMetrics.pagePadding,
          // 编辑态多留一屏底部：键盘弹起后最后一个 Key 输入框要能滚到键盘上方，否则点不到。
          bottom: this.editingId === '' ? AppMetrics.pagePadding : 360,
        })
        .width('100%')
        .alignItems(HorizontalAlign.Start)
      }
      .scrollBar(BarState.Off)
      .layoutWeight(1)
    }
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }
}
