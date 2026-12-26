/**
 * #245 推送里的“昨晚”（对齐原版 NightThreads.build）：
 * 一天的线索/每日文档开头写昨晚的睡眠摘要与记梦，只推文字，不上传录音。
 * 夜晚算醒来的那一天；开关关掉时返回空串。
 */
import { common } from '@kit.AbilityKit';
import { SleepSession, SleepStore, sleepDay } from './SleepStore';
import { NightPoint, NightTrend } from './NightTrend';
import { AppFlags } from './Settings';

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function dur(ms: number): string {
  const m: number = Math.max(0, Math.floor(ms / 60000));
  return m >= 60 ? `${Math.floor(m / 60)}小时${m % 60}分` : `${m}分`;
}

export class NightThread {
  /** 这一天醒来的夜里主会话（同一天有午睡时取最长的一段，避免把午睡当昨晚）。 */
  static sessionForDay(ctx: common.Context, day: string): SleepSession | undefined {
    const list: SleepSession[] = SleepStore.list(ctx);
    let best: SleepSession | undefined = undefined;
    let bestDur: number = 0;
    for (let i = 0; i < list.length; i++) {
      const s: SleepSession = list[i];
      if (s.state === 'recording' || s.state === 'ending' || s.state === 'error') {
        continue;
      }
      if (sleepDay(s.endMs) !== day && sleepDay(s.startMs) !== day) {
        continue;
      }
      const d: number = Math.max(0, s.endMs - s.startMs);
      if (best === undefined || d > bestDur) {
        best = s;
        bestDur = d;
      }
    }
    return best;
  }

  static forDay(ctx: common.Context, day: string): string {
    if (!AppFlags.nightIncludeInPush) {
      return '';
    }
    let point: NightPoint | undefined = undefined;
    const points: NightPoint[] = NightTrend.load(ctx);
    for (let i = 0; i < points.length; i++) {
      if (points[i].day === day) {
        point = points[i];
        break;
      }
    }
    if (point === undefined || point.wakeMs <= 0 || point.onsetMs <= 0) {
      return '';
    }
    const s: SleepSession | undefined = NightThread.sessionForDay(ctx, day);
    const lines: string[] = [];
    lines.push('## 昨晚');
    lines.push('本节时间为 UTC+8');
    lines.push(`- 上床 ${clock(point.bedMs)} · ${point.onsetEstimated ? '约 ' : ''}${clock(point.onsetMs)} 入睡 · ` +
      `${point.wakeEstimated ? '约 ' : ''}${clock(point.wakeMs)} 起床 · 睡了约 ${dur(point.sleepMs)}` +
      `（醒了 ${point.awakeCount} 次，共 ${dur(point.awakeMs)}）`);
    const snoreLabel: string = AppFlags.nightSharedRoom ? '卧室里的疑似鼾声' : '疑似鼾声';
    const coughLabel: string = AppFlags.nightSharedRoom ? '卧室里的疑似咳嗽/清嗓' : '疑似咳嗽/清嗓';
    let stat: string = `${snoreLabel} ${dur(point.snoreMs)} · ${coughLabel} ${point.cough} 次 · 夜间人声 ${point.talk} 段`;
    if (point.breaks > 0) {
      stat += ` · 鼾声中断 ${point.breaks} 次`;
    }
    lines.push(`- ${stat}`);
    if (s !== undefined && s.dreams !== undefined) {
      for (let i = 0; i < s.dreams.length; i++) {
        const text: string = `${s.dreams[i].text}`.replace(/\n/g, ' ').trim();
        if (text !== '') {
          lines.push(`- 梦：${text}`);
        }
      }
    }
    lines.push(`- 可信度：${point.valid ? '这夜记录完整' : '仅供参考'}（由手机自动统计，不是医疗检查）`);
    return lines.join('\n');
  }
}
