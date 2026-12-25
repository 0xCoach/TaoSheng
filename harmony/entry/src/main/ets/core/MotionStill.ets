/**
 * 夜间静止/拿起判定：原版 NightCapture 用的是加速度计，不是陀螺仪。
 * 每 200ms 采样，累计 10 秒做一次：
 *  - 平均重力方向变化（角度）
 *  - 三轴方差
 *  - 连续 1 秒高方差的最长持续时间
 * 输出 still / turn / pickup，并维护 stillSince。
 */
import { sensor } from '@kit.SensorServiceKit';

const SAMPLE_INTERVAL_NS: number = 200_000_000;
const WINDOW_MS: number = 10_000;
const STILL_ANGLE: number = 5.0;
const PICKUP_ANGLE: number = 30.0;
const STILL_VARIANCE: number = 0.02;
const PICKUP_VARIANCE: number = 0.8;
const PICKUP_HIGH_MS: number = 2_000;

export interface MotionReport {
  kind: string; // still / turn / pickup / unknown
  at: number;
  stillSince: number;
  angle: number;
  variance: number;
}

export type MotionCallback = (report: MotionReport) => void;

function angleDeg(a: number[], b: number[]): number {
  let dot: number = 0;
  let na: number = 0;
  let nb: number = 0;
  for (let i = 0; i < 3; i++) {
    dot += a[i] * b[i];
    na += a[i] * a[i];
    nb += b[i] * b[i];
  }
  const norm: number = Math.sqrt(na * nb);
  if (norm < 1e-9) {
    return 0;
  }
  const c: number = Math.max(-1, Math.min(1, dot / norm));
  return Math.acos(c) * 180 / Math.PI;
}

function varianceOf(samples: number[][], mean: number[]): number {
  if (samples.length === 0) {
    return 0;
  }
  let sum: number = 0;
  for (let i = 0; i < samples.length; i++) {
    const a: number[] = samples[i];
    for (let axis = 0; axis < 3; axis++) {
      const d: number = a[axis] - mean[axis];
      sum += d * d;
    }
  }
  return sum / samples.length;
}

function blockVariance(samples: number[][], from: number, to: number): number {
  const n: number = to - from;
  if (n <= 0) {
    return 0;
  }
  const mean: number[] = [0, 0, 0];
  for (let i = from; i < to; i++) {
    for (let axis = 0; axis < 3; axis++) {
      mean[axis] += samples[i][axis];
    }
  }
  for (let axis = 0; axis < 3; axis++) {
    mean[axis] /= n;
  }
  let sum: number = 0;
  for (let i = from; i < to; i++) {
    for (let axis = 0; axis < 3; axis++) {
      const d: number = samples[i][axis] - mean[axis];
      sum += d * d;
    }
  }
  return sum / n;
}

export class MotionStill {
  private active: boolean = false;
  private samples: number[][] = [];
  private windowStart: number = 0;
  private previousGravity: number[] | undefined = undefined;
  private stillSince: number = 0;
  private callback: MotionCallback | undefined = undefined;
  private lastError: string = '';

  private listener = (data: sensor.AccelerometerResponse): void => {
    const at: number = Date.now();
    this.samples.push([data.x, data.y, data.z]);
    if (this.windowStart === 0) {
      this.windowStart = at;
    }
    if (at - this.windowStart < WINDOW_MS) {
      return;
    }
    if (this.samples.length === 0) {
      this.windowStart = at;
      return;
    }

    const mean: number[] = [0, 0, 0];
    for (let i = 0; i < this.samples.length; i++) {
      for (let axis = 0; axis < 3; axis++) {
        mean[axis] += this.samples[i][axis];
      }
    }
    for (let axis = 0; axis < 3; axis++) {
      mean[axis] /= this.samples.length;
    }

    const variance: number = varianceOf(this.samples, mean);
    const angle: number = this.previousGravity === undefined ? 0 : angleDeg(this.previousGravity, mean);
    let run: number = 0;
    let longest: number = 0;
    for (let from = 0; from < this.samples.length; from += 5) {
      const to: number = Math.min(from + 5, this.samples.length);
      if (blockVariance(this.samples, from, to) > PICKUP_VARIANCE) {
        run += 1;
        longest = Math.max(longest, run);
      } else {
        run = 0;
      }
    }

    let kind: string = 'turn';
    if (angle > PICKUP_ANGLE || (variance > PICKUP_VARIANCE && longest * 1000 >= PICKUP_HIGH_MS)) {
      kind = 'pickup';
    } else if (angle < STILL_ANGLE && variance < STILL_VARIANCE) {
      kind = 'still';
    }

    if (kind !== 'still') {
      this.stillSince = 0;
    } else if (this.stillSince === 0) {
      this.stillSince = at;
    }
    this.previousGravity = mean;
    this.samples = [];
    this.windowStart = at;

    if (this.callback !== undefined) {
      this.callback({
        kind: kind, at: at, stillSince: this.stillSince, angle: angle, variance: variance
      });
    }
  };

  get error(): string {
    return this.lastError;
  }

  get registered(): boolean {
    return this.active;
  }

  start(callback: MotionCallback): boolean {
    if (this.active) {
      return true;
    }
    this.callback = callback;
    this.samples = [];
    this.windowStart = 0;
    this.previousGravity = undefined;
    this.stillSince = 0;
    this.lastError = '';
    try {
      sensor.on(sensor.SensorId.ACCELEROMETER, this.listener, { interval: SAMPLE_INTERVAL_NS });
      this.active = true;
      return true;
    } catch (e) {
      this.lastError = `${e}`;
      this.active = false;
      return false;
    }
  }

  stop(): void {
    if (!this.active) {
      return;
    }
    try {
      sensor.off(sensor.SensorId.ACCELEROMETER, this.listener);
    } catch (e) {
      this.lastError = `${e}`;
    }
    this.active = false;
    this.samples = [];
    this.windowStart = 0;
    this.previousGravity = undefined;
    this.stillSince = 0;
  }
}
