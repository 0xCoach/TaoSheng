/**
 * B7：UIAbility 与页面之间的轻量状态桥。
 *
 * 只保存「启动锚点 / 前后台状态 / 状态监听器」，不持有 Context、不碰音频与 worker。
 * 心跳与推理计数在 worker 线程内维护（worker 是独立线程，跨线程不能共享静态变量），
 * 所以这里只负责把 onForeground/onBackground 的变化转发给页面，再由页面 postMessage 给 worker。
 */
export type B7StateCallback = (state: string) => void;

export class B7Link {
  /** Ability.onCreate 的设备墙钟毫秒，所有 t_rel_s 以此为 0 点 */
  static startTs: number = 0;
  /** foreground | background，由 Ability 生命周期钩子更新 */
  static state: string = 'foreground';
  /** 页面注册的转发器（把状态变化送给 worker） */
  static listener: B7StateCallback | undefined = undefined;

  static setState(s: string): void {
    B7Link.state = s;
    const cb: B7StateCallback | undefined = B7Link.listener;
    if (cb !== undefined) {
      cb(s);
    }
  }
}
