/**
 * 睡眠片段本地音频特征。
 *
 * 这些循环会逐采样/逐帧计算，最长片段还会做自相关；必须允许在 Worker 中运行，
 * 不能在 UI 线程同步调用（2026-12-20 起床收口连续 appfreeze 的根因）。
 */
export class SleepAudioDsp {
  /** 700Hz 一阶低通能量占比：鼾声/呼吸的能量都在这一侧，正常说话低得多。 */
  static lowFreqRatio(x: Float32Array): number {
    const a: number = 0.2157;
    let y: number = 0;
    let eLow: number = 0;
    let eAll: number = 0;
    for (let i = 0; i < x.length; i++) {
      const v: number = x[i];
      y += a * (v - y);
      eLow += y * y;
      eAll += v * v;
    }
    return eAll > 1e-9 ? eLow / eAll : 0;
  }

  /** 10ms RMS 包络在 0.2~2.0 秒滞后的自相关峰值；鼾声/呼吸通常高，成句说话低。 */
  static periodicityOf(x: Float32Array): number {
    const n: number = 400;
    const h: number = 160;
    if (x.length < n + h * 20) {
      return 0;
    }
    const frames: number = Math.floor((x.length - n) / h) + 1;
    const rms: number[] = [];
    for (let f = 0; f < frames; f++) {
      const off: number = f * h;
      let sum: number = 0;
      for (let i = 0; i < n; i++) {
        const v: number = x[off + i];
        sum += v * v;
      }
      rms.push(Math.sqrt(sum / n + 1e-12));
    }
    let mean: number = 0;
    for (let i = 0; i < rms.length; i++) {
      mean += rms[i];
    }
    mean = mean / rms.length;
    const c: number[] = [];
    for (let i = 0; i < rms.length; i++) {
      c.push(rms[i] - mean);
    }
    let base: number = 0;
    for (let i = 0; i < c.length; i++) {
      base += c[i] * c[i];
    }
    if (base < 1e-12) {
      return 0;
    }
    const lo: number = 20;
    const hi: number = Math.min(200, Math.floor(c.length / 2));
    let best: number = 0;
    for (let lag = lo; lag <= hi; lag++) {
      let dot: number = 0;
      for (let i = lag; i < c.length; i++) {
        dot += c[i - lag] * c[i];
      }
      const r: number = dot / base;
      if (r > best) {
        best = r;
      }
    }
    return Math.max(0, Math.min(1, best));
  }
}
