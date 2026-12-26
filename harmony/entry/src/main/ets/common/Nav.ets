/** 统一返回：有上一页就回退；页面是冷启动根页面时回首页，绝不直接退出 App。 */
import { router } from '@kit.ArkUI';

export class Nav {
  static backOrHome(): void {
    try {
      if (Number(router.getLength()) > 1) {
        router.back();
        return;
      }
    } catch (e) {
      // getLength 异常时也走首页兜底
    }
    // #194 方案 B：首页是 MainShell（Tabs 壳）；冷启动根页面回主壳首页签。
    router.replaceUrl({ url: 'pages/MainShell' });
  }
}
