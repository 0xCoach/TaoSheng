/**
 * 涛声鸿蒙版统一视觉层。
 * 只放颜色、间距和跨页组件，页面不再各自写一套按钮/卡片样式。
 */

/**
 * 主题色板（对齐原版 Theme.kt 的 LightRs / DarkRs）。
 * 全部是资源色 `$r('app.color.ts_*')`，base/dark 两套资源随应用深浅色模式自动重解析；
 * Canvas 等只吃字符串的地方用 ThemeManager.hex(role) 取同一套色值。
 */
export class AppColors {
  static readonly bg: Resource = $r('app.color.ts_bg');
  static readonly card: Resource = $r('app.color.ts_card');
  /** 卡片按压/次级浮层（原版 cardPressed）。 */
  static readonly cardPressed: Resource = $r('app.color.ts_card_pressed');
  static readonly cardSoft: Resource = $r('app.color.ts_card_soft');
  static readonly text: Resource = $r('app.color.ts_text');
  static readonly sub: Resource = $r('app.color.ts_sub');
  static readonly faint: Resource = $r('app.color.ts_faint');
  static readonly line: Resource = $r('app.color.ts_line');
  static readonly primary: Resource = $r('app.color.ts_primary');
  static readonly primaryDark: Resource = $r('app.color.ts_primary_dark');
  static readonly primarySoft: Resource = $r('app.color.ts_primary_soft');
  static readonly blue: Resource = $r('app.color.ts_blue');
  static readonly blueSoft: Resource = $r('app.color.ts_blue_soft');
  static readonly amber: Resource = $r('app.color.ts_amber');
  static readonly amberSoft: Resource = $r('app.color.ts_amber_soft');
  static readonly violet: Resource = $r('app.color.ts_violet');
  static readonly violetSoft: Resource = $r('app.color.ts_violet_soft');
  static readonly danger: Resource = $r('app.color.ts_danger');
  static readonly dangerSoft: Resource = $r('app.color.ts_danger_soft');
  /** 卡片混 12% 危险色（右滑待删态，对齐原版 lerp(card, critical, 0.12f)）。 */
  static readonly dangerTint: Resource = $r('app.color.ts_danger_tint');
  static readonly success: Resource = $r('app.color.ts_success');
  static readonly successSoft: Resource = $r('app.color.ts_success_soft');
  /** 强调底上的文字（日间白、夜间近黑）。 */
  static readonly onAccent: Resource = $r('app.color.ts_on_accent');
  /** 选中态底色/文字（原版 selected/onSelected：胶囊、分段、日历选中日；夜间浅灰底白字）。 */
  static readonly selected: Resource = $r('app.color.ts_selected');
  static readonly onSelected: Resource = $r('app.color.ts_on_selected');
  /** 分段控件轨道（原版 track / trackThumb）。 */
  static readonly track: Resource = $r('app.color.ts_track');
  static readonly trackThumb: Resource = $r('app.color.ts_track_thumb');
  static readonly shadow: Resource = $r('app.color.ts_shadow');
  static readonly dockBg: Resource = $r('app.color.ts_dock_bg');
  static readonly dockBorder: Resource = $r('app.color.ts_dock_border');
  static readonly dockShadow: Resource = $r('app.color.ts_dock_shadow');
}

export class AppMetrics {
  static readonly pagePadding: number = 16;
  static readonly cardRadius: number = 22;
  static readonly cardPadding: number = 18;
  static readonly gap: number = 12;
}

@Component
export struct AppHeader {
  @Prop title: string = '';
  @Prop subtitle: string = '';
  /** 是否显示左上返回键：必须是 @Prop，设置页从「首页=false」切到「二级页=true」才会实时更新（#194-B 真机验收发现）。 */
  @Prop back: boolean = true;
  @Prop actionText: string = '';
  /** 第二个动作（首页用：搜索在设置左边）；空串不显示。 */
  actionText2: string = '';
  /** 第三个动作（首页用：问问在搜索左边）；空串不显示。 */
  actionText3: string = '';
  onAction: () => void = () => {};
  onAction2: () => void = () => {};
  onAction3: () => void = () => {};
  onBack: () => void = () => {};
  /** 首页 Header 日期可点：进入 Memory 选日/回看历史（不另起第二套日期状态）。 */
  subtitleClickable: boolean = false;
  onSubtitle: () => void = () => {};

  build() {
    Column({ space: 3 }) {
      Row({ space: 8 }) {
        if (this.back) {
          Button('‹')
            .width(36).height(36).fontSize(24).padding(0)
            .backgroundColor(AppColors.card).fontColor(AppColors.text)
            .borderRadius(18)
            .onClick(() => {
              this.onBack();
            })
        }
        Text(this.title)
          .fontSize(22).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
          .maxLines(1).layoutWeight(1)
        if (this.actionText3 !== '') {
          Button(this.actionText3)
            .height(32).fontSize(12).padding({ left: 12, right: 12 })
            .backgroundColor(AppColors.card).fontColor(AppColors.sub)
            .borderRadius(16)
            .onClick(() => {
              this.onAction3();
            })
        }
        if (this.actionText2 !== '') {
          Button(this.actionText2)
            .height(32).fontSize(12).padding({ left: 12, right: 12 })
            .backgroundColor(AppColors.card).fontColor(AppColors.sub)
            .borderRadius(16)
            .onClick(() => {
              this.onAction2();
            })
        }
        if (this.actionText !== '') {
          Button(this.actionText)
            .height(32).fontSize(12).padding({ left: 12, right: 12 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary)
            .borderRadius(16)
            .onClick(() => {
              this.onAction();
            })
        }
      }.width('100%')
      if (this.subtitle !== '') {
        if (this.subtitleClickable) {
          Row({ space: 6 }) {
            Text(this.subtitle).fontSize(12).fontColor(AppColors.sub)
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis }).layoutWeight(1)
            Text('换日 ›').fontSize(11).fontColor(AppColors.primary)
          }.width('100%')
          .padding({ left: this.back ? 44 : 0 })
          .onClick(() => {
            this.onSubtitle();
          })
        } else {
          Text(this.subtitle)
            .fontSize(12).fontColor(AppColors.sub).width('100%')
            .padding({ left: this.back ? 44 : 0 })
        }
      }
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }
}

@Component
export struct SectionCard {
  @Prop title: string = '';
  @Prop hint: string = '';
  @Prop stacked: boolean = false;
  @Prop tone: string = 'plain';
  @BuilderParam content: () => void;
  /** 夜间无阴影，对齐原版 RsCard：靠 0.5vp 细白边让卡片边缘利落。 */
  @StorageProp('appThemeDark') isDark: boolean = false;

  build() {
    Column({ space: 12 }) {
      if (this.title !== '' || this.hint !== '') {
        if (this.stacked) {
          Column({ space: 4 }) {
            if (this.title !== '') {
              Text(this.title)
                .fontSize(16).fontWeight(600)
                .fontColor(this.tone === 'violet' ? AppColors.violet : AppColors.text)
                .width('100%')
            }
            if (this.hint !== '') {
              Text(this.hint).fontSize(12).fontColor(AppColors.faint).width('100%').lineHeight(16)
            }
          }.width('100%').alignItems(HorizontalAlign.Start)
        } else {
          Row({ space: 8 }) {
            Text(this.title)
              .fontSize(16).fontWeight(600)
              .fontColor(this.tone === 'violet' ? AppColors.violet : AppColors.text)
              .flexShrink(0)
            if (this.hint !== '') {
              Text(this.hint).fontSize(12).fontColor(AppColors.faint).maxLines(2).lineHeight(16)
                .layoutWeight(1).textAlign(TextAlign.End)
            }
          }.width('100%').alignItems(VerticalAlign.Center)
        }
      }
      this.content()
    }
    .width('100%')
    .padding(AppMetrics.cardPadding)
    .backgroundColor(this.tone === 'violet' ? AppColors.violetSoft :
      (this.tone === 'amber' ? AppColors.amberSoft :
        (this.tone === 'primary' ? AppColors.primarySoft : AppColors.card)))
    .borderRadius(AppMetrics.cardRadius)
    .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
    .border({ width: this.isDark && this.tone === 'plain' ? 0.5 : 0, color: AppColors.line })
    .alignItems(HorizontalAlign.Start)
  }
}

@Component
export struct StatusPill {
  @Prop label: string = '';
  @Prop tone: string = 'neutral';

  build() {
    Text(this.label)
      .fontSize(12)
      .fontColor(this.tone === 'success' ? AppColors.success :
        (this.tone === 'danger' ? AppColors.danger :
          (this.tone === 'warn' ? AppColors.amber :
            (this.tone === 'primary' ? AppColors.primary : AppColors.sub))))
      .backgroundColor(this.tone === 'success' ? AppColors.successSoft :
        (this.tone === 'danger' ? AppColors.dangerSoft :
          (this.tone === 'warn' ? AppColors.amberSoft :
            (this.tone === 'primary' ? AppColors.primarySoft : AppColors.cardSoft))))
      .padding({ left: 7, right: 7, top: 2, bottom: 2 })
      .borderRadius(11)
  }
}

@Component
export struct EmptyState {
  title: string = '';
  hint: string = '';

  build() {
    Column({ space: 5 }) {
      Text(this.title).fontSize(14).fontColor(AppColors.sub)
      if (this.hint !== '') {
        Text(this.hint).fontSize(11).fontColor(AppColors.faint)
          .textAlign(TextAlign.Center).maxLines(3)
      }
    }
    .width('100%').padding({ top: 26, bottom: 26, left: 12, right: 12 })
    .alignItems(HorizontalAlign.Center)
  }
}
