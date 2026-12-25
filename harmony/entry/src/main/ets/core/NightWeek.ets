/**
 * N5 夜里周报：按自然周（周一起）汇总，够 3 晚有效记录才出稿，写本地并推坚果云。
 *
 * 对齐原版 NightWeeks：周一算一周；一周里有正在录的夜就等下周再出；
 * 有效夜不足 3 晚不出稿（样本太少，任何“变化”都是噪声）。
 * 原版用 onset（真正入睡）算作息离散度，我们目前只有会话起止，
 * 所以写“上床时间”的离散度，不把上床说成入睡。
 */
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { NightPoint } from './NightTrend';
import { Nutstore, PutResult } from './Nutstore';
import { SleepSession, SleepStore } from './SleepStore';
import { AppFlags } from './Settings';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

/** 对齐原版 NightRules.duration。 */
function nightDur(ms: number): string {
  const m: number = Math.max(0, Math.floor(ms / 60000));
  return m >= 60 ? `${Math.floor(m / 60)} 小时 ${m % 60} 分` : `${m} 分`;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayOf(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  // 表格里 9:21 和 11:34 混排会歪一列，统一补零。
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function dur(ms: number): string {
  const m: number = Math.max(0, Math.floor(ms / 60000));
  return m >= 60 ? `${Math.floor(m / 60)}小时${m % 60}分` : `${m}分`;
}

export interface NightWeekReport {
  /** 2026-W50 */
  label: string;
  /** 周一 0 点毫秒。 */
  startMs: number;
  endMs: number;
  nights: number;
  avgSleepMs: number;
  snoreMs: number;
  cough: number;
  talk: number;
  awake: number;
  /** 与失眠无关的一条“发现”，没有就空。 */
  finding: string;
  suggestion: string;
  /** Markdown 全文。 */
  md: string;
  at: number;
}

export class NightWeek {
  static monday(ms: number): number {
    const d: Date = new Date(ms);
    d.setHours(0, 0, 0, 0);
    const dow: number = (d.getDay() + 6) % 7;
    return d.getTime() - dow * 86400000;
  }

  static labelOf(mondayMs: number): string {
    const d: Date = new Date(mondayMs);
    const year: number = new Date(mondayMs + 3 * 86400000).getFullYear();
    const jan4: number = new Date(year, 0, 4).getTime();
    const firstMonday: number = NightWeek.monday(jan4);
    const week: number = Math.floor((mondayMs - firstMonday) / (7 * 86400000)) + 1;
    return `${year}-W${pad2(week)}`;
  }

  /** “有效夜/总夜”两个数，给日志和卡片说明复用同一口径。 */
  static nightsIn(points: NightPoint[], mondayMs: number): string {
    const endMs: number = mondayMs + 7 * 86400000;
    let total: number = 0;
    let valid: number = 0;
    for (let i = 0; i < points.length; i++) {
      if (points[i].dayMs >= mondayMs && points[i].dayMs < endMs) {
        total++;
        if (points[i].valid) {
          valid++;
        }
      }
    }
    return `${total}/${valid}`;
  }

  /** 一周的稿：有效夜 <3 返回 undefined。 */
  static build(points: NightPoint[], mondayMs: number): NightWeekReport | undefined {
    const endMs: number = mondayMs + 7 * 86400000;
    const inWeek: NightPoint[] = [];
    for (let i = 0; i < points.length; i++) {
      if (points[i].dayMs >= mondayMs && points[i].dayMs < endMs) {
        inWeek.push(points[i]);
      }
    }
    const valid: NightPoint[] = [];
    let cough: number = 0;
    let talk: number = 0;
    let awake: number = 0;
    let snore: number = 0;
    let breaks: number = 0;
    let gapMs: number = 0;
    let turns: number = 0;
    for (let i = 0; i < inWeek.length; i++) {
      const p: NightPoint = inWeek[i];
      cough += p.cough;
      talk += p.talk;
      awake += p.awakeCount;
      snore += p.snoreMs;
      breaks += p.breaks;
      gapMs += p.gapMs;
      turns += p.turns;
      if (p.valid) {
        valid.push(p);
      }
    }
    if (valid.length < 3) {
      return undefined;
    }
    let sleepSum: number = 0;
    const beds: number[] = [];
    for (let i = 0; i < valid.length; i++) {
      sleepSum += valid[i].sleepMs;
      const d: Date = new Date(valid[i].bedMs);
      let m: number = d.getHours() * 60 + d.getMinutes();
      if (m < 12 * 60) {
        m += 24 * 60;
      }
      beds.push(m);
    }
    const avgSleep: number = Math.round(sleepSum / valid.length);
    let mean: number = 0;
    for (let i = 0; i < beds.length; i++) {
      mean += beds[i];
    }
    mean = mean / beds.length;
    let varSum: number = 0;
    for (let i = 0; i < beds.length; i++) {
      varSum += (beds[i] - mean) * (beds[i] - mean);
    }
    const spread: number = Math.round(Math.sqrt(varSum / beds.length));

    // 对比前四周：只有对方也够 3 晚才敢说“变化”
    const prevFrom: number = mondayMs - 28 * 86400000;
    let prevSum: number = 0;
    let prevN: number = 0;
    for (let i = 0; i < points.length; i++) {
      const p: NightPoint = points[i];
      if (p.dayMs >= prevFrom && p.dayMs < mondayMs && p.valid) {
        prevSum += p.sleepMs;
        prevN++;
      }
    }
    let finding: string = '';
    if (prevN >= 3) {
      const diff: number = avgSleep - Math.round(prevSum / prevN);
      if (Math.abs(diff) >= 10 * 60000) {
        finding = `本周平均睡眠比前四周${diff > 0 ? '多' : '少'} ${Math.abs(Math.round(diff / 60000))} 分钟（可能存在变化）`;
      }
    }
    if (finding === '') {
      finding = `本周记录了 ${valid.length} 晚，暂未发现明显变化。`;
    }
    const perNight: number = snore / valid.length;
    const suggestion: string = perNight >= 10 * 60000 ?
      '可以试试侧睡一周，醒来后在报告里标一下，再看鼾声有没有少。' :
      '可以试试提前放下手机，观察一周的上床时间。';

    const lines: string[] = [];
    lines.push(`# 夜里周报 · ${dayOf(mondayMs)}`);
    lines.push('');
    lines.push('仅供参考，不是医疗检查结果。');
    lines.push('');
    lines.push('| 日期 | 上床 | 约入睡 | 起床 | 约睡眠 |');
    lines.push('|---|---|---|---|---|');
    for (let i = 0; i < valid.length; i++) {
      const p: NightPoint = valid[i];
      lines.push(`| ${p.day} | ${clock(p.bedMs)} | ${p.onsetEstimated ? '约 ' : ''}${clock(p.onsetMs)} | ` +
        `${p.wakeEstimated ? '约 ' : ''}${clock(p.wakeMs)} | ${nightDur(p.sleepMs)} |`);
    }
    lines.push('');
    lines.push(`平均睡眠 ${nightDur(avgSleep)}；入睡时间前后差不多 ${spread} 分钟（标准差）。`);
    lines.push(`疑似鼾声总计 ${nightDur(snore)}，每晚平均 ${nightDur(Math.round(perNight))}。`);
    lines.push(`疑似咳嗽/清嗓 ${cough} 次，夜间人声 ${talk} 段，醒来 ${awake} 次。`);
    lines.push('');
    lines.push(`一个发现：${finding}`);
    lines.push('');
    lines.push(`试试看：${suggestion}`);

    return {
      label: NightWeek.labelOf(mondayMs),
      startMs: mondayMs,
      endMs: endMs,
      nights: valid.length,
      avgSleepMs: avgSleep,
      snoreMs: snore,
      cough: cough,
      talk: talk,
      awake: awake,
      finding: finding,
      suggestion: suggestion,
      md: lines.join('\n'),
      at: Date.now(),
    };
  }

  static dir(ctx: common.Context): string {
    const d: string = `${ctx.filesDir}/weekly`;
    if (!fileIo.accessSync(d)) {
      fileIo.mkdirSync(d, true);
    }
    return d;
  }

  static path(ctx: common.Context, label: string): string {
    return `${NightWeek.dir(ctx)}/${label}.json`;
  }

  static save(ctx: common.Context, r: NightWeekReport): void {
    try {
      const f: fileIo.File = fileIo.openSync(NightWeek.path(ctx, r.label),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(r));
      fileIo.closeSync(f);
      // 同时留一份纯 Markdown，方便直接拷出去
      const mf: fileIo.File = fileIo.openSync(`${NightWeek.dir(ctx)}/${r.label}.md`,
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(mf.fd, r.md);
      fileIo.closeSync(mf);
      log('night_week_save', `${r.label}:${r.nights}n`);
    } catch (e) {
      log('night_week_save_error', `${e}`);
    }
  }

  static list(ctx: common.Context): NightWeekReport[] {
    const out: NightWeekReport[] = [];
    try {
      const names: string[] = fileIo.listFileSync(NightWeek.dir(ctx));
      for (let i = 0; i < names.length; i++) {
        if (!names[i].endsWith('.json')) {
          continue;
        }
        const p: string = `${NightWeek.dir(ctx)}/${names[i]}`;
        const st = fileIo.statSync(p);
        const buf: ArrayBuffer = new ArrayBuffer(st.size);
        const f: fileIo.File = fileIo.openSync(p, fileIo.OpenMode.READ_ONLY);
        fileIo.readSync(f.fd, buf);
        fileIo.closeSync(f);
        const txt: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
        out.push(JSON.parse(txt) as NightWeekReport);
      }
    } catch (e) {
      log('night_week_list_error', `${e}`);
    }
    out.sort((a: NightWeekReport, b: NightWeekReport) => b.startMs - a.startMs);
    return out;
  }

  /** 推坚果云：周报/<label>.md（对齐原版 NightWeeks.path），不再写每周回顾用的 weekly/。 */
  static async push(ctx: common.Context, r: NightWeekReport): Promise<string> {
    if (!Nutstore.load(ctx)) {
      return '没配坚果云';
    }
    await Nutstore.ensureDir('周报/', Nutstore.memoryRoot);
    const res: PutResult = await Nutstore.putMemory(`周报/${r.label}.md`, r.md);
    log('night_week_push', `${r.label}:${res.code}`);
    return res.ok ? '已推送到坚果云' : `推送失败 ${res.code}`;
  }

  /**
   * 打开睡眠页时调用：补齐最近 8 周还没出稿的周（幂等，不花模型钱）。
   * 只有整周已经过去、且有效夜 ≥3 才出稿；已经存在的周不覆盖。
   */
  static async ensure(ctx: common.Context, points: NightPoint[], now: number = Date.now(),
    push: boolean = false): Promise<NightWeekReport[]> {
    if (!AppFlags.nightWeeklyReport) {
      return [];
    }
    const made: NightWeekReport[] = [];
    const exist: Map<string, boolean> = new Map<string, boolean>();
    const all: NightWeekReport[] = NightWeek.list(ctx);
    for (let i = 0; i < all.length; i++) {
      exist.set(all[i].label, true);
    }
    // 原版：每周一本地时间 09:00 以后汇总上一周；09:00 前仍算“还在上周”，等过点或下次补跑。
    const thisMonday: number = NightWeek.monday(now);
    const lastEligible: number = now >= thisMonday + 9 * 3600000 ? thisMonday - 7 * 86400000 : thisMonday - 14 * 86400000;
    // 一周里还有正在录的夜，就等它收尾后再出稿，避免把“正在录”的夜写成半天。
    const recording: boolean = SleepStore.list(ctx).some((s: SleepSession): boolean => s.state === 'recording');
    const shouldPush: boolean = push && AppFlags.nightIncludeInPush;
    for (let k = 1; k <= 8; k++) {
      const monday: number = thisMonday - 7 * k * 86400000;
      if (monday > lastEligible) {
        log('night_week_wait', `${NightWeek.labelOf(monday)}:before-mon0900`);
        continue;
      }
      const label: string = NightWeek.labelOf(monday);
      if (exist.get(label) === true) {
        continue;
      }
      if (recording && monday === lastEligible) {
        log('night_week_wait', `${label}:recording`);
        continue;
      }
      const r: NightWeekReport | undefined = NightWeek.build(points, monday);
      if (r === undefined) {
        // 不出稿也要留痕：以后“周报没出现”不用再猜是阈值、时间窗还是写盘失败。
        log('night_week_skip', `${label}:${NightWeek.nightsIn(points, monday)}`);
        continue;
      }
      NightWeek.save(ctx, r);
      made.push(r);
      if (shouldPush) {
        await NightWeek.push(ctx, r);
      }
    }
    return made;
  }
}
