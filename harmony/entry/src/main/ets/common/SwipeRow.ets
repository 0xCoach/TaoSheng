/**
 * 列表行横向手势包装（对齐原版 TodayScreen.SwipeRow）。
 *  - 左滑过 36vp：执行 onLeft（首页时间线为「★ 标重点 / 取消重点」，松手即生效）
 *  - 左滑过行宽 25% 且开启第二段：执行 onSecond（首页时间线为「存待办」）
 *  - 右滑过 72vp：第一次只进入待删态（浅红 + 提示「再右滑一次删除」，3 秒自动复位），
 *    3 秒内再次右滑才执行 onRightSecond
 */
import { AppColors } from './AppUi';

@Component
export struct SwipeRow {
  @Builder
  emptyContent() {
  }

  @BuilderParam content: () => void = this.emptyContent;
  @Prop leftLabel: string = '';
  @Prop secondLabel: string = '';
  @Prop leftKind: string = 'primary';
  @Prop leftEnabled: boolean = true;
  @Prop secondEnabled: boolean = false;
  @Prop rightEnabled: boolean = true;
  /** 行内容卡片底色：card 默认卡片色；soft 已完成等弱化底色。滑动/待删时由组件统一接管。 */
  @Prop surface: string = 'card';
  @Prop radiusTop: number = 16;
  @Prop radiusBottom: number = 16;
  onLeft: () => void = () => {};
  onSecond: () => void = () => {};
  onRightArmed: () => void = () => {};
  onRightSecond: () => void = () => {};

  @State dx: number = 0;
  @State dragging: boolean = false;
  @State armed: boolean = false;
  private rowW: number = 320;
  private armedOff: number = -1;
  private moved: boolean = false;

  aboutToDisappear(): void {
    if (this.armedOff >= 0) {
      clearTimeout(this.armedOff);
      this.armedOff = -1;
    }
  }

  private resetArm(): void {
    if (this.armedOff >= 0) {
      clearTimeout(this.armedOff);
      this.armedOff = -1;
    }
    this.armed = false;
  }

  private onEnd(): void {
    const d: number = this.dx;
    const w: number = this.rowW;
    this.dragging = false;
    if (d < -36 && this.leftEnabled) {
      if (this.secondEnabled && d < -w * 0.25) {
        this.dx = 0;
        this.onSecond();
      } else {
        this.dx = 0;
        this.onLeft();
      }
      return;
    }
    if (d > 72 && this.rightEnabled) {
      this.dx = 0;
      if (this.armed) {
        this.resetArm();
        this.onRightSecond();
      } else {
        this.armed = true;
        this.onRightArmed();
        this.armedOff = setTimeout(() => {
          this.armed = false;
          this.armedOff = -1;
        }, 3000);
      }
      return;
    }
    try {
      animateTo({ duration: 160, curve: Curve.EaseOut }, () => {
        this.dx = 0;
      });
    } catch (e) {
      this.dx = 0;
    }
  }

  build() {
    Stack({ alignContent: this.dx < 0 ? Alignment.End : (this.dx > 0 ? Alignment.Start : Alignment.Center) }) {
      // 动作文字：不做全高背景层（height:'100%' 会撑高 Stack/Scroll 形成整屏色块），
      // 颜色铺在 Stack 自身，行高只由内容 Column 决定；内容层不透明，只露出被拖开的一侧。
      if (this.dx < 0) {
        Text(((-this.dx) > 36 ? '松手' : '') + ((-this.dx) > this.rowW * 0.25 && this.secondEnabled ? this.secondLabel : this.leftLabel))
          .fontSize(13).fontWeight(FontWeight.Medium).maxLines(1)
          .fontColor(this.leftKind === 'primary' && !((-this.dx) > this.rowW * 0.25 && this.secondEnabled) ? AppColors.onAccent : '#FFFFFF')
          .padding({ left: 24, right: 24 })
      } else if (this.dx > 0) {
        Text(this.armed ? '删除' : '标记删除')
          .fontSize(13).fontWeight(FontWeight.Medium).fontColor('#FFFFFF').maxLines(1)
          .padding({ left: 24 })
      }
      Column() {
        this.content()
      }
      .width('100%')
      .backgroundColor(this.armed ? AppColors.dangerTint
        : (this.surface === 'soft' ? AppColors.cardSoft : AppColors.card))
      .translate({ x: this.dx })
      .priorityGesture(
        PanGesture({ fingers: 1, direction: PanDirection.Horizontal, distance: 8 })
          .onActionStart(() => {
            this.dragging = true;
            this.moved = false;
          })
          .onActionUpdate((e: GestureEvent) => {
            let d: number = e.offsetX;
            if (d > 96) {
              d = 96;
            }
            if (d < -140) {
              d = -140;
            }
            if (Math.abs(d) > 4) {
              this.moved = true;
            }
            this.dx = d;
          })
          .onActionEnd(() => {
            this.onEnd();
          })
          .onActionCancel(() => {
            this.dragging = false;
            try {
              animateTo({ duration: 160, curve: Curve.EaseOut }, () => {
                this.dx = 0;
              });
            } catch (e) {
              this.dx = 0;
            }
          })
      )
    }
    .width('100%')
    .backgroundColor(this.dx < 0
      ? ((-this.dx) > this.rowW * 0.25 && this.secondEnabled ? AppColors.success :
        (this.leftKind === 'danger' ? AppColors.danger
          : (this.leftKind === 'success' ? AppColors.success : AppColors.primary)))
      : (this.dx > 0 ? AppColors.danger : Color.Transparent))
    .borderRadius({
      topLeft: this.radiusTop,
      topRight: this.radiusTop,
      bottomLeft: this.radiusBottom,
      bottomRight: this.radiusBottom
    })
    .clip(true)
    .onAreaChange((o: Area, n: Area) => {
      const w: number = Number(n.width);
      if (w > 0) {
        this.rowW = w;
      }
    })
  }
}
