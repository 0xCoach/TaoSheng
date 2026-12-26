/**
 * 主线程协作让出（#263）。
 *
 * 第一性原理：ArkTS 的 UI 线程与业务 JS 是同一个事件循环，任何一段连续占用超过 ~100ms 就掉帧，
 * 超过 6s 直接被系统按 THREAD_BLOCK_6S 杀掉（#262 已经踩过一次）。同步的“统计/拷贝/哈希”代码
 * 一次性跑完，等于把渲染和手势全堵在身后。
 *
 * 做法：把长循环切成 ≤8ms 的时间片，片与片之间用 setTimeout(0) 把事件循环还给渲染/输入；
 * 数据结果、调用顺序与同步写法完全一致，只改变“什么时候让出一帧”。
 */
export const COOP_SLICE_MS: number = 8;

export function coopTick(): Promise<void> {
  return new Promise<void>((resolve: () => void) => {
    setTimeout(() => {
      resolve();
    }, 0);
  });
}

/** 时间片计数器：循环里每处理一项调一次 step()，超出一片才真的 await（不超时只是一次 Date.now）。 */
export class Slicer {
  private sliceStart: number = Date.now();
  /** 实际让出次数（仅用于日志观测）。 */
  yields: number = 0;

  async step(): Promise<void> {
    if (Date.now() - this.sliceStart >= COOP_SLICE_MS) {
      this.yields++;
      await coopTick();
      this.sliceStart = Date.now();
    }
  }

  /** 强制让一片（例如进入重活前，先把“正在处理…”这一帧画出来）。 */
  async yieldNow(): Promise<void> {
    this.yields++;
    await coopTick();
    this.sliceStart = Date.now();
  }
}
