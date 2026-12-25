/**
 * 寻物数据层：对齐原版 Thing / ThingRecord 口径（shared/.../things/ThingContract.kt）。
 *
 * 一样东西（Thing）有多条位置记录（ThingRecord）：放在哪 / 借给谁 / 还回来了 / 带走了。
 * 每转写完一轮从新原话里找这四类事实，生成「待确认」的记录，用户确认后才算数（和待办的待确认一个逻辑）。
 *
 * 存储：原版两张 Room 表（things / thing_records），鸿蒙落两个文件：
 *   files/things.json        — { seq, things: [], records: [] }
 *   files/things_state.json  — 自动检测的水位与开关（对齐 ThingWatchState）
 * 状态文件懒建：第一次读就落一份空状态，排查/自测可以直接覆盖这一份。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { util } from '@kit.ArkTS';
import { hilog } from '@kit.PerformanceAnalysisKit';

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

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

/** 三天内算「最近」（原版 ThingRecord.recent：首页只放 3 天内的待确认）。 */
export const THING_RECENT_MS: number = 3 * 86400000;

export const ACTION_PLACED: string = 'Placed';
export const ACTION_LENT: string = 'Lent';
export const ACTION_RETURNED: string = 'Returned';
export const ACTION_TAKEN: string = 'TakenAway';

export const STATUS_PENDING: string = 'Pending';
export const STATUS_ACCEPTED: string = 'Accepted';
export const STATUS_IGNORED: string = 'Ignored';

export const ORIGIN_LIVE: string = 'Live';
export const ORIGIN_TYPED: string = 'Typed';
export const ORIGIN_VOICE: string = 'Voice';

export const OWNER_MINE: string = 'Mine';
export const OWNER_FAMILY: string = 'Family';
export const OWNER_OTHERS: string = 'Others';

/** 一条位置记录（对应原版 thing_records 一行）。 */
export interface ThingRec {
  id: string;
  /** 归到哪样东西；'' = 还没归（待确认的新东西 / 还在问「是不是之前那个」）。 */
  thingId: string;
  name: string;
  action: string;
  place: string;
  who: string;
  owner: string;
  /** 说这句话的时间。 */
  at: number;
  /** 依据的原话行 id；手动添加或原话已删为 ''。 */
  sourceLineId: string;
  /** 原话文字（入库时存一份，原话删了也能显示）。 */
  sourceText: string;
  status: string;
  origin: string;
  explicit: boolean;
  /** 拿不准是不是之前那样东西时的候选（原版 sameAsId）。 */
  sameAsId: string;
  createdAt: number;
  acceptedAt: number;
  aliases: string[];
}

/** 一样东西（对应原版 things 一行）。 */
export interface ThingRow {
  id: string;
  name: string;
  aliases: string[];
  owner: string;
  createdAt: number;
  updatedAt: number;
  deleted: boolean;
}

export interface ThingsFile {
  seq: number;
  things: ThingRow[];
  records: ThingRec[];
}

/** 自动检测的水位与开关（对齐 ThingWatchState）。 */
export interface ThingState {
  watermark: number;
  enabled: boolean;
  revision: number;
  failures: number;
  failedEnd: number;
}

/** 界面上的一样东西：最新记录 + 最后放哪 + 记录数 + 有没有待确认（对齐 ThingContract.Thing）。 */
export interface ThingView {
  id: string;
  name: string;
  aliases: string[];
  owner: string;
  latest: ThingRec;
  lastPlace: string;
  lastPlaceAt: number;
  records: number;
  hasPending: boolean;
}

/** 待确认列表里的一项：记录 + 「是之前的『xx』吗？」要显示的名字。 */
export interface ThingPending {
  rec: ThingRec;
  sameAsName: string;
}

export interface ThingEdit {
  name: string;
  action: string;
  place: string;
  who: string;
  owner: string;
}

export interface ThingDraft {
  name: string;
  action: string;
  place: string;
  who: string;
  owner: string;
  /** 模型认为就是已有的这样东西；'' = 新东西。 */
  thingId: string;
  /** 拿不准是不是已有的这样东西（模型 confident=false 时给候选，确认时问「是之前的『xx』吗？」）。 */
  sameAsId: string;
  /** 对应本批原话的编号（1..n）；手动添加或没对上为 0。 */
  n: number;
}

export interface ThingDrafts {
  items: ThingDraft[];
  /** false = 没网/没填密钥/模型没给出可用结果，按原话生成了一条（名字 = 原话前 12 字，放在空）。 */
  parsed: boolean;
}

function emptyFile(): ThingsFile {
  return { seq: 1, things: [], records: [] };
}

function emptyState(): ThingState {
  return { watermark: 0, enabled: true, revision: 0, failures: 0, failedEnd: 0 };
}

function rec(
  id: string, thingId: string, name: string, action: string, place: string, who: string,
  owner: string, at: number, sourceLineId: string, sourceText: string, status: string,
  origin: string, explicit: boolean, sameAsId: string, createdAt: number, acceptedAt: number
): ThingRec {
  return {
    id: id, thingId: thingId, name: name, action: action, place: place, who: who, owner: owner,
    at: at, sourceLineId: sourceLineId, sourceText: sourceText, status: status, origin: origin,
    explicit: explicit, sameAsId: sameAsId, createdAt: createdAt, acceptedAt: acceptedAt, aliases: [],
  };
}

export class Things {
  private static dataPath(ctx: common.Context): string {
    return `${ctx.filesDir}/things.json`;
  }

  static statePath(ctx: common.Context): string {
    return `${ctx.filesDir}/things_state.json`;
  }

  static load(ctx: common.Context): ThingsFile {
    const path: string = Things.dataPath(ctx);
    if (!fileIo.accessSync(path)) {
      return emptyFile();
    }
    try {
      const f: ThingsFile = JSON.parse(readText(path)) as ThingsFile;
      const out: ThingsFile = {
        seq: f.seq !== undefined && f.seq > 0 ? f.seq : 1,
        things: f.things ? f.things : [],
        records: f.records ? f.records : [],
      };
      for (let i = 0; i < out.things.length; i++) {
        if (!out.things[i].aliases) {
          out.things[i].aliases = [];
        }
      }
      for (let i = 0; i < out.records.length; i++) {
        if (!out.records[i].aliases) {
          out.records[i].aliases = [];
        }
      }
      return out;
    } catch (e) {
      log('things_load_error', `${e}`);
      return emptyFile();
    }
  }

  private static save(ctx: common.Context, f: ThingsFile): void {
    try {
      const p: fileIo.File = fileIo.openSync(Things.dataPath(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(p.fd, JSON.stringify(f));
      fileIo.closeSync(p);
    } catch (e) {
      log('things_save_error', `${e}`);
    }
  }

  static loadState(ctx: common.Context): ThingState {
    const path: string = Things.statePath(ctx);
    if (!fileIo.accessSync(path)) {
      const fresh: ThingState = emptyState();
      Things.saveState(ctx, fresh);
      return fresh;
    }
    try {
      const st: ThingState = JSON.parse(readText(path)) as ThingState;
      return {
        watermark: st.watermark ? st.watermark : 0,
        enabled: st.enabled !== false,
        revision: st.revision ? st.revision : 0,
        failures: st.failures ? st.failures : 0,
        failedEnd: st.failedEnd ? st.failedEnd : 0,
      };
    } catch (e) {
      log('things_state_error', `${e}`);
      return emptyState();
    }
  }

  static saveState(ctx: common.Context, st: ThingState): void {
    try {
      const f: fileIo.File = fileIo.openSync(Things.statePath(ctx),
        fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(f.fd, JSON.stringify(st));
      fileIo.closeSync(f);
    } catch (e) {
      log('things_state_save_error', `${e}`);
    }
  }

  private static newId(f: ThingsFile, prefix: string): string {
    const n: number = f.seq;
    f.seq = n + 1;
    return `${prefix}${n}`;
  }

  /** id 里的数字部分：t12 > t9 要按数字比，按字符串比会反过来。 */
  private static numOf(id: string): number {
    const n: number = Number.parseInt(id.replace(/[^0-9]/g, ''), 10);
    return Number.isNaN(n) ? 0 : n;
  }

  /** 目录视图：每样东西带最新一条已确认记录（对齐 thingCatalog；没有已确认记录的整样东西不出现在列表里）。 */
  static catalog(f: ThingsFile): ThingView[] {
    const out: ThingView[] = [];
    for (let i = 0; i < f.things.length; i++) {
      const t: ThingRow = f.things[i];
      if (t.deleted) {
        continue;
      }
      const his: ThingRec[] = [];
      let hasPending: boolean = false;
      for (let j = 0; j < f.records.length; j++) {
        const r: ThingRec = f.records[j];
        if (r.status === STATUS_ACCEPTED && r.thingId === t.id) {
          his.push(r);
        }
        if (r.status === STATUS_PENDING && (r.thingId === t.id || r.sameAsId === t.id)) {
          hasPending = true;
        }
      }
      if (his.length === 0) {
        continue;
      }
      his.sort((a: ThingRec, b: ThingRec) => {
        if (a.at !== b.at) {
          return b.at - a.at;
        }
        return Things.numOf(b.id) - Things.numOf(a.id);
      });
      let lastPlace: string = '';
      let lastPlaceAt: number = 0;
      for (let k = 0; k < his.length; k++) {
        if (his[k].action === ACTION_PLACED && his[k].place !== '') {
          lastPlace = his[k].place;
          lastPlaceAt = his[k].at;
          break;
        }
      }
      out.push({
        id: t.id, name: t.name, aliases: t.aliases, owner: t.owner, latest: his[0],
        lastPlace: lastPlace, lastPlaceAt: lastPlaceAt, records: his.length, hasPending: hasPending,
      });
    }
    out.sort((a: ThingView, b: ThingView) => {
      if (a.latest.at !== b.latest.at) {
        return b.latest.at - a.latest.at;
      }
      return b.latest.id > a.latest.id ? 1 : -1;
    });
    return out;
  }

  static things(ctx: common.Context): ThingView[] {
    return Things.catalog(Things.load(ctx));
  }

  /**
   * 找东西：名字、别名、当前位置、最后位置、借给谁，反着查「书柜里有什么」也走这里（对齐 FindThingRules）。
   * 空串等同 things()。还在待确认的新记录也参与匹配（原版 FindThingRules 把 pending 也算进搜索结果）。
   */
  static search(ctx: common.Context, query: string): ThingView[] {
    const q: string = query.trim();
    if (q === '') {
      return Things.things(ctx);
    }
    const f: ThingsFile = Things.load(ctx);
    const views: ThingView[] = Things.catalog(f);
    const out: ThingView[] = [];
    for (let i = 0; i < views.length; i++) {
      const t: ThingView = views[i];
      const pend: ThingRec[] = [];
      for (let j = 0; j < f.records.length; j++) {
        const r: ThingRec = f.records[j];
        if (r.status === STATUS_PENDING && (r.thingId === t.id || r.sameAsId === t.id)) {
          pend.push(r);
        }
      }
      let hit: boolean = false;
      const fields: string[] = [t.name, t.latest.place, t.lastPlace, t.latest.who];
      for (let k = 0; k < t.aliases.length; k++) {
        fields.push(t.aliases[k]);
      }
      for (let k = 0; k < pend.length; k++) {
        fields.push(pend[k].name);
        fields.push(pend[k].place);
        fields.push(pend[k].who);
      }
      for (let k = 0; k < fields.length; k++) {
        if (fields[k] !== '' && fields[k].toLowerCase().includes(q.toLowerCase())) {
          hit = true;
          break;
        }
      }
      if (!hit) {
        continue;
      }
      out.push(t);
      if (out.length >= 40) {
        return out;
      }
    }
    return out;
  }

  static thing(ctx: common.Context, id: string): ThingView | undefined {
    const views: ThingView[] = Things.things(ctx);
    for (let i = 0; i < views.length; i++) {
      if (views[i].id === id) {
        return views[i];
      }
    }
    return undefined;
  }

  /** 一样东西已确认的全部记录，新的在前。 */
  static history(ctx: common.Context, thingId: string): ThingRec[] {
    const f: ThingsFile = Things.load(ctx);
    const out: ThingRec[] = [];
    for (let i = 0; i < f.records.length; i++) {
      const r: ThingRec = f.records[i];
      if (r.thingId === thingId && r.status === STATUS_ACCEPTED) {
        out.push(r);
      }
    }
    out.sort((a: ThingRec, b: ThingRec) => {
      if (a.at !== b.at) {
        return b.at - a.at;
      }
      return Things.numOf(b.id) - Things.numOf(a.id);
    });
    return out;
  }

  /** 待确认的记录，新的在前；带「是之前的『xx』吗？」的名字。 */
  static pending(ctx: common.Context): ThingPending[] {
    const f: ThingsFile = Things.load(ctx);
    const names: Map<string, string> = new Map<string, string>();
    for (let i = 0; i < f.things.length; i++) {
      names.set(f.things[i].id, f.things[i].name);
    }
    const out: ThingPending[] = [];
    for (let i = 0; i < f.records.length; i++) {
      const r: ThingRec = f.records[i];
      if (r.status !== STATUS_PENDING) {
        continue;
      }
      const same: string = r.sameAsId !== '' && names.has(r.sameAsId) ? (names.get(r.sameAsId) as string) : '';
      out.push({ rec: r, sameAsName: same });
    }
    out.sort((a: ThingPending, b: ThingPending) => b.rec.at - a.rec.at);
    return out;
  }

  static pendingCount(ctx: common.Context): number {
    return Things.pending(ctx).length;
  }

  /** 首页只放 3 天内的待确认（原版 ThingRecord.recent）。 */
  static recentPending(ctx: common.Context): ThingPending[] {
    const all: ThingPending[] = Things.pending(ctx);
    const now: number = Date.now();
    const out: ThingPending[] = [];
    for (let i = 0; i < all.length; i++) {
      if (now - all[i].rec.at < THING_RECENT_MS) {
        out.push(all[i]);
      }
    }
    return out;
  }

  static actionTitle(action: string): string {
    if (action === ACTION_PLACED) {
      return '放在';
    }
    if (action === ACTION_LENT) {
      return '借给';
    }
    if (action === ACTION_RETURNED) {
      return '还回来了';
    }
    if (action === ACTION_TAKEN) {
      return '带走了';
    }
    return action;
  }

  static ownerTitle(owner: string): string {
    if (owner === OWNER_FAMILY) {
      return '家人的';
    }
    if (owner === OWNER_OTHERS) {
      return '别人的';
    }
    return '我的';
  }

  /** 卡片主行：这样东西现在怎么样（原版 Thing.statusLine）。 */
  static statusLine(t: ThingView): string {
    if (t.latest.action === ACTION_PLACED) {
      return t.latest.place;
    }
    if (t.latest.action === ACTION_LENT) {
      const days: number = Things.daysSince(t.latest.at);
      return `借给 ${t.latest.who} · ${days <= 0 ? '今天借的' : `已 ${days} 天`}`;
    }
    if (t.latest.action === ACTION_TAKEN) {
      return t.lastPlace !== '' ? `带走了 · 最后在 ${t.lastPlace}` : '带走了';
    }
    return t.latest.place !== '' ? `已还回 · 放在 ${t.latest.place}` : '已还回';
  }

  /** 一条记录的说法（原版 ThingRecord.actionLine）。 */
  static actionLine(r: ThingRec): string {
    if (r.action === ACTION_PLACED) {
      return `放在 ${r.place}`;
    }
    if (r.action === ACTION_LENT) {
      return `借给 ${r.who}` + (r.place !== '' ? ` · 放在 ${r.place}` : '');
    }
    if (r.action === ACTION_TAKEN) {
      return '带走了';
    }
    return '还回来了' + (r.place !== '' ? ` · 放在 ${r.place}` : '');
  }

  /** 确认卡上的一句：钥匙 → 鞋柜抽屉（原版 ThingRecord.cardLine）。 */
  static cardLine(r: ThingRec): string {
    if (r.action === ACTION_PLACED) {
      return `${r.name} → ${r.place}`;
    }
    if (r.action === ACTION_LENT) {
      return `${r.name} 借给 ${r.who}`;
    }
    if (r.action === ACTION_TAKEN) {
      return `${r.name} 带走了`;
    }
    return `${r.name} 还回来了`;
  }

  static daysSince(at: number): number {
    const a: Date = new Date(at);
    const base: Date = new Date(a.getFullYear(), a.getMonth(), a.getDate());
    const n: Date = new Date();
    const today: Date = new Date(n.getFullYear(), n.getMonth(), n.getDate());
    return Math.round((today.getTime() - base.getTime()) / 86400000);
  }

  private static clean(edit: ThingEdit): ThingEdit {
    return {
      name: edit.name.trim(),
      action: edit.action,
      place: edit.place.trim(),
      who: edit.who.trim(),
      owner: edit.owner,
    };
  }

  private static findName(f: ThingsFile, name: string): ThingRow | undefined {
    const n: string = name.trim().toLowerCase();
    for (let i = 0; i < f.things.length; i++) {
      const t: ThingRow = f.things[i];
      if (t.deleted) {
        continue;
      }
      if (t.name.toLowerCase() === n) {
        return t;
      }
      for (let j = 0; j < t.aliases.length; j++) {
        if (t.aliases[j].toLowerCase() === n) {
          return t;
        }
      }
    }
    return undefined;
  }

  /** 把记录挂到某样东西上；target 为空就新建一样（顺手把名字记成别名）。 */
  private static attach(f: ThingsFile, row: ThingRec, target: ThingRow | undefined): string {
    const now: number = Date.now();
    const names: string[] = [];
    if (target !== undefined) {
      for (let i = 0; i < target.aliases.length; i++) {
        names.push(target.aliases[i]);
      }
      names.push(target.name);
    }
    for (let i = 0; i < row.aliases.length; i++) {
      names.push(row.aliases[i]);
    }
    names.push(row.name);
    const merged: string[] = [];
    for (let i = 0; i < names.length; i++) {
      if (names[i] !== '' && !merged.includes(names[i])) {
        merged.push(names[i]);
      }
    }
    if (target === undefined) {
      const id: string = Things.newId(f, 't');
      const keep: string[] = [];
      for (let i = 0; i < merged.length; i++) {
        if (merged[i] !== row.name) {
          keep.push(merged[i]);
        }
      }
      f.things.push({
        id: id, name: row.name, aliases: keep, owner: row.owner,
        createdAt: now, updatedAt: now, deleted: false,
      });
      return id;
    }
    const keep2: string[] = [];
    for (let i = 0; i < merged.length; i++) {
      if (merged[i] !== target.name) {
        keep2.push(merged[i]);
      }
    }
    target.aliases = keep2;
    target.owner = row.owner;
    target.updatedAt = now;
    return target.id;
  }

  private static applyEdit(r: ThingRec, e: ThingEdit): ThingRec {
    return {
      id: r.id, thingId: r.thingId, name: e.name, action: e.action, place: e.place, who: e.who,
      owner: e.owner, at: r.at, sourceLineId: r.sourceLineId, sourceText: r.sourceText,
      status: r.status, origin: r.origin, explicit: r.explicit, sameAsId: r.sameAsId,
      createdAt: r.createdAt, acceptedAt: r.acceptedAt, aliases: r.aliases,
    };
  }

  /** 确认一条（原版 acceptRow 的归并规则：改名按新名字归并；有 sameAs 时 asNew=true 就新建一样）。 */
  static accept(ctx: common.Context, recordId: string, edit: ThingEdit | undefined, asNew: boolean): void {
    const f: ThingsFile = Things.load(ctx);
    let idx: number = -1;
    for (let i = 0; i < f.records.length; i++) {
      if (f.records[i].id === recordId && f.records[i].status === STATUS_PENDING) {
        idx = i;
        break;
      }
    }
    if (idx < 0) {
      return;
    }
    const old: ThingRec = f.records[idx];
    const e: ThingEdit = edit === undefined ? {
      name: old.name, action: old.action, place: old.place, who: old.who, owner: old.owner,
    } : Things.clean(edit);
    if (e.name === '') {
      return;
    }
    const row: ThingRec = Things.applyEdit(old, e);
    let target: ThingRow | undefined = undefined;
    if (row.name !== old.name) {
      target = Things.findName(f, row.name);
    } else if (old.sameAsId !== '') {
      if (!asNew) {
        for (let i = 0; i < f.things.length; i++) {
          if (f.things[i].id === old.sameAsId && !f.things[i].deleted) {
            target = f.things[i];
            break;
          }
        }
      }
    } else if (old.thingId !== '') {
      for (let i = 0; i < f.things.length; i++) {
        if (f.things[i].id === old.thingId && !f.things[i].deleted) {
          target = f.things[i];
          break;
        }
      }
    }
    const tid: string = Things.attach(f, row, target);
    const now: number = Date.now();
    f.records[idx] = {
      id: row.id, thingId: tid, name: row.name, action: row.action, place: row.place, who: row.who,
      owner: row.owner, at: row.at, sourceLineId: row.sourceLineId, sourceText: row.sourceText,
      status: STATUS_ACCEPTED, origin: row.origin, explicit: row.explicit, sameAsId: '',
      createdAt: row.createdAt, acceptedAt: now, aliases: row.aliases,
    };
    Things.save(ctx, f);
    log('thing_accept', `${recordId}->${tid}:${row.name}:${row.action}`);
  }

  static ignore(ctx: common.Context, recordId: string): void {
    const f: ThingsFile = Things.load(ctx);
    for (let i = 0; i < f.records.length; i++) {
      if (f.records[i].id === recordId && f.records[i].status === STATUS_PENDING) {
        f.records[i].status = STATUS_IGNORED;
        Things.save(ctx, f);
        log('thing_ignore', recordId);
        return;
      }
    }
  }

  static setAll(ctx: common.Context, ids: string[], status: string): number {
    let n: number = 0;
    for (let i = 0; i < ids.length; i++) {
      if (status === STATUS_ACCEPTED) {
        Things.accept(ctx, ids[i], undefined, false);
        n++;
      } else {
        Things.ignore(ctx, ids[i]);
        n++;
      }
    }
    log('thing_set_all', `${status}:${n}`);
    return n;
  }

  /** 手动添加：直接入库（Accepted），记下来源与原话。 */
  static add(ctx: common.Context, drafts: ThingDraft[], origin: string, sourceText: string): number {
    if (drafts.length === 0) {
      return 0;
    }
    const now: number = Date.now();
    const f: ThingsFile = Things.load(ctx);
    for (let i = 0; i < drafts.length; i++) {
      const d: ThingDraft = drafts[i];
      const e: ThingEdit = Things.clean({
        name: d.name, action: d.action, place: d.place, who: d.who, owner: d.owner,
      });
      if (e.name === '') {
        continue;
      }
      const id: string = Things.newId(f, 'r');
      const row: ThingRec = rec(id, '', e.name, e.action, e.place, e.who, e.owner, now, '',
        sourceText, STATUS_ACCEPTED, origin, false, '', now, now);
      let target: ThingRow | undefined = undefined;
      if (d.thingId !== '') {
        for (let j = 0; j < f.things.length; j++) {
          if (f.things[j].id === d.thingId && !f.things[j].deleted) {
            target = f.things[j];
            break;
          }
        }
      }
      if (target === undefined) {
        target = Things.findName(f, e.name);
      }
      row.thingId = Things.attach(f, row, target);
      f.records.push(row);
    }
    Things.save(ctx, f);
    log('thing_add', `${drafts.length}:${origin}`);
    return drafts.length;
  }

  /** 借出的东西点「已还」：新增一条 Returned（Typed），place 可空。 */
  static markReturned(ctx: common.Context, thingId: string, place: string): void {
    const f: ThingsFile = Things.load(ctx);
    const views: ThingView[] = Things.catalog(f);
    let view: ThingView | undefined = undefined;
    for (let i = 0; i < views.length; i++) {
      if (views[i].id === thingId) {
        view = views[i];
        break;
      }
    }
    if (view === undefined || view.latest.action !== ACTION_LENT) {
      return;
    }
    const now: number = Date.now();
    const id: string = Things.newId(f, 'r');
    f.records.push(rec(id, thingId, view.name, ACTION_RETURNED, place.trim(), '', view.owner, now,
      '', '', STATUS_ACCEPTED, ORIGIN_TYPED, false, '', now, now));
    for (let i = 0; i < f.things.length; i++) {
      if (f.things[i].id === thingId) {
        f.things[i].updatedAt = now;
        break;
      }
    }
    Things.save(ctx, f);
    log('thing_returned', thingId);
  }

  static rename(ctx: common.Context, thingId: string, name: string): void {
    const n: string = name.trim();
    if (n === '') {
      return;
    }
    const f: ThingsFile = Things.load(ctx);
    for (let i = 0; i < f.things.length; i++) {
      const t: ThingRow = f.things[i];
      if (t.id !== thingId) {
        continue;
      }
      const keep: string[] = [];
      for (let j = 0; j < t.aliases.length; j++) {
        if (t.aliases[j] !== n && !keep.includes(t.aliases[j])) {
          keep.push(t.aliases[j]);
        }
      }
      if (t.name !== n && !keep.includes(t.name)) {
        keep.push(t.name);
      }
      t.name = n;
      t.aliases = keep;
      t.updatedAt = Date.now();
      Things.save(ctx, f);
      log('thing_rename', `${thingId}:${n}`);
      return;
    }
  }

  static setOwner(ctx: common.Context, thingId: string, owner: string): void {
    const f: ThingsFile = Things.load(ctx);
    for (let i = 0; i < f.things.length; i++) {
      if (f.things[i].id === thingId) {
        f.things[i].owner = owner;
        f.things[i].updatedAt = Date.now();
        Things.save(ctx, f);
        return;
      }
    }
  }

  /** 改一条已确认的记录；改了名字就按新名字归并。 */
  static editRecord(ctx: common.Context, recordId: string, edit: ThingEdit): void {
    const e: ThingEdit = Things.clean(edit);
    if (e.name === '') {
      return;
    }
    const f: ThingsFile = Things.load(ctx);
    let idx: number = -1;
    for (let i = 0; i < f.records.length; i++) {
      if (f.records[i].id === recordId && f.records[i].status === STATUS_ACCEPTED) {
        idx = i;
        break;
      }
    }
    if (idx < 0) {
      return;
    }
    const old: ThingRec = f.records[idx];
    const row: ThingRec = Things.applyEdit(old, e);
    let target: ThingRow | undefined = undefined;
    if (old.name !== row.name) {
      target = Things.findName(f, row.name);
    } else if (old.thingId !== '') {
      for (let i = 0; i < f.things.length; i++) {
        if (f.things[i].id === old.thingId && !f.things[i].deleted) {
          target = f.things[i];
          break;
        }
      }
    }
    row.thingId = Things.attach(f, row, target);
    f.records[idx] = row;
    Things.save(ctx, f);
    Things.removeEmpty(ctx, old.thingId);
    log('thing_edit_record', `${recordId}->${row.thingId}`);
  }

  /** 删掉一条记录后，这样东西没有已确认记录了，就连东西一起删（原版 removeEmpty）。 */
  private static removeEmpty(ctx: common.Context, thingId: string): void {
    if (thingId === '') {
      return;
    }
    const f: ThingsFile = Things.load(ctx);
    let alive: boolean = false;
    for (let i = 0; i < f.records.length; i++) {
      if (f.records[i].thingId === thingId && f.records[i].status === STATUS_ACCEPTED) {
        alive = true;
        break;
      }
    }
    if (alive) {
      return;
    }
    Things.deleteThingNow(f, thingId);
    Things.save(ctx, f);
    log('thing_remove_empty', thingId);
  }

  private static deleteThingNow(f: ThingsFile, thingId: string): void {
    const keep: ThingRec[] = [];
    for (let i = 0; i < f.records.length; i++) {
      if (f.records[i].thingId !== thingId) {
        keep.push(f.records[i]);
      }
    }
    f.records = keep;
    for (let i = 0; i < f.records.length; i++) {
      if (f.records[i].sameAsId === thingId) {
        f.records[i].sameAsId = '';
      }
    }
    for (let i = 0; i < f.things.length; i++) {
      if (f.things[i].id === thingId) {
        f.things[i].deleted = true;
        f.things[i].updatedAt = Date.now();
        break;
      }
    }
  }

  static deleteRecord(ctx: common.Context, recordId: string): void {
    const f: ThingsFile = Things.load(ctx);
    let thingId: string = '';
    const keep: ThingRec[] = [];
    for (let i = 0; i < f.records.length; i++) {
      if (f.records[i].id === recordId) {
        thingId = f.records[i].thingId;
      } else {
        keep.push(f.records[i]);
      }
    }
    f.records = keep;
    Things.save(ctx, f);
    if (thingId !== '') {
      Things.removeEmpty(ctx, thingId);
    }
    log('thing_delete_record', recordId);
  }

  static deleteThing(ctx: common.Context, thingId: string): void {
    const f: ThingsFile = Things.load(ctx);
    Things.deleteThingNow(f, thingId);
    Things.save(ctx, f);
    log('thing_delete', thingId);
  }

  /**
   * 入库一条自动抽出来的记录（原版 propose）：同一位置不重复记、2 小时内的同名同动作算重复、
   * 迟到的旧原话不覆盖较新的待确认事实。
   */
  static propose(ctx: common.Context, row: ThingRec): ThingRec | undefined {
    const f: ThingsFile = Things.load(ctx);
    for (let i = 0; i < f.records.length; i++) {
      const r: ThingRec = f.records[i];
      if (r.status !== STATUS_ACCEPTED || r.action !== ACTION_PLACED || r.place !== row.place) {
        continue;
      }
      if (r.name === row.name) {
        log('thing_propose_dup_place', row.name);
        return undefined;
      }
    }
    let dup: ThingRec | undefined = undefined;
    for (let i = 0; i < f.records.length; i++) {
      const r: ThingRec = f.records[i];
      if (r.status === STATUS_PENDING && r.name === row.name && r.action === row.action &&
        Math.abs(row.at - r.at) <= 2 * 3600000) {
        dup = r;
        break;
      }
    }
    if (dup !== undefined && dup.at > row.at) {
      return undefined;
    }
    let id: string = '';
    if (dup === undefined) {
      id = Things.newId(f, 'r');
      row.id = id;
      row.createdAt = Date.now();
      f.records.push(row);
    } else {
      id = dup.id;
      row.id = id;
      row.createdAt = dup.createdAt;
      for (let i = 0; i < f.records.length; i++) {
        if (f.records[i].id === id) {
          f.records[i] = row;
          break;
        }
      }
    }
    Things.save(ctx, f);
    log('thing_propose', `${id}:${row.name}:${row.action}`);
    return row;
  }

  /** 允许/停用自动检测；关掉时把水位推到最新一句，重新打开也不补旧原话。 */
  static setAutoDetect(ctx: common.Context, on: boolean, maxLineId: number): void {
    const st: ThingState = Things.loadState(ctx);
    if (st.enabled === on) {
      return;
    }
    st.enabled = on;
    st.watermark = Math.max(st.watermark, maxLineId);
    st.revision = st.revision + 1;
    st.failures = 0;
    st.failedEnd = 0;
    Things.saveState(ctx, st);
    log('thing_auto_detect', `${on}:${st.watermark}`);
  }

  /** 首页/寻物页显示用：把时间写成「今天 14:20 / 12-13 09:05」。 */
  static stamp(at: number): string {
    const d: Date = new Date(at);
    const hh: string = `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
    const days: number = Things.daysSince(at);
    if (days === 0) {
      return `今天 ${hh}`;
    }
    if (days === 1) {
      return `昨天 ${hh}`;
    }
    return `${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${hh}`;
  }
}
