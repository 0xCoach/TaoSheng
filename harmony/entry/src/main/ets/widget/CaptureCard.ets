/**
 * 桌面小组件卡面（「涛声快捷」）——对齐原版 layout/widget_capture.xml，2*4 横条。
 *
 * 卡片里**不做任何判断**：显示什么、按钮叫什么动作，全部由 core/Widget.ets 算好后
 * 通过 formBindingData 注进来（本地存储里那几个 @LocalStorageProp）。
 * 这样原版那套八态规则只有一份实现，卡片和首页不会各说一套。
 *
 * 视觉（2026-12-17 用户第二轮：「留白还是太多、纯白不好看、要有质感」）：
 * 1. 底色换成暖奶白，叠一层斜向渐变 + 右上角橙色柔光 + 左下角浅色柔光，做出"纸"的层次；
 * 2. 卡片利用率拉到满：第一行状态与按钮 / 第二行最近一句（两行，装进半透明底片）/
 *    第三行今日数据胶囊（时长、段数、待办、待确认）。
 * 3. 主按钮（暂停/开始）用主色实心，其余两个用白底细边，视觉上有个明确焦点。
 */
let storage: LocalStorage = new LocalStorage();

@Entry(storage)
@Component
struct CaptureCard {
  @LocalStorageProp('status') status: string = '没在聆听';
  @LocalStorageProp('sub') sub: string = '点右边按钮开始';
  @LocalStorageProp('active') active: boolean = false;
  @LocalStorageProp('markVisible') markVisible: boolean = false;
  @LocalStorageProp('toggleIcon') toggleIcon: string = '▶';
  @LocalStorageProp('toggleAction') toggleAction: string = 'start';
  @LocalStorageProp('recent') recent: string = '';
  @LocalStorageProp('r1') r1: string = '';
  @LocalStorageProp('r2') r2: string = '';
  @LocalStorageProp('r3') r3: string = '';
  @LocalStorageProp('st1') st1: string = '';
  @LocalStorageProp('st2') st2: string = '';
  @LocalStorageProp('st3') st3: string = '';
  @LocalStorageProp('st4') st4: string = '';

  /**
   * 四颗数据胶囊（今日 42 分 / 38 段 / 待办 3 条 / 待确认 27），点了跳对应页面。
   *
   * 注意：这里必须写成**无参** @Builder、直接读 this.stX。
   * 带参 @Builder 的参数是值传递、只在构建时求值一次，卡面数据后续 updateForm 进来也不会重画
   * —— 2026-12-17 现场「点暂停后按钮一直停在 ▶」根因就是 `roundBtn(this.toggleIcon, ...)` 传值不刷新。
   */
  @Builder
  chips() {
    Row() {
      if (this.st1 !== '') {
        Text(this.st1)
          .fontSize(10)
          .fontColor($r('app.color.widget_chip_text'))
          .maxLines(1)
          .padding({ left: 7, right: 7, top: 2, bottom: 2 })
          .borderRadius(8)
          .backgroundColor($r('app.color.widget_chip_bg'))
          .onClick(() => {
            postCardAction(this, { action: 'router', abilityName: 'EntryAbility', params: { 'widgetPage': 'transcript' } });
          })
      }
      if (this.st2 !== '') {
        Text(this.st2)
          .fontSize(10)
          .fontColor($r('app.color.widget_chip_text'))
          .maxLines(1)
          .padding({ left: 7, right: 7, top: 2, bottom: 2 })
          .borderRadius(8)
          .backgroundColor($r('app.color.widget_chip_bg'))
          .margin({ left: 5 })
          .onClick(() => {
            postCardAction(this, { action: 'router', abilityName: 'EntryAbility', params: { 'widgetPage': 'transcript' } });
          })
      }
      if (this.st3 !== '') {
        Text(this.st3)
          .fontSize(10)
          .fontColor($r('app.color.widget_chip_text'))
          .maxLines(1)
          .padding({ left: 7, right: 7, top: 2, bottom: 2 })
          .borderRadius(8)
          .backgroundColor($r('app.color.widget_chip_bg'))
          .margin({ left: 5 })
          .onClick(() => {
            postCardAction(this, { action: 'router', abilityName: 'EntryAbility', params: { 'widgetPage': 'todo' } });
          })
      }
      if (this.st4 !== '') {
        Text(this.st4)
          .fontSize(10)
          .fontColor($r('app.color.widget_chip_text'))
          .maxLines(1)
          .padding({ left: 7, right: 7, top: 2, bottom: 2 })
          .borderRadius(8)
          .backgroundColor($r('app.color.widget_chip_bg'))
          .margin({ left: 5 })
          .onClick(() => {
            postCardAction(this, { action: 'router', abilityName: 'EntryAbility', params: { 'widgetPage': 'pending' } });
          })
      }
    }
    .width('100%')
    .alignItems(VerticalAlign.Center)
    .margin({ top: 8 })
  }

  /** 最近三条转写（无参 Builder：新句子进来必须能重画）。最新那条更重、点更实。 */
  @Builder
  recentLines() {
    Column({ space: 3 }) {
      if (this.r1 === '' && this.r2 === '' && this.r3 === '') {
        Row() {
          Row()
            .width(4)
            .height(4)
            .borderRadius(2)
            .backgroundColor($r('app.color.widget_dot'))
            .opacity(0.4)
            .margin({ right: 8, top: 6 })
          Text('说一句，最近三句会显示在这里')
            .fontSize(12)
            .lineHeight(16)
            .fontColor($r('app.color.widget_sub'))
            .layoutWeight(1)
        }
        .width('100%')
        .alignItems(VerticalAlign.Top)
      } else {
        if (this.r1 !== '') {
          Row() {
            Row()
              .width(4)
              .height(4)
              .borderRadius(2)
              .backgroundColor($r('app.color.widget_dot'))
              .opacity(1)
              .flexShrink(0)
              .margin({ right: 8, top: 6 })
            Text(this.r1)
              .fontSize(12)
              .lineHeight(16)
              .fontWeight(FontWeight.Medium)
              .fontColor($r('app.color.widget_text'))
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .layoutWeight(1)
          }
          .width('100%')
          .alignItems(VerticalAlign.Top)
        }
        if (this.r2 !== '') {
          Row() {
            Row()
              .width(4)
              .height(4)
              .borderRadius(2)
              .backgroundColor($r('app.color.widget_dot'))
              .opacity(0.4)
              .flexShrink(0)
              .margin({ right: 8, top: 5 })
            Text(this.r2)
              .fontSize(11)
              .lineHeight(15)
              .fontColor($r('app.color.widget_sub'))
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .layoutWeight(1)
          }
          .width('100%')
          .alignItems(VerticalAlign.Top)
        }
        if (this.r3 !== '') {
          Row() {
            Row()
              .width(4)
              .height(4)
              .borderRadius(2)
              .backgroundColor($r('app.color.widget_dot'))
              .opacity(0.4)
              .flexShrink(0)
              .margin({ right: 8, top: 5 })
            Text(this.r3)
              .fontSize(11)
              .lineHeight(15)
              .fontColor($r('app.color.widget_sub'))
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .layoutWeight(1)
          }
          .width('100%')
          .alignItems(VerticalAlign.Top)
        }
      }
    }
    .width('100%')
    .layoutWeight(1)
    .justifyContent(FlexAlign.Center)
    .alignItems(HorizontalAlign.Start)
    .padding({ left: 9, right: 9, top: 6, bottom: 6 })
    .margin({ top: 8, bottom: 8 })
    .borderRadius(11)
    .backgroundColor($r('app.color.widget_chip_bg'))
  }

  /** 圆形图标按钮（静态文字用）：primary = 主色实心，否则白底细边。 */
  @Builder
  roundBtn(label: string, primary: boolean, size: number) {
    Row() {
      Text(label)
        .fontSize(primary ? 15 : 16)
        .fontWeight(primary ? FontWeight.Medium : FontWeight.Normal)
        .fontColor(primary ? Color.White : $r('app.color.widget_icon'))
    }
    .width(size)
    .height(size)
    .borderRadius(size / 2)
    .backgroundColor(primary ? $r('app.color.widget_dot') : $r('app.color.widget_icon_bg'))
    .border({ width: primary ? 0 : 1, color: $r('app.color.widget_line') })
    .justifyContent(FlexAlign.Center)
    .alignItems(VerticalAlign.Center)
    .flexShrink(0)
  }

  /** 主按钮（暂停 / 恢复 / 开始 / 打开涛声）：图标跟着 this.toggleIcon 变，所以必须无参。 */
  @Builder
  mainBtn() {
    Row() {
      Text(this.toggleIcon)
        .fontSize(15)
        .fontWeight(FontWeight.Medium)
        .fontColor(Color.White)
    }
    .width(36)
    .height(36)
    .borderRadius(18)
    .backgroundColor($r('app.color.widget_dot'))
    .border({ width: 0, color: $r('app.color.widget_line') })
    .justifyContent(FlexAlign.Center)
    .alignItems(VerticalAlign.Center)
    .flexShrink(0)
  }

  build() {
    Stack({ alignContent: Alignment.TopStart }) {
      // 右上角橙色柔光：压在渐变底之上、内容之下，卡片才有"有光"的质感
      Row()
        .width(260)
        .height(260)
        .borderRadius(130)
        .backgroundColor($r('app.color.widget_glow'))
        .opacity(0.26)
        .position({ x: '58%', y: -118 })

      // 左下角浅色柔光：把左下那片压暗的渐变提亮，避免整张卡一片黄
      Row()
        .width(180)
        .height(180)
        .borderRadius(90)
        .backgroundColor($r('app.color.widget_glow_soft'))
        .opacity(0.55)
        .position({ x: -64, y: 58 })

      Column() {
        // 第一行：状态 + 三个按钮
        Row() {
          // 状态圆点：外圈半透明光晕 + 内点，聆听中亮，其余半透明（原版 setImageAlpha 255 / 90）
          Stack() {
            Row()
              .width(this.active ? 16 : 12)
              .height(this.active ? 16 : 12)
              .borderRadius(this.active ? 8 : 6)
              .backgroundColor($r('app.color.widget_dot'))
              .opacity(this.active ? 0.18 : 0)
            Row()
              .width(8)
              .height(8)
              .borderRadius(4)
              .backgroundColor($r('app.color.widget_dot'))
              .opacity(this.active ? 1 : 0.35)
          }
          .width(16)
          .height(16)
          .flexShrink(0)

          Column() {
            Text(this.status)
              .fontSize(16)
              .fontWeight(FontWeight.Bold)
              .fontColor($r('app.color.widget_text'))
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
            Text(this.sub)
              .fontSize(11)
              .fontColor($r('app.color.widget_sub'))
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
              .margin({ top: 2 })
          }
          .layoutWeight(1)
          .alignItems(HorizontalAlign.Start)
          .justifyContent(FlexAlign.Center)
          .margin({ left: 9 })

          // ★ 记一下：只有「聆听中」才出现（原版 showMark）
          if (this.markVisible) {
            Column() {
              this.roundBtn('★', false, 34)
            }
            .margin({ left: 6 })
            .onClick(() => {
              // 同样走 router：message 在 App 后台冻结时没人取，★ 点了也白点
              postCardAction(this, {
                action: 'router',
                abilityName: 'EntryAbility',
                params: { 'widgetAct': 'mark' }
              });
            })
          }

          // ＋ 加待办：原版是桌面快捷方式 QuickTodoActivity；鸿蒙当前 SDK 的 module.json5 不收
          // shortcuts 字段（schema 直接拒），所以把同一个能力放进卡片，落到待办页并展开新增。
          Column() {
            this.roundBtn('＋', false, 34)
          }
          .margin({ left: 6 })
          .onClick(() => {
            postCardAction(this, {
              action: 'router',
              abilityName: 'EntryAbility',
              params: { 'widgetPage': 'memoryAdd' }
            });
          })

          // 主按钮：暂停 / 恢复 / 开始 / 暂停专题 / 继续专题 / 打开涛声，六态由规则表决定
          Column() {
            this.mainBtn()
          }
          .margin({ left: 7 })
          .onClick(() => {
            if (this.toggleAction === 'open') {
              // 「打开涛声」不落命令，直接拉起 App（原版 openApp）
              postCardAction(this, {
                action: 'router',
                abilityName: 'EntryAbility'
              });
            } else {
              // 走 router 而不是 message：App 退到后台几十秒后页面 timer 会被系统冻结，
              // message 落进 widget_cmd.json 后一直没人取，卡面就永远不变（2026-12-17 现场：点了暂停还是 ▶）。
              // router 会由系统真的把 App 拉到前台执行，执行完 App 自己 minimize 回桌面。
              postCardAction(this, {
                action: 'router',
                abilityName: 'EntryAbility',
                params: { 'widgetAct': this.toggleAction }
              });
            }
          })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)

        // 第二行：最近三条转写，装进白色底片（一行一句，最新在上）
        this.recentLines()

        // 第三行：今日数据胶囊，把底部那片空白填掉；每颗点了跳对应页面
        this.chips()
      }
      .width('100%')
      .height('100%')
      .padding({ left: 14, right: 14, top: 10, bottom: 10 })
      .justifyContent(FlexAlign.SpaceBetween)
      .alignItems(HorizontalAlign.Start)
    }
    .width('100%')
    .height('100%')
    .borderRadius(22)
    .clip(true)
    .backgroundColor($r('app.color.widget_bg'))
    .linearGradient({
      angle: 160,
      colors: [[$r('app.color.widget_bg'), 0.0], [$r('app.color.widget_bg2'), 1.0]]
    })
    .onClick(() => {
      // 点主体打开涛声（原版 openApp）
      postCardAction(this, {
        action: 'router',
        abilityName: 'EntryAbility'
      });
    })
  }
}

export default CaptureCard;
