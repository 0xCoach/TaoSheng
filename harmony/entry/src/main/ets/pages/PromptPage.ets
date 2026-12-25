/**
 * D4 设置 → 整理指令：对齐原版 PromptsPage（列表 + 点开编辑 + 已修改标记 + 恢复默认）。
 * 增补版本快照：每次保存/恢复都把上一版留档，可看时间与内容指纹，可一键回退。
 */
import { promptAction } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Prompts, PromptItem, PromptVersion } from '../core/Prompts';
import { AppColors, AppHeader, SectionCard } from '../common/AppUi';
import { Nav } from '../common/Nav';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  const p = (n: number): string => (n < 10 ? `0${n}` : `${n}`);
  return `${d.getMonth() + 1}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
}

@Entry
@Component
struct PromptPage {
  @State items: PromptItem[] = [];
  @State editingId: string = '';
  @State editText: string = '';
  @State versions: PromptVersion[] = [];
  @State msg: string = '';

  aboutToAppear(): void {
    this.reload();
  }

  private reload(): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.items = Prompts.list(ctx);
  }

  private openEdit(id: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.editingId = id;
    this.editText = Prompts.text(ctx, id);
    this.versions = Prompts.versions(ctx, id);
    this.msg = '';
  }

  private save(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const err: string = Prompts.save(ctx, this.editingId, this.editText);
    if (err !== '') {
      this.msg = err;
      return;
    }
    this.msg = '已保存，下一次整理/回顾生效';
    this.versions = Prompts.versions(ctx, this.editingId);
    this.reload();
    promptAction.showToast({ message: '模板已保存' });
  }

  private reset(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const id: string = this.editingId;
    promptAction.showDialog({
      title: '恢复默认',
      message: '改过的内容会先存一版历史，再恢复成内置默认。确定？',
      buttons: [
        { text: '取消', color: '#666666' },
        { text: '恢复', color: '#2e7d32' },
      ],
    }).then((r: promptAction.ShowDialogSuccessResponse) => {
      if (r.index !== 1) {
        return;
      }
      Prompts.reset(ctx, id);
      this.editText = Prompts.text(ctx, id);
      this.versions = Prompts.versions(ctx, id);
      this.reload();
      this.msg = '已恢复默认';
      log('prompt_reset_ui', id);
    });
  }

  private restore(at: number): void {
    const ctx = getContext() as common.UIAbilityContext;
    const err: string = Prompts.restore(ctx, this.editingId, at);
    if (err !== '') {
      this.msg = err;
      return;
    }
    this.editText = Prompts.text(ctx, this.editingId);
    this.versions = Prompts.versions(ctx, this.editingId);
    this.reload();
    this.msg = '已回退到这一版';
  }

  onBackPress(): boolean {
    if (this.editingId !== '') {
      this.editingId = '';
      return true;
    }
    Nav.backOrHome();
    return true;
  }

  @Builder
  editor() {
    Column({ space: 10 }) {
      Row({ space: 6 }) {
        Text(Prompts.title(this.editingId)).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
        Blank()
        Button('恢复默认').height(28).fontSize(11)
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(14)
          .onClick(() => {
            this.reset();
          })
      }.width('100%')
      Text('占位符要保留（运行时会换成真实内容）：' +
        Prompts.required(this.editingId).join('  '))
        .fontSize(10).fontColor(AppColors.faint).width('100%')
      TextArea({ text: $$this.editText })
        .height(320).width('100%').fontSize(12)
        .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12)
      if (this.msg !== '') {
        Text(this.msg).fontSize(10)
          .fontColor(this.msg.includes('缺少') || this.msg.includes('失败') ? AppColors.danger : AppColors.success)
          .width('100%')
      }
      Row({ space: 8 }) {
        Button('取消').layoutWeight(1).height(36).fontSize(12)
          .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(18)
          .onClick(() => {
            this.editingId = '';
          })
        Button('保存').layoutWeight(1).height(36).fontSize(12)
          .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(18)
          .onClick(() => {
            this.save();
          })
      }.width('100%')
      if (this.versions.length > 0) {
        Divider().color(AppColors.line)
        Text('历史版本（最多显示 8 条，回退前会先存当前版）').fontSize(10).fontColor(AppColors.faint).width('100%')
        ForEach(this.versions.slice(0, 8), (v: PromptVersion) => {
          Row({ space: 8 }) {
            Text(`${clock(v.at)} · ${v.len} 字 · ${v.stamp}${v.customized ? ' · 改过' : ' · 默认'}`)
              .fontSize(10).fontColor(AppColors.sub).layoutWeight(1)
            Button('回退').height(24).fontSize(10).padding({ left: 10, right: 10 })
              .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(12)
              .onClick(() => {
                this.restore(v.at);
              })
          }.width('100%')
        }, (v: PromptVersion) => `${v.id}|${v.at}`)
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }

  build() {
    Column({ space: 10 }) {
      AppHeader({
        title: '整理指令',
        subtitle: '大模型整理、回顾时用的指令',
        back: true,
        onBack: () => {
          if (this.editingId !== '') {
            this.editingId = '';
          } else {
            Nav.backOrHome();
          }
        }
      })
      Scroll() {
        Column({ space: 12 }) {
          if (this.editingId !== '') {
            this.editor()
          } else {
            Text('一般不用改；想调整语气或侧重点时再动，改坏了可以恢复默认。每次改完都会存一版历史，产出里也记着用的是哪版。')
              .fontSize(11).fontColor(AppColors.faint).width('100%').lineHeight(17)
            SectionCard({ title: '指令模板', hint: `共 ${this.items.length} 个` }) {
              ForEach(this.items, (p: PromptItem) => {
                Row({ space: 8 }) {
                  Column({ space: 2 }) {
                    Row({ space: 6 }) {
                      Text(p.title).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
                      if (p.customized) {
                        Text('已修改').fontSize(9).fontColor(AppColors.primary)
                          .padding({ left: 6, right: 6, top: 1, bottom: 1 })
                          .backgroundColor(AppColors.primarySoft).borderRadius(7)
                      }
                    }
                    Text(p.desc).fontSize(10).fontColor(AppColors.faint)
                  }.layoutWeight(1).alignItems(HorizontalAlign.Start)
                  Text('›').fontSize(18).fontColor(AppColors.faint)
                }
                .width('100%')
                .padding({ top: 10, bottom: 10 })
                .onClick(() => {
                  this.openEdit(p.id);
                })
                Divider().color(AppColors.line)
              }, (p: PromptItem) => `${p.id}|${p.customized}|${p.text.length}`)
            }
          }
        }
        .width('100%')
      }
      .layoutWeight(1)
      .width('100%')
      .align(Alignment.Top)
      .scrollBar(BarState.Auto)
    }
    .width('100%')
    .height('100%')
    .padding({ left: 14, right: 14, top: 6, bottom: 10 })
    .backgroundColor(AppColors.bg)
  }
}
