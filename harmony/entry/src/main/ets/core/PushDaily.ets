/**
 * 每日整理 + 坚果云推送：录音页手动推送和记忆页“重推当天”共用这一条链路。
 * 每次结果写入 files/push_log.json，失败保留原因，方便事后重试。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Digest, DigestResult, DigestItem } from './Digest';
import { MemoryStore } from './MemoryStore';
import { Nutstore, PutResult } from './Nutstore';
import { DailyDocBuilder, DailyDoc } from './DailyDoc';
import { TranscriptRow } from './SegmentStore';
import { Footprint, FootprintBuilder } from './Footprint';
import { Diary, ReviewDoc } from './Diary';
import { CatalogDoc, DocItem, MemoryDocs } from './MemoryDocs';
import { MailPush, MailCfg, mailMissing } from './MailPush';
import { MailResult } from './Smtp';
import { AppFlags, Settings } from './Settings';
import { NightThread } from './NightThread';
import { Skills, SkillCard, SkillFieldDef, SkillValue } from './Skills';
import { Topic, TopicRec, TopicSection, kindTitle } from './Topic';
import { Things, ThingsFile, ThingRow, ThingRec, ThingView } from './Things';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
}

export interface PushRecord {
  day: string;
  at: number;
  ok: boolean;
  events: number;
  items: number;
  dailyCode: number;
  transcriptCode: number;
  err: string;
  /** 邮件通道结果；老记录没有这两个字段，反序列化后是 undefined，读的时候按 0/'' 处理 */
  mailCode?: number;
  mailErr?: string;
  /** 这次推给了谁，如 "nutstore+mail" */
  targets?: string;
  /** 这次实际包含的内容种类；老记录没有，按全量处理 */
  kinds?: string[];
  /** 这次推送时当天原话条数；用于「有变化就推」判断新增内容 */
  rows?: number;
}

/** 一次推送发给谁。缺省值从配置里来：坚果云看 secrets.json 是否可用，邮件看开关。 */
export interface PushTargets {
  nutstore: boolean;
  mail: boolean;
}

export interface PushResult {
  ok: boolean;
  record: PushRecord;
  err: string;
}

/** 整理结果里可以单独选择的五类（对齐原版 RecordKind）。 */
export const PUSH_RECORD_KINDS: string[] = ['timeline', 'todos', 'ideas', 'decisions', 'starred'];

/** 推一次实际包含的内容种类（写进 PushRecord.kinds，用于按种类去重）。 */
export const PUSH_ALL_KINDS: string[] = ['records', 'lines', 'topics', 'things', 'sleep', 'summaries'];

/** 对齐原版 PushTiming：什么时候推。 */
export interface PushTiming {
  /** change 有变化就推 / today 每天定时推当天 / yesterday 每天一次推前一天 / manual 只手动推 */
  type: string;
  /** change：两次之间至少隔多少分钟 */
  gap: number;
  /** today：一天里的多个时刻（分钟数） */
  times: number[];
  /** today：周几（1=周一…7=周日）；空=每天 */
  weekdays: number[];
  /** yesterday：每天几点推前一天（分钟数） */
  at: number;
}

/**
 * 订阅项：footprint/footprintAt 对齐原版独立足迹通道；
 * 其余字段对齐原版 PushPage「推什么」与「什么时候推」。
 */
export interface PushSub {
  footprint: boolean;
  /** 每天几点推足迹，一天里的分钟数；原版默认 22:00 */
  footprintAt: number;
  /** 推什么 —— 回顾与提醒 */
  dailyReview: boolean;
  weeklyReview: boolean;
  skillCards: boolean;
  reminders: boolean;
  /** 整理结果五类：timeline / todos / ideas / decisions / starred */
  records: string[];
  /** 原话：off 不推 / me 只推我说的 / all 全部 */
  lines: string;
  /** 长期整理：专题、物品 */
  topics: boolean;
  things: boolean;
  /** 每日数据：屏幕时间（当前版本未接入，保留开关位）、每晚睡眠 */
  screenTime: boolean;
  sleep: boolean;
  /** 什么时候推（对齐原版 PushTiming）：各内容独立时间 */
  recordsTiming: PushTiming;
  linesTiming: PushTiming;
  topicsTiming: PushTiming;
  thingsTiming: PushTiming;
  /** 每晚睡眠：-1 = 整理完就推；0..1439 = 每天几点推昨晚 */
  sleepAt: number;
  /** 每天几点推屏幕时间（保留位） */
  screenTimeAt: number;
  /** 记录过滤：排除媒体声；推多久以前的（0=全部） */
  excludeMedia: boolean;
  rangeDays: number;
  /** 文件怎么放：category 按内容分文件（原版路径）/ day 一天一个文件 */
  layout: string;
}

export interface FootprintPushResult {
  ok: boolean;
  /** 当天没有定位点，没东西可推 */
  empty: boolean;
  mdCode: number;
  jsonCode: number;
  mailCode: number;
  err: string;
}

export class PushDaily {
  private static path(ctx: common.Context): string {
    return `${ctx.filesDir}/push_log.json`;
  }

  private static subPath(ctx: common.Context): string {
    return `${ctx.filesDir}/push_sub.json`;
  }

  static timingChange(gap: number = 30): PushTiming {
    return { type: 'change', gap: gap, times: [], weekdays: [], at: 0 };
  }

  static timingToday(times: number[], weekdays: number[] = []): PushTiming {
    return { type: 'today', gap: 30, times: times, weekdays: weekdays, at: 0 };
  }

  static timingYesterday(at: number): PushTiming {
    return { type: 'yesterday', gap: 30, times: [], weekdays: [], at: at };
  }

  static timingManual(): PushTiming {
    return { type: 'manual', gap: 30, times: [], weekdays: [], at: 0 };
  }

  static clockText(min: number): string {
    const m: number = min < 0 ? 0 : (min > 1439 ? 1439 : Math.floor(min));
    const hh: number = Math.floor(m / 60);
    const mm: number = m % 60;
    return `${hh}:${mm < 10 ? '0' : ''}${mm}`;
  }

  /** 列表里右边那一行时间文字，文案对齐原版 timingText。 */
  static timingText(t: PushTiming): string {
    if (t === undefined || t === null) {
      return '有变化就推';
    }
    if (t.type === 'today') {
      const arr: number[] = (t.times !== undefined ? t.times : []).slice().sort((a: number, b: number) => a - b);
      const times: string = arr.map((m: number) => PushDaily.clockText(m)).join('、');
      return `每天 ${times}${PushDaily.weekdayText(t.weekdays)} 推当天的`;
    }
    if (t.type === 'yesterday') {
      return `每天 ${PushDaily.clockText(t.at)} 推前一天的`;
    }
    if (t.type === 'manual') {
      return '只手动推';
    }
    return '有变化就推';
  }

  static weekdayText(days: number[]): string {
    if (days === undefined || days === null || days.length === 0 || days.length >= 7) {
      return '';
    }
    const arr: number[] = days.slice().sort((a: number, b: number) => a - b);
    const names: string[] = ['一', '二', '三', '四', '五', '六', '日'];
    let s: string = '';
    for (let i = 0; i < arr.length; i++) {
      if (arr[i] >= 1 && arr[i] <= 7) {
        s += names[arr[i] - 1];
      }
    }
    return s === '' ? '' : `（周${s}）`;
  }

  static normalizeTiming(o: PushTiming | undefined | null, dft: PushTiming, allowYesterday: boolean = true): PushTiming {
    if (o === undefined || o === null) {
      return dft;
    }
    const type: string = o.type;
    if (type === 'manual') {
      return PushDaily.timingManual();
    }
    if (type === 'yesterday' && allowYesterday) {
      const at: number = (o.at !== undefined && o.at >= 0 && o.at < 1440) ? o.at : 8 * 60;
      return PushDaily.timingYesterday(at);
    }
    if (type === 'today') {
      const rawTimes: number[] = o.times !== undefined && o.times !== null ? o.times : [];
      const times: number[] = [];
      for (let i = 0; i < rawTimes.length; i++) {
        const m: number = rawTimes[i];
        if (m >= 0 && m < 1440 && times.indexOf(m) < 0) {
          times.push(m);
        }
      }
      if (times.length === 0) {
        times.push(22 * 60);
      }
      times.sort((a: number, b: number) => a - b);
      const rawWd: number[] = o.weekdays !== undefined && o.weekdays !== null ? o.weekdays : [];
      const wd: number[] = [];
      for (let i = 0; i < rawWd.length; i++) {
        if (rawWd[i] >= 1 && rawWd[i] <= 7 && wd.indexOf(rawWd[i]) < 0) {
          wd.push(rawWd[i]);
        }
      }
      wd.sort((a: number, b: number) => a - b);
      return PushDaily.timingToday(times, wd);
    }
    const rawGap: number = o.gap !== undefined && o.gap >= 5 ? o.gap : 30;
    return PushDaily.timingChange(rawGap);
  }

  /** 所有可选内容都开着的默认值（对齐原版同步文件夹订阅：记录/原话/专题/物品有变化就推）。 */
  static defaultSub(): PushSub {
    return {
      footprint: false, footprintAt: 22 * 60,
      dailyReview: true, weeklyReview: true, skillCards: true, reminders: false,
      records: PUSH_RECORD_KINDS.slice(), lines: 'off', topics: false, things: false,
      screenTime: false, sleep: true, excludeMedia: true, rangeDays: 0, layout: 'category',
      recordsTiming: PushDaily.timingChange(30), linesTiming: PushDaily.timingChange(30),
      topicsTiming: PushDaily.timingChange(30), thingsTiming: PushDaily.timingChange(30),
      sleepAt: -1, screenTimeAt: 22 * 60,
    };
  }

  /** 原版默认：不进足迹订阅（footprint=false），时间 22:00；老版本 push_sub.json 缺的字段按新默认补齐。 */
  static loadSub(ctx: common.Context): PushSub {
    const dft: PushSub = PushDaily.defaultSub();
    const p: string = PushDaily.subPath(ctx);
    if (!fileIo.accessSync(p)) {
      return dft;
    }
    try {
      const o: PushSub = JSON.parse(readText(p)) as PushSub;
      if (o === undefined || o === null) {
        return dft;
      }
      let records: string[] = dft.records.slice();
      if (o.records !== undefined && o.records !== null) {
        const raw: string[] = o.records as string[];
        const picked: string[] = [];
        for (let i = 0; i < raw.length; i++) {
          if (PUSH_RECORD_KINDS.indexOf(raw[i]) >= 0 && picked.indexOf(raw[i]) < 0) {
            picked.push(raw[i]);
          }
        }
        records = picked;
      }
      let lines: string = dft.lines;
      if (o.lines === 'off' || o.lines === 'me' || o.lines === 'all') {
        lines = o.lines;
      }
      let layout: string = dft.layout;
      if (o.layout === 'category' || o.layout === 'day') {
        layout = o.layout;
      }
      let rangeDays: number = dft.rangeDays;
      if (o.rangeDays === 7 || o.rangeDays === 30 || o.rangeDays === 90) {
        rangeDays = o.rangeDays;
      }
      // 老版 push_sub.json 没有 timing 字段：保留原来「每天 autoPushAt 推当天」的行为，不突然改频次。
      const rawSlot: number = Settings.clockMin(AppFlags.autoPushAt);
      const legacySlot: number = rawSlot >= 0 && rawSlot < 1440 ? rawSlot : 23 * 60;
      const legacyTiming: PushTiming = PushDaily.timingToday([legacySlot]);
      return {
        footprint: o.footprint === true,
        footprintAt: (o.footprintAt !== undefined && o.footprintAt >= 0 && o.footprintAt < 1440)
          ? o.footprintAt : dft.footprintAt,
        dailyReview: o.dailyReview !== false,
        weeklyReview: o.weeklyReview !== false,
        skillCards: o.skillCards !== false,
        reminders: o.reminders === true,
        records: records,
        lines: lines,
        topics: o.topics === true,
        things: o.things === true,
        screenTime: o.screenTime === true,
        sleep: o.sleep !== false,
        excludeMedia: o.excludeMedia !== false,
        rangeDays: rangeDays,
        layout: layout,
        recordsTiming: PushDaily.normalizeTiming(o.recordsTiming, legacyTiming, true),
        linesTiming: PushDaily.normalizeTiming(o.linesTiming, legacyTiming, true),
        topicsTiming: PushDaily.normalizeTiming(o.topicsTiming, legacyTiming, false),
        thingsTiming: PushDaily.normalizeTiming(o.thingsTiming, legacyTiming, false),
        sleepAt: (o.sleepAt !== undefined && o.sleepAt !== null && o.sleepAt >= 0 && o.sleepAt < 1440)
          ? o.sleepAt : -1,
        screenTimeAt: (o.screenTimeAt !== undefined && o.screenTimeAt >= 0 && o.screenTimeAt < 1440)
          ? o.screenTimeAt : 22 * 60,
      };
    } catch (e) {
      log('push_sub_error', `${e}`);
      return dft;
    }
  }

  /** 按本次触发的内容种类生成有效订阅：未到点的内容仍留在订阅里，但不进这一次推送。 */
  static subsetForKinds(sub: PushSub, kinds?: string[]): PushSub {
    if (kinds === undefined || kinds === null || kinds.length === 0) {
      return sub;
    }
    const has = (k: string): boolean => kinds.indexOf(k) >= 0;
    const out: PushSub = {
      footprint: sub.footprint, footprintAt: sub.footprintAt,
      dailyReview: sub.dailyReview, weeklyReview: sub.weeklyReview, skillCards: sub.skillCards,
      reminders: sub.reminders,
      records: has('records') ? sub.records : [],
      lines: has('lines') ? sub.lines : 'off',
      topics: has('topics') ? sub.topics : false,
      things: has('things') ? sub.things : false,
      screenTime: sub.screenTime, sleep: has('sleep') ? sub.sleep : false,
      recordsTiming: sub.recordsTiming, linesTiming: sub.linesTiming,
      topicsTiming: sub.topicsTiming, thingsTiming: sub.thingsTiming,
      sleepAt: sub.sleepAt, screenTimeAt: sub.screenTimeAt,
      excludeMedia: sub.excludeMedia, rangeDays: sub.rangeDays, layout: sub.layout,
    };
    return out;
  }

  static saveSub(ctx: common.Context, sub: PushSub): void {
    try {
      const f: fileIo.File = fileIo.openSync(PushDaily.subPath(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(sub));
      fileIo.closeSync(f);
    } catch (e) {
      log('push_sub_save_error', `${e}`);
    }
  }

  /**
   * 独立推当天足迹：坚果云 footprint/YYYY-MM/<day>_footprint.md|.json +（开了邮件就）一封足迹邮件。
   * 每日文档里的「## 今日足迹」段落仍然保留——那是文档的一部分；这里是不进文档也要能到点收到的那一条。
   * 幂等：同一路径整份覆盖，重复推只会覆盖同一份文件。
   */
  static async pushFootprint(ctx: common.Context, day: string): Promise<FootprintPushResult> {
    const out: FootprintPushResult = { ok: false, empty: false, mdCode: 0, jsonCode: 0, mailCode: 0, err: '' };
    const fp: Footprint | undefined = FootprintBuilder.build(ctx, day, Date.now());
    if (fp === undefined) {
      out.empty = true;
      log('push_footprint_empty', day);
      return out;
    }
    let nutErr: string = '';
    const byMail: boolean = AppFlags.pushChannel === 'mail';
    if (!byMail) {
      if (Nutstore.load(ctx)) {
        const ym: string = day.substring(0, 7);
        await Nutstore.ensureDir(`footprint/${ym}/`, Nutstore.memoryRoot);
        const r3: PutResult = await Nutstore.putMemory(`footprint/${ym}/${day}_footprint.md`, FootprintBuilder.markdown(fp));
        const r4: PutResult = await Nutstore.putMemory(`footprint/${ym}/${day}_footprint.json`, fp.json);
        out.mdCode = r3.code;
        out.jsonCode = r4.code;
        if (!(r3.ok && r4.ok)) {
          nutErr = `footprint ${r3.code}:${r3.err} / ${r4.code}:${r4.err}`;
        }
        log('push_footprint', `${day}:${r3.code}/${r4.code}`);
      } else {
        nutErr = 'nutstore not configured';
      }
    }
    let mailErr: string = '';
    if (byMail) {
      if (MailPush.load(ctx).enabled) {
        const mr: MailResult = await MailPush.sendDoc(ctx, day, FootprintBuilder.markdown(fp), '足迹');
        out.mailCode = mr.code;
        if (!mr.ok) {
          mailErr = `mail ${mr.code}:${mr.err}`;
        }
        log('push_footprint_mail', `${day}:${mr.code}`);
      } else {
        mailErr = 'mail not enabled';
      }
    }
    out.err = [nutErr, mailErr].filter((s: string) => s !== '').join(' / ');
    out.ok = out.err === '';
    return out;
  }

  static history(ctx: common.Context): PushRecord[] {
    const p: string = PushDaily.path(ctx);
    if (!fileIo.accessSync(p)) {
      return [];
    }
    try {
      const arr: PushRecord[] = JSON.parse(readText(p)) as PushRecord[];
      return arr ? arr : [];
    } catch (e) {
      log('push_log_error', `${e}`);
      return [];
    }
  }

  private static append(ctx: common.Context, rec: PushRecord): void {
    const all: PushRecord[] = PushDaily.history(ctx);
    all.unshift(rec);
    while (all.length > 30) {
      all.pop();
    }
    try {
      const f: fileIo.File = fileIo.openSync(PushDaily.path(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(all));
      fileIo.closeSync(f);
    } catch (e) {
      log('push_log_save_error', `${e}`);
    }
  }

  private static fail(ctx: common.Context, day: string, err: string): PushResult {
    const rec: PushRecord = {
      day: day, at: Date.now(), ok: false, events: 0, items: 0,
      dailyCode: 0, transcriptCode: 0, err: err,
    };
    PushDaily.append(ctx, rec);
    return { ok: false, record: rec, err: err };
  }

  /** 没显式给目标时：按设置里选的那一个渠道（对齐原版：渠道是选其一，不是全渠道都推） */
  static resolveTargets(ctx: common.Context, wanted?: PushTargets): PushTargets {
    if (wanted !== undefined && wanted !== null) {
      return wanted;
    }
    if (AppFlags.pushChannel === 'mail') {
      const cfg: MailCfg = MailPush.load(ctx);
      return { nutstore: false, mail: cfg.enabled };
    }
    return { nutstore: Nutstore.load(ctx), mail: false };
  }

  static targetsLabel(t: PushTargets): string {
    const arr: string[] = [];
    if (t.nutstore) {
      arr.push('nutstore');
    }
    if (t.mail) {
      arr.push('mail');
    }
    return arr.join('+');
  }

  private static dayOfMs(ms: number): string {
    const d: Date = new Date(ms);
    const mm: number = d.getMonth() + 1;
    const dd: number = d.getDate();
    return `${d.getFullYear()}-${mm < 10 ? '0' : ''}${mm}-${dd < 10 ? '0' : ''}${dd}`;
  }

  private static clock(ms: number): string {
    const d: Date = new Date(ms);
    const hh: number = d.getHours();
    const mm: number = d.getMinutes();
    return `${hh < 10 ? '0' : ''}${hh}:${mm < 10 ? '0' : ''}${mm}`;
  }

  private static recordOn(sub: PushSub, key: string): boolean {
    return sub.records !== undefined && sub.records !== null && sub.records.indexOf(key) >= 0;
  }

  private static itemOn(sub: PushSub, category: string, kind: string): boolean {
    if (category === '待办' || category === '约定' || category === '备忘') {
      return PushDaily.recordOn(sub, 'todos');
    }
    if (category === '灵感' || kind === '灵感') {
      return PushDaily.recordOn(sub, 'ideas');
    }
    return PushDaily.recordOn(sub, 'decisions');
  }

  /** 是否至少选了一样会进每日推送的内容（决定要不要真正发）。 */
  static hasContentSelected(sub: PushSub): boolean {
    return sub.dailyReview || sub.weeklyReview || sub.skillCards || sub.reminders ||
      (sub.records !== undefined && sub.records.length > 0) || sub.lines !== 'off' ||
      sub.topics || sub.things || sub.sleep;
  }

  private static cardsMarkdown(ctx: common.Context, day: string, sub: PushSub): string {
    let s: string = '';
    try {
      const all: SkillCard[] = Skills.allCards(ctx, false);
      for (let i = 0; i < all.length; i++) {
        const c: SkillCard = all[i];
        if (c.date !== day || c.deletedAt > 0) {
          continue;
        }
        const take: boolean = sub.skillCards || (sub.weeklyReview && c.skillId === 'weekly');
        if (!take) {
          continue;
        }
        if (s === '') {
          s = '## 技能卡片\n';
        }
        s += `### ${c.skillName} · ${c.title}\n`;
        if (c.summary !== '') {
          s += `${c.summary}\n`;
        }
        const fields: SkillFieldDef[] = c.fields ? c.fields : [];
        for (let k = 0; k < fields.length; k++) {
          const v: SkillValue | undefined = c.values !== undefined ? c.values[fields[k].key] : undefined;
          if (v === undefined || v === null) {
            continue;
          }
          if (v.text !== undefined && v.text !== '') {
            s += `**${fields[k].label}**：${v.text}\n`;
          }
          if (v.items !== undefined && v.items !== null) {
            for (let j = 0; j < v.items.length; j++) {
              if (v.items[j] !== '') {
                s += `- ${fields[k].label}：${v.items[j]}\n`;
              }
            }
          }
          if (v.number !== undefined && v.number !== null) {
            s += `**${fields[k].label}**：${v.number}${v.unit !== undefined ? v.unit : ''}\n`;
          }
        }
        s += '\n';
      }
    } catch (e) {
      log('push_cards_error', `${e}`);
    }
    return s;
  }

  /** 原版 AdditionalPush：物品目录文件 `物品.md`，按名称排序，一行一样东西。 */
  private static thingCatalogMarkdown(ctx: common.Context): string {
    try {
      const views: ThingView[] = Things.catalog(Things.load(ctx));
      if (views.length === 0) {
        return '';
      }
      views.sort((a: ThingView, b: ThingView): number => a.name < b.name ? -1 : (a.name > b.name ? 1 : 0));
      const rows: string[] = [];
      for (let i = 0; i < views.length; i++) {
        const v: ThingView = views[i];
        const place: string = v.lastPlace !== '' ? v.lastPlace : v.latest.place;
        const loc: string = place !== '' ? place : '未记录位置';
        const at: string = new Date(v.latest.at).toISOString();
        rows.push(`- ${v.name} · ${loc} · 最后提到 ${at} · 原话时间 ${at}`);
      }
      return `# 物品\n\n${rows.join('\n')}\n`;
    } catch (e) {
      log('push_things_error', `${e}`);
      return '';
    }
  }

  private static topicSafeName(raw: string): string {
    const cleaned: string = raw.replace(/[\\/:*?"<>|\u0000-\u001F]/g, '_').trim();
    let cut: string = cleaned;
    while (cut.length > 0 && (cut.startsWith(' ') || cut.startsWith('.') || cut.endsWith(' ') || cut.endsWith('.'))) {
      cut = cut.startsWith(' ') || cut.startsWith('.') ? cut.substring(1) : cut.substring(0, cut.length - 1);
    }
    if (cut.length > 60) {
      cut = cut.substring(0, 60).trim();
    }
    return cut !== '' ? cut : '专题';
  }

  private static topicFiles(ctx: common.Context): CatalogDoc[] {
    const out: CatalogDoc[] = [];
    try {
      const all: TopicRec[] = Topic.load(ctx);
      const used: Set<string> = new Set<string>();
      for (let i = 0; i < all.length; i++) {
        const t: TopicRec = all[i];
        const title: string = t.name !== '' ? t.name : kindTitle(t.kind);
        let body: string = t.summary.trim();
        if (body === '') {
          const lines: string[] = [];
          if (t.organized.trim() !== '') {
            lines.push(t.organized.trim());
          } else if (t.verbatim.trim() !== '') {
            lines.push(t.verbatim.trim());
          } else {
            const secs: TopicSection[] = t.sections ? t.sections : [];
            for (let k = 0; k < secs.length; k++) {
              const sec: TopicSection = secs[k];
              if (sec.text.trim() !== '') {
                lines.push(sec.text.trim());
              }
              for (let j = 0; j < sec.items.length; j++) {
                if (sec.items[j].trim() !== '') {
                  lines.push(`- ${sec.items[j].trim()}`);
                }
              }
            }
            for (let p = 0; p < t.points.length; p++) {
              if (t.points[p].trim() !== '') {
                lines.push(`- ${t.points[p].trim()}`);
              }
            }
          }
          body = lines.join('\n').trim();
        }
        if (body === '') {
          continue;
        }
        let at: number = t.createdAt;
        for (let s = 0; s < t.spans.length; s++) {
          if (t.spans[s].endAt > at) {
            at = t.spans[s].endAt;
          }
        }
        for (let m = 0; m < t.marks.length; m++) {
          if (t.marks[m].at > at) {
            at = t.marks[m].at;
          }
        }
        const base: string = `专题/${PushDaily.topicSafeName(title)}`;
        let path: string = `${base}.md`;
        if (used.has(path)) {
          path = `${base} (${t.id}).md`;
        }
        used.add(path);
        let md: string = `# ${title}\n\n更新时间 ${new Date(at).toISOString()}\n\n${body}`;
        if (t.marks.length > 0) {
          const marks: string[] = [];
          for (let m = 0; m < t.marks.length; m++) {
            marks.push(`- ${new Date(t.marks[m].at).toISOString()}`);
          }
          md += `\n\n## 关键节点\n${marks.join('\n')}`;
        }
        out.push({ path: path, md: `${md}\n` });
      }
    } catch (e) {
      log('push_topics_error', `${e}`);
    }
    return out;
  }

  private static topicsMarkdown(ctx: common.Context, day: string): string {
    let s: string = '';
    try {
      const all: TopicRec[] = Topic.load(ctx);
      const now: number = Date.now();
      for (let i = 0; i < all.length; i++) {
        const t: TopicRec = all[i];
        const days: string[] = Topic.daysOf(t, now);
        if (t.eventDay !== day && days.indexOf(day) < 0) {
          continue;
        }
        if (s === '') {
          s = '## 专题\n';
        }
        s += `### ${t.name !== '' ? t.name : t.kind}\n`;
        if (t.summary !== '') {
          s += `${t.summary}\n`;
        }
        const secs: TopicSection[] = t.sections ? t.sections : [];
        for (let k = 0; k < secs.length; k++) {
          const sec: TopicSection = secs[k];
          if (sec.text !== '') {
            s += `**${sec.label}**：${sec.text}\n`;
          }
          for (let j = 0; j < sec.items.length; j++) {
            if (sec.items[j] !== '') {
              s += `- ${sec.label}：${sec.items[j]}\n`;
            }
          }
        }
        s += '\n';
      }
    } catch (e) {
      log('push_topics_error', `${e}`);
    }
    return s;
  }

  private static thingsMarkdown(ctx: common.Context, day: string): string {
    let s: string = '';
    try {
      const f: ThingsFile = Things.load(ctx);
      const names: Record<string, string> = {};
      for (let i = 0; i < f.things.length; i++) {
        const row: ThingRow = f.things[i];
        if (!row.deleted) {
          names[row.id] = row.name;
        }
      }
      for (let i = 0; i < f.records.length; i++) {
        const rec: ThingRec = f.records[i];
        if (PushDaily.dayOfMs(rec.at) !== day || rec.place === '') {
          continue;
        }
        if (s === '') {
          s = '## 物品\n';
        }
        const name: string = rec.name !== '' ? rec.name : (names[rec.thingId] !== undefined ? names[rec.thingId] : '物品');
        s += `- ${name}：${rec.place}${rec.action !== '' ? `（${rec.action}）` : ''} · ${PushDaily.clock(rec.at)}\n`;
      }
    } catch (e) {
      log('push_things_error', `${e}`);
    }
    if (s !== '') {
      s += '\n';
    }
    return s;
  }

  private static remindersMarkdown(ctx: common.Context, day: string): string {
    let s: string = '';
    try {
      const todos = MemoryStore.listTodos(ctx, false);
      for (let i = 0; i < todos.length; i++) {
        const t = todos[i];
        if (t.due === '' || t.due > day) {
          continue;
        }
        if (s === '') {
          s = '## 待办提醒\n';
        }
        s += `- ${t.content}${t.due !== '' ? ` · 到期 ${t.due}` : ''}\n`;
      }
    } catch (e) {
      log('push_reminders_error', `${e}`);
    }
    if (s !== '') {
      s += '\n';
    }
    return s;
  }

  /**
   * reDigest=false 只重推已落盘的整理结果，不再调模型；用于失败重试/额度用完时的补推。
   * targets 决定这次发去哪：两个都开就两边都发，一边失败不影响另一边发出去，
   * 但整体 ok 只在「所有启用的目标都成」时为真 —— 免得看着打勾、其实邮件没收到。
   */
  static async run(ctx: common.Context, day: string, reDigest: boolean = true,
    wanted?: PushTargets, manual: boolean = false, onlyKinds?: string[]): Promise<PushResult> {
    const targets: PushTargets = PushDaily.resolveTargets(ctx, wanted);
    if (!targets.nutstore && !targets.mail) {
      return PushDaily.fail(ctx, day, AppFlags.pushChannel === 'mail'
        ? '已选邮件渠道，但邮件推送还没开启'
        : '还没有可用的推送目标（坚果云或邮件）');
    }
    const fullSub: PushSub = PushDaily.loadSub(ctx);
    const sub: PushSub = PushDaily.subsetForKinds(fullSub, onlyKinds);
    if (!PushDaily.hasContentSelected(sub)) {
      return PushDaily.fail(ctx, day, '还没有选择要推送的内容（到「推送通道 → 推什么」里至少打开一项）');
    }
    if (targets.nutstore && !Nutstore.load(ctx)) {
      return PushDaily.fail(ctx, day, '坚果云未配置');
    }
    if (targets.mail) {
      const cfg: MailCfg = MailPush.load(ctx);
      const miss: string = mailMissing(cfg);
      if (miss !== '') {
        return PushDaily.fail(ctx, day, miss);
      }
    }
    if (reDigest && !Digest.load(ctx)) {
      return PushDaily.fail(ctx, day, '整理未配置');
    }
    const rows: TranscriptRow[] = MemoryStore.transcripts(ctx, day);
    if (rows.length === 0) {
      return PushDaily.fail(ctx, day, '这一天还没有转写内容');
    }
    let dg: DigestResult;
    if (reDigest) {
      try {
        if (manual) {
          // 手动推送仍整理当天全部原话（force 语义）。
          dg = await MemoryStore.runDigest(ctx, day);
        } else {
          // #246 自动定点推送前的补整理遵守 gap/maxWait；未说稳返回等待，不整段打断。
          const readyIds: string[] = MemoryStore.autoReadyIds(ctx, day, Date.now());
          if (readyIds.length === 0) {
            log('push_wait_settled', `${day}:${rows.length}`);
            return PushDaily.fail(ctx, day, '还有原话没说稳，稍后再自动推送');
          }
          dg = await MemoryStore.runDigest(ctx, day, readyIds);
        }
      } catch (e) {
        const msg: string = (e as Error).message ? (e as Error).message : `${e}`;
        return PushDaily.fail(ctx, day, msg.startsWith('整理失败') ? msg : `整理失败：${msg}`);
      }
    } else {
      const saved: DigestResult = MemoryStore.loadDay(ctx, day);
      dg = {
        events: saved.events, items: MemoryStore.itemsOfDay(ctx, day), doneIds: [],
      };
      log('push_reuse_digest', `${day}:${dg.events.length}e/${dg.items.length}i`);
    }
    const rv = Diary.load(ctx, day);
    // 推什么：按订阅开关过滤整理结果、原话与回顾；未选任何区块时保留基本框架。
    const filteredItems: DigestItem[] = [];
    for (let i = 0; i < dg.items.length; i++) {
      if (PushDaily.itemOn(sub, dg.items[i].category, dg.items[i].kind)) {
        filteredItems.push(dg.items[i]);
      }
    }
    const showTimeline: boolean = PushDaily.recordOn(sub, 'timeline');
    const showItems: boolean = PushDaily.recordOn(sub, 'todos') || PushDaily.recordOn(sub, 'ideas') ||
      PushDaily.recordOn(sub, 'decisions');
    const filteredDg: DigestResult = {
      events: showTimeline ? dg.events : [], items: filteredItems, doneIds: [],
    };
    const lineRows: TranscriptRow[] = [];
    if (sub.lines !== 'off') {
      for (let i = 0; i < rows.length; i++) {
        const r: TranscriptRow = rows[i];
        if (sub.lines === 'me' && r.spkName !== '我') {
          continue;
        }
        if (sub.excludeMedia && r.spkName === '外放') {
          continue;
        }
        lineRows.push(r);
      }
    }
    const now: number = Date.now();
    const nightSection: string = sub.sleep ? NightThread.forDay(ctx, day) : '';
    const cardsText: string = PushDaily.cardsMarkdown(ctx, day, sub);
    let reviewDoc: ReviewDoc | undefined = undefined;
    if (sub.dailyReview && rv && rv.ok) {
      reviewDoc = rv;
    }
    const doc: DailyDoc = DailyDocBuilder.build(rows, filteredDg, '', {
      ctx: ctx,
      day: day,
      now: now,
      reviewDoc: reviewDoc,
      includeReview: sub.dailyReview,
      includeTimeline: showTimeline,
      includeItems: showItems,
      includeTranscriptLink: sub.lines !== 'off' && lineRows.length > 0,
      transcriptRows: lineRows,
      cardsMd: cardsText,
      cardsCount: (cardsText.match(/^### /gm) || []).length,
      sleepMd: sub.sleep ? nightSection : '',
      starredOn: PushDaily.recordOn(sub, 'starred'),
      allowTodos: PushDaily.recordOn(sub, 'todos'),
      allowIdeas: PushDaily.recordOn(sub, 'ideas'),
      allowDecisions: PushDaily.recordOn(sub, 'decisions'),
    });
    if (nightSection !== '') {
      log('push_night_thread', `${day}:${nightSection.length}`);
    }
    const fp: Footprint | undefined = FootprintBuilder.build(ctx, day, now);
    const dailyMd: string = doc.dailyMd;
    const sendTranscript: boolean = sub.lines !== 'off' && doc.transcriptMd !== '';
    const byDayLayout: boolean = sub.layout === 'day';
    const dailyOut: string = byDayLayout && sendTranscript
      ? `${dailyMd}\n\n---\n\n## 原话\n\n${doc.transcriptMd}` : dailyMd;
    let dailyCode: number = 0;
    let transcriptCode: number = 0;
    let nutErr: string = '';
    if (targets.nutstore) {
      // WebDAV 的 PUT 不会替你建目录，父目录不在就是 409；先确保目录在
      const dailyDir: string = doc.dailyPath.substring(0, doc.dailyPath.lastIndexOf('/') + 1);
      const trDir: string = doc.transcriptPath.substring(0, doc.transcriptPath.lastIndexOf('/') + 1);
      await Nutstore.ensureDir(dailyDir, Nutstore.memoryRoot);
      if (!byDayLayout) {
        await Nutstore.ensureDir(trDir, Nutstore.memoryRoot);
      }
      const r1: PutResult = await Nutstore.putMemory(doc.dailyPath, dailyOut);
      let r2: PutResult = { ok: true, code: 0, err: '' };
      if (sendTranscript && !byDayLayout) {
        r2 = await Nutstore.putMemory(doc.transcriptPath, doc.transcriptMd);
      }
      dailyCode = r1.code;
      transcriptCode = sendTranscript ? (byDayLayout ? r1.code : r2.code) : 0;
      let fpOk: boolean = true;
      let fpErr: string = '';
      if (fp) {
        const ym: string = day.substring(0, 7);
        await Nutstore.ensureDir(`footprint/${ym}/`, Nutstore.memoryRoot);
        const r3: PutResult = await Nutstore.putMemory(`footprint/${ym}/${day}_footprint.md`, FootprintBuilder.markdown(fp));
        const r4: PutResult = await Nutstore.putMemory(`footprint/${ym}/${day}_footprint.json`, fp.json);
        fpOk = r3.ok && r4.ok;
        if (!fpOk) {
          fpErr = ` footprint ${r3.code}:${r3.err} / ${r4.code}:${r4.err}`;
        }
        log('push_footprint', `${day}:${r3.code}/${r4.code}`);
      }
      // 分类汇总文件：路径、文件头、条目格式都与原版 MemoryFolder 一致。
      let hlOk: boolean = true;
      let hlErr: string = '';
      if (!byDayLayout) {
        const cats: CatalogDoc[] = MemoryDocs.buildCatalog(ctx, {
          starred: PushDaily.recordOn(sub, 'starred'),
          todos: PushDaily.recordOn(sub, 'todos'),
          ideas: PushDaily.recordOn(sub, 'ideas'),
          decisions: PushDaily.recordOn(sub, 'decisions'),
          byCategory: true,
        }, now);
        if (sub.things) {
          const thingMd: string = PushDaily.thingCatalogMarkdown(ctx);
          if (thingMd !== '') {
            cats.push({ path: '物品.md', md: thingMd });
          }
        }
        if (sub.topics) {
          const topicDocs: CatalogDoc[] = PushDaily.topicFiles(ctx);
          for (let i = 0; i < topicDocs.length; i++) {
            cats.push(topicDocs[i]);
          }
        }
        const dirs: string[] = [];
        for (let i = 0; i < cats.length; i++) {
          const slash: number = cats[i].path.lastIndexOf('/');
          if (slash >= 0) {
            const dir: string = cats[i].path.substring(0, slash + 1);
            if (!dirs.includes(dir)) {
              dirs.push(dir);
              await Nutstore.ensureDir(dir, Nutstore.memoryRoot);
            }
          }
        }
        for (let i = 0; i < cats.length; i++) {
          const rc: PutResult = await Nutstore.putMemory(cats[i].path, cats[i].md);
          if (!rc.ok) {
            hlOk = false;
            hlErr += ` ${cats[i].path} ${rc.code}:${rc.err}`;
          }
        }
        log('push_catalog', `${day}:${cats.length}:${hlOk ? 1 : 0}`);
      }
      if (!(r1.ok && r2.ok)) {
        nutErr = `daily ${r1.code}:${r1.err} / transcript ${r2.code}:${r2.err}`;
      }
      if (!fpOk) {
        nutErr = nutErr + fpErr;
      }
      if (!hlOk) {
        nutErr = nutErr + hlErr;
      }
    }
    let mailCode: number = 0;
    let mailErr: string = '';
    if (targets.mail) {
      const mr: MailResult = await MailPush.sendDaily(ctx, day, byDayLayout ? dailyOut : dailyMd);
      mailCode = mr.code;
      mailErr = mr.err;
    }
    const ok: boolean = nutErr === '' && mailErr === '';
    const err: string = [nutErr, mailErr ? `mail:${mailErr}` : ''].filter((s: string) => s !== '').join(' / ');
    let recKinds: string[] = [];
    if (onlyKinds !== undefined && onlyKinds !== null && onlyKinds.length > 0) {
      recKinds = onlyKinds.slice();
    } else {
      recKinds = PUSH_ALL_KINDS.slice();
    }
    if ((fullSub.dailyReview || fullSub.weeklyReview || fullSub.skillCards || fullSub.reminders)
      && recKinds.indexOf('summaries') < 0) {
      recKinds.push('summaries');
    }
    const rec: PushRecord = {
      day: day, at: Date.now(), ok: ok, events: dg.events.length, items: dg.items.length,
      dailyCode: dailyCode, transcriptCode: transcriptCode, err: err,
      mailCode: mailCode, mailErr: mailErr, targets: PushDaily.targetsLabel(targets),
      kinds: recKinds, rows: rows.length,
    };
    PushDaily.append(ctx, rec);
    log('push_daily', `${day}:${dailyCode}/${transcriptCode}/${mailCode}:${dg.events.length}e/${dg.items.length}i:${rec.targets}`);
    return { ok: rec.ok, record: rec, err: err };
  }
}
