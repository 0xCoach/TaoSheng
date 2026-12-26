/**
 * 桌面小组件卡面（「今日待办」）—— 2026-12-17 用户提的第二张卡，2*2 方卡。
 *
 * 为什么要这张卡：横条卡是「录音控制」，但桌面第二个位置用户想放「今天还要干什么」。
 * 手机桌面空间很贵，所以这张只做两件事，不做成第二个 App：
 * 1. 看：还剩几条、前三条是什么（字段全部由 core/Widget.ets 算好，卡片里不判断）；
 * 2. 加：右上角 ＋ 直接跳待办页并展开新增（与原版桌面快捷方式 QuickTodoActivity 同义）。
 *
 * 视觉（2026-12-17 第二轮）：与横条卡同一套暖色纸感（渐变底 + 右上柔光），
 * 每条待办带一个小方块前缀，底部一行汇总（逾期 / 待确认）把下半截填满。
 */
let storage: LocalStorage = new LocalStorage();

@Entry(storage)
@Component
struct TodoCard {
  @LocalStorageProp('title') title: string = '今日待办';
  @LocalStorageProp('open') open: number = 0;
  @LocalStorageProp('done') done: number = 0;
  @LocalStorageProp('total') total: number = 0;
  @LocalStorageProp('pending') pending: number = 0;
  @LocalStorageProp('l1') l1: string = '';
  @LocalStorageProp('l2') l2: string = '';
  @LocalStorageProp('l3') l3: string = '';
  @LocalStorageProp('l4') l4: string = '';
  @LocalStorageProp('l5') l5: string = '';
  @LocalStorageProp('more') more: string = '';
  @LocalStorageProp('foot') foot: string = '';
  @LocalStorageProp('empty') empty: string = '还没有待办，点 ＋ 加一条';

  /** 一条待办的内容部分（数据层用 | 分隔日期与内容时兼容旧格式；现在只有内容）。 */
  private bodyOf(text: string): string {
    const p: string[] = text.split('|');
    return p.length > 1 ? p[1] : text;
  }

  /**
   * 五行待办（小方块 + 内容）。
   *
   * 必须写成**无参** @Builder 并在里面直接读 this.lX：带参 @Builder 的参数是值传递、
   * 只在构建时求值一次，卡面数据后续 updateForm 进来不会重画
   * —— 2026-12-17 现场横条卡「点暂停后按钮一直停在 ▶」就是同一个坑。
   */
  @Builder
  lines() {
    Column() {
      if (this.l1 !== '') {
        Row() {
          Row()
            .width(5)
            .height(5)
            .borderRadius(2)
            .backgroundColor($r('app.color.widget_dot'))
            .opacity(0.75)
            .flexShrink(0)
            .margin({ top: 5, right: 6 })
          Text(this.bodyOf(this.l1))
            .fontSize(12)
            .lineHeight(17)
            .fontColor($r('app.color.widget_text'))
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
        }
        .width('100%')
        .alignItems(VerticalAlign.Top)
      }
      if (this.l2 !== '') {
        Row() {
          Row()
            .width(5)
            .height(5)
            .borderRadius(2)
            .backgroundColor($r('app.color.widget_dot'))
            .opacity(0.75)
            .flexShrink(0)
            .margin({ top: 5, right: 6 })
          Text(this.bodyOf(this.l2))
            .fontSize(12)
            .lineHeight(17)
            .fontColor($r('app.color.widget_text'))
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
        }
        .width('100%')
        .alignItems(VerticalAlign.Top)
      }
      if (this.l3 !== '') {
        Row() {
          Row()
            .width(5)
            .height(5)
            .borderRadius(2)
            .backgroundColor($r('app.color.widget_dot'))
            .opacity(0.75)
            .flexShrink(0)
            .margin({ top: 5, right: 6 })
          Text(this.bodyOf(this.l3))
            .fontSize(12)
            .lineHeight(17)
            .fontColor($r('app.color.widget_text'))
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
        }
        .width('100%')
        .alignItems(VerticalAlign.Top)
      }
      if (this.l4 !== '') {
        Row() {
          Row()
            .width(5)
            .height(5)
            .borderRadius(2)
            .backgroundColor($r('app.color.widget_dot'))
            .opacity(0.75)
            .flexShrink(0)
            .margin({ top: 5, right: 6 })
          Text(this.bodyOf(this.l4))
            .fontSize(12)
            .lineHeight(17)
            .fontColor($r('app.color.widget_text'))
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
        }
        .width('100%')
        .alignItems(VerticalAlign.Top)
      }
      if (this.l5 !== '') {
        Row() {
          Row()
            .width(5)
            .height(5)
            .borderRadius(2)
            .backgroundColor($r('app.color.widget_dot'))
            .opacity(0.75)
            .flexShrink(0)
            .margin({ top: 5, right: 6 })
          Text(this.bodyOf(this.l5))
            .fontSize(12)
            .lineHeight(17)
            .fontColor($r('app.color.widget_text'))
            .maxLines(1)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
            .layoutWeight(1)
        }
        .width('100%')
        .alignItems(VerticalAlign.Top)
      }
      if (this.more !== '') {
        Text(this.more)
          .fontSize(9)
          .fontColor($r('app.color.widget_accent'))
          .maxLines(1)
          .width('100%')
          .margin({ left: 12 })
      }
    }
    .width('100%')
    .layoutWeight(1)
    .alignItems(HorizontalAlign.Start)
    .justifyContent(FlexAlign.SpaceEvenly)
    .padding({ top: 4, bottom: 4 })
  }

  build() {
    Stack({ alignContent: Alignment.TopStart }) {
      // 右上角橙色柔光，与横条卡同一套光感
      Row()
        .width(150)
        .height(150)
        .borderRadius(75)
        .backgroundColor($r('app.color.widget_glow'))
        .opacity(0.22)
        .position({ x: '46%', y: -70 })

      Column() {
        // 标题行：今天几条 + ＋
        Row() {
          Column() {
            Text(this.title)
              .fontSize(13)
              .fontWeight(FontWeight.Bold)
              .fontColor($r('app.color.widget_text'))
              .maxLines(1)
              .textOverflow({ overflow: TextOverflow.Ellipsis })
              .width('100%')
            // 副标题：今天还要处理几件（今天到期 + 逾期）；没有就清空了
            Text(this.open > 0 ? `今天还有 ${this.open} 件` : '清空了')
              .fontSize(9)
              .fontColor($r('app.color.widget_sub'))
              .maxLines(1)
              .width('100%')
              .margin({ top: 1 })
          }
          .layoutWeight(1)
          .alignItems(HorizontalAlign.Start)

          // 今天完成进度「3/5」：比单看"还剩几条"更能看出今天推到哪了
          if (this.total > 0) {
            Column() {
              Text(`${this.done}/${this.total}`)
                .fontSize(12)
                .fontWeight(FontWeight.Bold)
                .fontColor($r('app.color.widget_accent'))
              Text('今天')
                .fontSize(8)
                .fontColor($r('app.color.widget_sub'))
                .margin({ top: 1 })
            }
            .flexShrink(0)
            .alignItems(HorizontalAlign.Center)
            .margin({ left: 4 })
          }

          // ＋ 加待办：跳到待办页并展开新增（与横条卡上的 ＋ 同一条路径）
          Row() {
            Text('＋')
              .fontSize(15)
              .fontColor($r('app.color.widget_icon'))
          }
          .width(26)
          .height(26)
          .borderRadius(13)
          .backgroundColor($r('app.color.widget_icon_bg'))
          .border({ width: 1, color: $r('app.color.widget_line') })
          .justifyContent(FlexAlign.Center)
          .alignItems(VerticalAlign.Center)
          .flexShrink(0)
          .margin({ left: 6 })
          .onClick(() => {
            postCardAction(this, {
              action: 'router',
              abilityName: 'EntryAbility',
              params: { 'widgetPage': 'memoryAdd' }
            });
          })
        }
        .width('100%')
        .alignItems(VerticalAlign.Center)

        // 细横线：把「标题」和「内容」分开，卡片层次立刻出来
        Row()
          .width('100%')
          .height(1)
          .backgroundColor($r('app.color.widget_line'))
          .margin({ top: 7 })

        // 待办三条：中间这块吃掉剩余高度，三条均分（2*2 卡很小，不能把空白留成一整片）
        if (this.l1 === '' && this.l2 === '' && this.l3 === '') {
          Text(this.empty)
            .fontSize(11)
            .lineHeight(16)
            .fontColor($r('app.color.widget_sub'))
            .maxLines(3)
            .width('100%')
            .layoutWeight(1)
            .margin({ top: 8 })
        } else {
          this.lines()
        }

        // 底部汇总：逾期 / 待确认，把方卡底部填满
        if (this.foot !== '') {
          Row() {
            Row()
              .width('100%')
              .height(1)
              .backgroundColor($r('app.color.widget_line'))
              .margin({ top: 7, bottom: 5 })
          }
          Text(this.foot)
            .fontSize(9)
            .fontColor($r('app.color.widget_sub'))
            .maxLines(1)
            .width('100%')
        }
      }
      .width('100%')
      .height('100%')
      .padding({ left: 12, right: 12, top: 11, bottom: 9 })
      .alignItems(HorizontalAlign.Start)
      .justifyContent(FlexAlign.Start)
    }
    .width('100%')
    .height('100%')
    .borderRadius(22)
    .clip(true)
    .backgroundColor($r('app.color.widget_bg'))
    .linearGradient({
      angle: 165,
      colors: [[$r('app.color.widget_bg'), 0.0], [$r('app.color.widget_bg2'), 1.0]]
    })
    .onClick(() => {
      // 点空白处只打开待办页，不自动展开新增（要加待办点右上角 ＋）
      postCardAction(this, {
        action: 'router',
        abilityName: 'EntryAbility',
        params: { 'widgetPage': 'memory' }
      });
    })
  }
}

export default TodoCard;
