/**
 * #245 多睡眠时段（对齐原版卡 208）：主“夜里”+ 可选“午睡”+ 最多 3 条自定义补觉段。
 * 复用的都是 NightWindow 的分钟口径（0..1439；start >= end 表示跨午夜；start === end 兜底全天）。
 */
import { NightWindow } from './NightWindow';

export interface NightCustomWindow {
  id: string;
  name: string;
  enabled: boolean;
  startMinute: number;
  endMinute: number;
}

export class NightSchedule {
  static readonly MAX_CUSTOM: number = 3;

  static clock(m: number): string {
    const n: number = Math.floor(m);
    const h: number = Math.floor(n / 60);
    const mm: number = n % 60;
    return `${h < 10 ? '0' : ''}${h}:${mm < 10 ? '0' : ''}${mm}`;
  }

  static label(w: NightCustomWindow): string {
    return NightWindow.label(w.startMinute, w.endMinute);
  }

  static make(index: number, now: number = 0): NightCustomWindow {
    return {
      id: `custom-${now}-${index}`,
      name: `补觉 ${index}`,
      enabled: true,
      startMinute: 8 * 60,
      endMinute: 16 * 60,
    };
  }

  static sanitize(list: NightCustomWindow[] | undefined): NightCustomWindow[] {
    const out: NightCustomWindow[] = [];
    if (list === undefined || list === null) {
      return out;
    }
    for (let i = 0; i < list.length && out.length < NightSchedule.MAX_CUSTOM; i++) {
      const w: NightCustomWindow = list[i];
      if (w === undefined || w === null) {
        continue;
      }
      out.push({
        id: w.id !== undefined && w.id !== '' ? `${w.id}` : `custom-${i}`,
        name: w.name !== undefined && w.name !== '' ? `${w.name}` : `补觉 ${i + 1}`,
        enabled: w.enabled !== false,
        startMinute: NightWindow.cleanMinute(w.startMinute, 8 * 60),
        endMinute: NightWindow.cleanMinute(w.endMinute, 16 * 60),
      });
    }
    return out;
  }

  static parse(json: string): NightCustomWindow[] {
    if (json === undefined || json === null || json === '') {
      return [];
    }
    try {
      return NightSchedule.sanitize(JSON.parse(json) as NightCustomWindow[]);
    } catch (e) {
      return [];
    }
  }

  static toJson(list: NightCustomWindow[]): string {
    return JSON.stringify(NightSchedule.sanitize(list));
  }

  /** 某一分钟是否落在任一已启用自定义时段内。 */
  static contains(list: NightCustomWindow[], minute: number): boolean {
    for (let i = 0; i < list.length; i++) {
      if (list[i].enabled && NightWindow.contains(minute, list[i].startMinute, list[i].endMinute)) {
        return true;
      }
    }
    return false;
  }

  /** 把跨午夜窗口切成至多两段 [start,end)。start===end 视为全天。 */
  private static spans(start: number, end: number): number[] {
    if (start === end) {
      return [0, 1440];
    }
    if (start < end) {
      return [start, end];
    }
    return [start, 1440, 0, end];
  }

  static overlaps(aStart: number, aEnd: number, bStart: number, bEnd: number): boolean {
    if (aStart === aEnd || bStart === bEnd) {
      return true;
    }
    const a: number[] = NightSchedule.spans(aStart, aEnd);
    const b: number[] = NightSchedule.spans(bStart, bEnd);
    for (let i = 0; i + 1 < a.length; i += 2) {
      for (let k = 0; k + 1 < b.length; k += 2) {
        if (Math.max(a[i], b[k]) < Math.min(a[i + 1], b[k + 1])) {
          return true;
        }
      }
    }
    return false;
  }

  /** 自定义时段和主夜/午睡/其他自定义段重叠的名字列表（给设置页提示用）。 */
  static conflicts(list: NightCustomWindow[], mainStart: number, mainEnd: number,
    napOn: boolean, napStart: number, napEnd: number): string[] {
    const out: string[] = [];
    for (let i = 0; i < list.length; i++) {
      const w: NightCustomWindow = list[i];
      if (!w.enabled) {
        continue;
      }
      let hit: boolean = NightSchedule.overlaps(w.startMinute, w.endMinute, mainStart, mainEnd);
      if (!hit && napOn) {
        hit = NightSchedule.overlaps(w.startMinute, w.endMinute, napStart, napEnd);
      }
      for (let k = 0; !hit && k < list.length; k++) {
        if (k !== i && list[k].enabled &&
          NightSchedule.overlaps(w.startMinute, w.endMinute, list[k].startMinute, list[k].endMinute)) {
          hit = true;
        }
      }
      if (hit) {
        out.push(w.name);
      }
    }
    return out;
  }
}
