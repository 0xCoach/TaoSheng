/**
 * 位置足迹独立页（仅保留给问问/深链等旧入口使用）。
 * 设置 → 位置足迹二级页已直接内嵌 LocationFootprintView，不再经“查看”跳到本页；
 * 内容与设置二级页共用同一组件，避免两处设置项重复与分叉。
 */
import { router } from '@kit.ArkUI';
import { AppColors, AppHeader, AppMetrics } from '../common/AppUi';
import { LocationFootprintView } from './LocationFootprintView';

@Entry
@Component
struct LocationPage {
  /** 返回：正常从设置进入时回退；如果位置页是冷启动的根页面，直接回首页，避免退出 App。 */
  private goBack(): void {
    try {
      if (Number(router.getLength()) > 1) {
        router.back();
      } else {
        router.replaceUrl({ url: 'pages/MainShell' });
      }
    } catch (e) {
      router.replaceUrl({ url: 'pages/MainShell' });
    }
  }

  onBackPress(): boolean {
    this.goBack();
    return true;
  }

  build() {
    Column({ space: 10 }) {
      AppHeader({
        title: '位置足迹',
        subtitle: '当天去了哪儿，整理时告诉模型',
        back: true,
        onBack: () => {
          this.goBack();
        }
      })
      Scroll() {
        LocationFootprintView()
      }
      .layoutWeight(1)
      .width('100%')
      .align(Alignment.TopStart)
      .scrollBar(BarState.Auto)
    }
    .padding(AppMetrics.pagePadding)
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }
}
