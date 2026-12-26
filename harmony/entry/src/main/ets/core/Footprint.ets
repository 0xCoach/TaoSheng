/**
 * 每日足迹报告：对齐原版 FootprintReports。
 * 只读本机位置数据，不联网；生成给人看的正文和给 Agent 的结构化 JSON。
 */
import { common } from '@kit.AbilityKit';
import { LocationStore, LocDay, Stay, TimeSpan } from './LocationStore';

const MINUTE_MS: number = 60 * 1000;
const DOW: string[] = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function iso(ms: number): string {
  return new Date(ms).toISOString();
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function dur(ms: number): string {
  const minutes: number = Math.floor(ms / MINUTE_MS);
  if (minutes < 60) {
    return `${minutes} 分钟`;
  }
  const h: number = Math.floor(minutes / 60);
  const m: number = minutes % 60;
  return m === 0 ? `${h} 小时` : `${h} 小时 ${m} 分`;
}

function dateLabel(day: string): string {
  const p: string[] = day.split('-');
  if (p.length !== 3) {
    return day;
  }
  const d: Date = new Date(Number(p[0]), Number(p[1]) - 1, Number(p[2]));
  return `${Number(p[1])}月${Number(p[2])}日 ${DOW[d.getDay()]}`;
}

function dayStartOf(day: string): number {
  const p: string[] = day.split('-');
  return new Date(Number(p[0]), Number(p[1]) - 1, Number(p[2]), 0, 0, 0).getTime();
}

export interface Footprint {
  day: string;
  title: string;
  body: string;
  json: string;
}

export class FootprintBuilder {
  /** 当天没有定位点返回 undefined；不生成空报告。 */
  static build(ctx: common.Context, day: string, now: number = Date.now()): Footprint | undefined {
    const d: LocDay = LocationStore.loadDay(ctx, day);
    if (d.points.length === 0) {
      return undefined;
    }
    const dayStart: number = dayStartOf(day);
    const dayEnd: number = dayStart + 24 * 60 * MINUTE_MS;
    const to: number = Math.min(now, dayEnd);
    const spans: TimeSpan[] = LocationStore.timeline(day, d, to);
    const title: string = `今日足迹 · ${dateLabel(day)}`;
    let body: string = `在家 ${dur(d.homeMs)} · 外出 ${dur(d.outMs)} · 移动 ${(d.distanceM / 1000).toFixed(1)} km\n\n`;
    if (d.stays.length === 0) {
      body += '还没有停留够 10 分钟的地方。\n';
    }
    for (let i = 0; i < d.stays.length; i++) {
      const s: Stay = d.stays[i];
      const name: string = s.name !== '' ? s.name : `${s.lat.toFixed(5)}, ${s.lng.toFixed(5)}`;
      const label: string = s.home ? (name === '家' ? '家' : `家 · ${name}`) : name;
      body += `${clock(s.start)}–${clock(s.end)} ${label}（${dur(s.end - s.start)}）\n`;
    }
    const gaps: string[] = [];
    for (let i = 0; i < spans.length; i++) {
      const sp: TimeSpan = spans[i];
      if (sp.kind === 'gap' && sp.start > dayStart && sp.end - sp.start >= 60 * MINUTE_MS) {
        gaps.push(`${clock(sp.start)}–${clock(sp.end)}`);
      }
    }
    if (gaps.length > 0) {
      body += `\n没有记录：${gaps.join('、')}\n`;
    }
    body += `\n共 ${d.points.length} 个定位点`;
    const stays: string[] = [];
    for (let i = 0; i < d.stays.length; i++) {
      const s: Stay = d.stays[i];
      const name: string = s.name !== '' ? s.name : `${s.lat.toFixed(5)}, ${s.lng.toFixed(5)}`;
      const label: string = s.home ? (name === '家' ? '家' : `家 · ${name}`) : name;
      stays.push(JSON.stringify({
        start: iso(s.start), end: iso(s.end), minutes: Math.floor((s.end - s.start) / MINUTE_MS),
        name: label, address: null, placeSource: null, home: s.home, lat: s.lat, lng: s.lng, accuracyMeters: 0,
      }));
    }
    const steps: string[] = [];
    for (let i = 0; i < spans.length; i++) {
      const sp: TimeSpan = spans[i];
      const kind: string = sp.kind === 'stay' ? 'stay' : (sp.kind === 'move' ? 'move' : 'no_record');
      steps.push(JSON.stringify({ start: iso(sp.start), end: iso(sp.end), kind: kind }));
    }
    const fixes: string[] = [];
    for (let i = 0; i < d.points.length; i++) {
      const p = d.points[i];
      fixes.push(JSON.stringify({ at: iso(p.t), lat: p.lat, lng: p.lng, accuracy: Math.round(p.acc) }));
    }
    const json: string = `{"date":${JSON.stringify(day)},"timezone":${JSON.stringify('Asia/Shanghai')},` +
      `"homeMinutes":${Math.floor(d.homeMs / MINUTE_MS)},` +
      `"awayMinutes":${Math.floor(d.outMs / MINUTE_MS)},"distanceMeters":${Math.round(d.distanceM)},` +
      `"stays":[${stays.join(',')}],"spans":[${steps.join(',')}],"points":[${fixes.join(',')}]}`;
    return { day: day, title: title, body: body, json: json };
  }

  static markdown(fp: Footprint): string {
    return `# ${fp.title}\n\n${fp.body}\n`;
  }
}
