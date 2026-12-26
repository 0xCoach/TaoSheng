/**
 * #242 整理技能内核（对齐原版 skills：SkillContract / SkillJson / SkillFiles / SkillSchedule）。
 *
 * 技能 = 一份说明：什么时候跑、用哪些记录、卡片有哪些字段、给大模型的要求；不含程序。
 * 官方五条内置在代码里只读；用户开关/时间/推送/模型在 files/skills/overrides.json；
 * 提示词改动在 files/skills/prompts/<id>.md；我的版本/自建技能在 files/skills/mine/<id>/；
 * 技能卡在 files/skills/cards.json，运行记录在 files/skills/runs.json。
 * 全部是用户数据，自动纳入备份；技能卡与提示词不含任何私有密钥。
 */
import { preferences } from '@kit.ArkData';
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { STORE_NAME } from './Settings';

export interface BuiltinSkillDef {
  id: string;
  name: string;
  summary: string;
  trigger: string;
  fields: string;
  enabledByDefault: boolean;
}

/** 只为兼容 #241 设置页/旧自测的摘要定义；完整结构化定义见 BUILTINS。 */
export const BUILTIN_SKILLS: BuiltinSkillDef[] = [
  { id: 'meeting', name: '会议速记', summary: '把有明确议题的多人讨论整理成会议卡', trigger: '说完自动识别', fields: '议题、结论先行、分点要点、决定、行动项、参与的人、关键原话', enabledByDefault: true },
  { id: 'evening_note', name: '收工打卡', summary: '用自己的记录回看今天做了什么', trigger: '每天 18:00', fields: '今天做了什么、推进到哪、明天计划、一句收工话', enabledByDefault: true },
  { id: 'weekly', name: '每周回顾', summary: '按主题回看本周进展、未完事项与下周安排', trigger: '周日 21:00', fields: '这周一句话、本周进展、还挂着的事、下周留意', enabledByDefault: true },
  { id: 'mood_diary', name: '情绪日记', summary: '从自己的明确情绪表达里，温和地回看今天', trigger: '每天 22:15', fields: '一句话、情绪、起因、我的原话、给自己的一句话', enabledByDefault: true },
  { id: 'class_notes', name: '课堂笔记', summary: '整理大学课堂的主题、要点、作业和待查问题', trigger: '说完自动识别', fields: '本节课主题、课堂要点、老师强调、作业与截止时间、没听懂待查', enabledByDefault: false }
];

export interface SkillFieldDef {
  key: string;
  label: string;
  type: string;
  hint: string;
  required: boolean;
}

export interface SkillGateDef {
  minSpeakers: number;
  minSpanMinutes: number;
  minLines: number;
  countVoiceInput: boolean;
  scenes: string[];
}

export interface SkillDef {
  id: string;
  name: string;
  summary: string;
  icon: string;
  origin: string;        // Builtin | Mine
  version: number;
  enabled: boolean;
  triggerType: string;   // Daily | AfterDigest | Manual
  triggerMinutes: number;
  weekdays: number[];
  minGapMinutes: number;
  range: string;         // Day | Week | SinceLastRun
  speakers: string;      // All | MeOnly
  includeLines: boolean;
  fields: SkillFieldDef[];
  maxCardsPerDay: number;
  push: boolean;
  presetId: string;      // '' = 跟随整理模型
  gate: SkillGateDef | null;
  order: number;
  promptCustomized: boolean;
  upstreamUpdated: boolean;
  sourceId: string;
  sourceVersion: number;
}

export interface SkillPushWindow {
  start: number;
  end: number;
}

export interface SkillGateLine {
  startAt: number;
  endAt: number;
  speaker: string;
  voiceInput: boolean;
  meeting: boolean;
}

export interface SkillRunResult {
  kind: string;      // cards | nothing | failed
  cards: SkillCard[];
  reason: string;
  retryable: boolean;
  discarded: number;
}

export interface SkillStatus {
  running: boolean;
  lastRunAt: number;
  lastResult: string;
  lastFailed: boolean;
  lastTrigger: string;
  nextRunAt: number;
  tokens30d: number;
  lastCardCount: number;
}

export interface CardQuote {
  lineId: string;
  speaker: string;
  at: number;
  text: string;
}

export interface SkillValue {
  text?: string;
  items?: string[];
  quotes?: CardQuote[];
  number?: number;
  unit?: string;
  checked?: boolean[];
  rating?: number;
  sections?: string[];
}

export interface SkillCard {
  id: string;
  skillId: string;
  skillName: string;
  icon: string;
  date: string;
  at: number;
  endAt: number;         // 0 = 无结束时间
  entity: string;
  title: string;
  summary: string;
  fields: SkillFieldDef[];
  values: Record<string, SkillValue>;
  evidenceLineIds: string[];
  generatedAt: number;
  manual: boolean;
  edited: boolean;
  deletedAt: number;
  /** 原版 phoneNotificationPending：待推送时段开窗后合并发通知的卡片标志（#243）。 */
  phoneNotificationPending?: boolean;
  originalValues?: Record<string, SkillValue>;
  originalTitle?: string;
  originalSummary?: string;
}

export interface SkillRunRec {
  id: string;
  skillId: string;
  date: string;
  at: number;
  trigger: string;       // auto | manual | trial | event_manual
  result: string;        // cards | nothing | failed
  detail: string;
  cardCount: number;
  discarded: number;
  tokens: number;
}

interface OverrideRec {
  enabled?: boolean;
  push?: boolean;
  scheduleMinutes?: number;
  scheduleWeekdays?: number[];
  presetId?: string;
  pushStart?: number;
  pushEnd?: number;
}

interface CardsFile {
  cards: SkillCard[];
}

interface RunsFile {
  runs: SkillRunRec[];
}

interface MineFile {
  def: SkillDef;
}

const BUILTINS: SkillDef[] = [
  {
    id: 'meeting', name: '会议速记', summary: '把有明确议题的多人讨论整理成会议卡', icon: 'meeting', origin: 'Builtin',
    version: 2, enabled: true, triggerType: 'AfterDigest', triggerMinutes: 0, weekdays: [], minGapMinutes: 60,
    range: 'SinceLastRun', speakers: 'All', includeLines: true,
    fields: [
      { key: 'topic', label: '议题', type: 'Text', hint: '具体在讨论什么', required: true },
      { key: 'conclusion', label: '结论先行', type: 'Paragraph', hint: '先写有依据的结论，未定则说明未定', required: true },
      { key: 'points', label: '分点要点', type: 'Bullets', hint: '按议题归纳，不逐句复述', required: false },
      { key: 'decisions', label: '决定', type: 'Bullets', hint: '只写明确达成的决定', required: false },
      { key: 'actions', label: '行动项', type: 'Checklist', hint: '写清谁做什么，别人的行动不是我的待办', required: false },
      { key: 'people', label: '参与的人', type: 'Tags', hint: '只列有依据的参与者，不猜人名', required: false },
      { key: 'quotes', label: '关键原话', type: 'Quotes', hint: '最多三条，仅提供对应行号', required: false }
    ],
    maxCardsPerDay: 8, push: false, presetId: '',
    gate: { minSpeakers: 2, minSpanMinutes: 10, minLines: 20, countVoiceInput: false, scenes: ['会议'] },
    order: 0, promptCustomized: false, upstreamUpdated: false, sourceId: '', sourceVersion: 0
  },
  {
    id: 'evening_note', name: '收工打卡', summary: '用自己的记录回看今天做了什么', icon: 'sunset', origin: 'Builtin',
    version: 1, enabled: true, triggerType: 'Daily', triggerMinutes: 1080, weekdays: [], minGapMinutes: 60,
    range: 'Day', speakers: 'MeOnly', includeLines: true,
    fields: [
      { key: 'done', label: '今天做了什么', type: 'Bullets', hint: '只写我做的事情，相似内容合并', required: true },
      { key: 'progress', label: '推进到哪', type: 'Paragraph', hint: '明确进度和仍未解决的部分', required: false },
      { key: 'tomorrow', label: '明天计划', type: 'Checklist', hint: '只写本人明确说过的计划，不替本人安排', required: false },
      { key: 'line', label: '一句收工话', type: 'Text', hint: '克制、具体，不鸡汤', required: false }
    ],
    maxCardsPerDay: 1, push: true, presetId: '', gate: null,
    order: 1, promptCustomized: false, upstreamUpdated: false, sourceId: '', sourceVersion: 0
  },
  {
    id: 'weekly', name: '每周回顾', summary: '按主题回看本周进展、未完事项与下周安排', icon: 'calendar_week', origin: 'Builtin',
    version: 3, enabled: true, triggerType: 'Daily', triggerMinutes: 1260, weekdays: [7], minGapMinutes: 60,
    range: 'Week', speakers: 'All', includeLines: false,
    fields: [
      { key: 'one_line', label: '这周一句话', type: 'Text', hint: '客观概括本周有依据的主线', required: true },
      { key: 'highlights', label: '本周进展', type: 'Bullets', hint: '按主题合并同一事项的多次记录，最多3个重点，写清本周变化与结果；用户标星的事项优先纳入，不逐事件罗列', required: false },
      { key: 'todo_review', label: '还挂着的事', type: 'Bullets', hint: '只列未完成且需继续跟进的事项，合并重复记录；已完成的放入本周进展', required: false },
      { key: 'next_week', label: '下周留意', type: 'Bullets', hint: '只写已有计划和确需继续跟进的事项', required: false }
    ],
    maxCardsPerDay: 1, push: true, presetId: '', gate: null,
    order: 2, promptCustomized: false, upstreamUpdated: false, sourceId: '', sourceVersion: 0
  },
  {
    id: 'mood_diary', name: '情绪日记', summary: '从自己的明确情绪表达里，温和地回看今天', icon: 'heart', origin: 'Builtin',
    version: 1, enabled: true, triggerType: 'Daily', triggerMinutes: 1335, weekdays: [], minGapMinutes: 60,
    range: 'Day', speakers: 'MeOnly', includeLines: true,
    fields: [
      { key: 'one_line', label: '一句话', type: 'Text', hint: '只概括有本人原话依据的情绪', required: true },
      { key: 'feelings', label: '情绪', type: 'Tags', hint: '仅本人明确表达过的情绪', required: false },
      { key: 'causes', label: '起因', type: 'Bullets', hint: '依据原话写起因；主观推断用可能或像是', required: false },
      { key: 'quotes', label: '我的原话', type: 'Quotes', hint: '仅引用标为我的明确情绪表达，最多3条', required: false },
      { key: 'to_self', label: '给自己的一句话', type: 'Text', hint: '温和、具体、不说教、不鸡汤', required: false }
    ],
    maxCardsPerDay: 1, push: false, presetId: '', gate: null,
    order: 3, promptCustomized: false, upstreamUpdated: false, sourceId: '', sourceVersion: 0
  },
  {
    id: 'class_notes', name: '课堂笔记', summary: '整理大学课堂的主题、要点、作业和待查问题', icon: 'bulb', origin: 'Builtin',
    version: 1, enabled: false, triggerType: 'AfterDigest', triggerMinutes: 0, weekdays: [], minGapMinutes: 60,
    range: 'SinceLastRun', speakers: 'All', includeLines: true,
    fields: [
      { key: 'topic', label: '本节课主题', type: 'Text', hint: '用一句话说明本节课主要讲什么', required: true },
      { key: 'points', label: '课堂要点', type: 'Bullets', hint: '归纳实际讲到的概念、论证和例子', required: true },
      { key: 'emphasis', label: '老师强调', type: 'Bullets', hint: '记录老师明确强调的重点、易错点或考试提示', required: false },
      { key: 'homework', label: '作业与截止时间', type: 'Checklist', hint: '只写明确布置的作业，有明确截止时间时用全角竖线分隔作业和截止时间', required: false },
      { key: 'questions', label: '没听懂，待查', type: 'Bullets', hint: '列出仍未解释的问题或需要核对的术语', required: false }
    ],
    maxCardsPerDay: 8, push: false, presetId: '',
    gate: { minSpeakers: 1, minSpanMinutes: 12, minLines: 24, countVoiceInput: false, scenes: [] },
    order: 5, promptCustomized: false, upstreamUpdated: false, sourceId: '', sourceVersion: 0
  }
];

const PROMPTS: Map<string, string> = new Map<string, string>([
  ['meeting', '只有多人围绕具体议题、持续约十分钟以上的讨论才算会议。先核对说话人、讨论内容与时间跨度；闲聊、看视频、单人自言自语、带“⌨ 语音输入”的打字内容（即使是在和别人聊天）都不算，拿不准就不出卡并说明原因。不要把媒体里的人当成现场参会者。\n结论先行，再分点记录议题、决定和行动项；没有形成结论就如实写尚未确定，不补写决定。行动项必须写清“谁做什么”，别人要做的不算我的待办；身份不明就注明待确认，不猜名字。参与人只列有原话依据的身份。\n同一场讨论沿用已有卡的 entity，给出真实起止时间；引用最多三条，只提交行号。内容不足则返回空卡片，不为了出卡凑会议。'],
  ['evening_note', '只写我本人的工作和事情，以明确标为“我”的原话为依据。事件标题与条目只帮助理解上下文，不能把别人的工作、建议或计划归到我身上。今天几乎没有本人原话，或内容不足以说明做了什么，就不出卡，nothing_reason 写“今天记录太少”。\n把今天实际做过的相似事情合并成简短要点，区分已经完成、正在推进和尚未开始，不把想法写成成果。推进情况有多少依据就写多少；明天计划只记我明确提出的安排，不自动延续别人的待办，也不凭空给建议。\n最后一句收工话要克制、具体，不夸大、不鸡汤，不推测心情。没有依据的可选项留空，一天只生成一张收工卡。'],
  ['weekly', '范围从本周一到所选日期，根据本周事件、每日回顾、待办状态和用户标星清单，写一份按主题呈现的周报，不按日期或逐事件罗列。\n\n这周一句话：只写一句有依据的主线，不重复后面的细节。\n本周进展：最多3个重点，按项目推进、生活安排等实际主题合并同一事项的多次讨论，采用“主题：本周的变化或结果”的简短写法。不要每次会议、每段录音各占一条，也不要为了凑3条编造。已完成事项放在这里。趋势只有多天证据支持时才可融入，不把事件跨度当说话时长，不推测情绪或作心理诊断。\n还挂着的事：只保留确实未完成且需要继续跟进的事项，写清当前状态或卡点；不要再次列出已完成事项。没有就省略。\n下周留意：只写已有安排、明确承诺和有依据的后续计划，避免重复“还挂着的事”的同一句话；没有安排就省略。\n\n用户本周标星（starredAt在本周，事件可能更早）的事项优先融入对应主题。按状态变更时间、后续事件和每日回顾判断标星后的进展，不把标星前完成说成后来的成果；没有后续依据就说明尚无新进展。不能把模型important当用户标星。\n分清谁提到、谁负责，不把别人的经历写成我的成果，不把建议、讨论或计划当作完成。摘要只做列表导读，不复制“这周一句话”。不生成逐事件环境清单或声音统计，声音印象由本地真实记录显示。材料不足就不出卡，不补造空白日期。'],
  ['mood_diary', '只在明确标为“我”的原话中出现本人当下的明确情绪表达时出卡，例如“好烦”“太开心了”“累死了”。他人说的话、身份未确认的原话、转述他人情绪、假设举例或仅讨论情绪概念都不能作为依据。事件摘要中的情绪标签也不能替代本人原话。\n没有符合条件的原话（包括没有本人原话）就不出卡：cards 为空，nothing_reason 固定写“今天没有明显的情绪表达”。不要为了凑日记编造情绪。\n一天最多一张。one_line 简短概括今天明确表达过的感受；feelings 只列有依据的情绪；causes 只写原话支持的起因，无依据留空，主观推断必须用“可能 / 像是”。不诊断、不评判，不推断人格、疾病或心理状态。\nquotes 只给本人明确情绪表达的 L 行号，最多 3 条，不抄写原文；evidence 至少包含一条这样的原话行号。to_self 写一句温和、具体的话，不说教、不鸡汤、不替本人下结论或安排任务。其余没有依据的可选字段留空。'],
]);

export const BLANK_PROMPT: string = '从这天的记录里找出 ______ 相关的内容，整理成一张卡。\n只写有原话依据的内容；没有相关内容就不出卡。';

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function openPrefs(ctx: common.Context): preferences.Preferences {
  return preferences.getPreferencesSync(ctx, { name: STORE_NAME });
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const n: number = fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf.slice(0, n)));
}

function writeText(path: string, text: string): void {
  const slash: number = path.lastIndexOf('/');
  if (slash > 0) {
    ensureDir(path.substring(0, slash));
  }
  const tmp: string = `${path}.tmp`;
  const f: fileIo.File = fileIo.openSync(tmp,
    fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(f.fd, text);
  fileIo.closeSync(f);
  try {
    if (fileIo.accessSync(path)) {
      fileIo.unlinkSync(path);
    }
  } catch (e) {
  }
  fileIo.renameSync(tmp, path);
}

function ensureDir(path: string): void {
  if (!fileIo.accessSync(path)) {
    fileIo.mkdirSync(path, true);
  }
}

function cloneDef(d: SkillDef): SkillDef {
  const f: SkillFieldDef[] = [];
  for (let i = 0; i < d.fields.length; i++) {
    const x: SkillFieldDef = d.fields[i];
    f.push({ key: x.key, label: x.label, type: x.type, hint: x.hint, required: x.required });
  }
  let g: SkillGateDef | null = null;
  if (d.gate !== null) {
    g = {
      minSpeakers: d.gate.minSpeakers, minSpanMinutes: d.gate.minSpanMinutes,
      minLines: d.gate.minLines, countVoiceInput: d.gate.countVoiceInput,
      scenes: d.gate.scenes.slice()
    };
  }
  return {
    id: d.id, name: d.name, summary: d.summary, icon: d.icon, origin: d.origin, version: d.version,
    enabled: d.enabled, triggerType: d.triggerType, triggerMinutes: d.triggerMinutes, weekdays: d.weekdays.slice(),
    minGapMinutes: d.minGapMinutes, range: d.range, speakers: d.speakers, includeLines: d.includeLines,
    fields: f, maxCardsPerDay: d.maxCardsPerDay, push: d.push, presetId: d.presetId, gate: g,
    order: d.order, promptCustomized: d.promptCustomized, upstreamUpdated: d.upstreamUpdated,
    sourceId: d.sourceId, sourceVersion: d.sourceVersion
  };
}

function normalizeDef(raw: SkillDef): SkillDef {
  const d: SkillDef = cloneDef(raw);
  if (d.fields === undefined || d.fields === null) {
    d.fields = [];
  }
  if (d.weekdays === undefined || d.weekdays === null) {
    d.weekdays = [];
  }
  if (d.presetId === undefined || d.presetId === null) {
    d.presetId = '';
  }
  if (d.sourceId === undefined || d.sourceId === null) {
    d.sourceId = '';
  }
  if (d.sourceVersion === undefined || d.sourceVersion === null) {
    d.sourceVersion = 0;
  }
  if (d.triggerType === undefined || d.triggerType === '') {
    d.triggerType = 'Manual';
  }
  if (d.minGapMinutes === undefined) {
    d.minGapMinutes = 60;
  }
  if (d.range === undefined) {
    d.range = 'Day';
  }
  if (d.speakers === undefined) {
    d.speakers = 'All';
  }
  if (d.origin === undefined) {
    d.origin = 'Mine';
  }
  if (d.gate === undefined) {
    d.gate = null;
  }
  return d;
}

export function newSkillId(): string {
  return `my_${Date.now().toString(36)}${Math.floor(Math.random() * 1296).toString(36)}`;
}

export function blankSkill(): SkillDef {
  return {
    id: newSkillId(), name: '', summary: '', icon: 'star', origin: 'Mine', version: 1, enabled: true,
    triggerType: 'Manual', triggerMinutes: 21 * 60, weekdays: [], minGapMinutes: 60,
    range: 'Day', speakers: 'All', includeLines: true,
    fields: [
      { key: 'one_line', label: '一句话', type: 'Text', hint: '用一句话概括', required: true },
      { key: 'points', label: '要点', type: 'Bullets', hint: '列出值得记下的几点', required: false }
    ],
    maxCardsPerDay: 1, push: false, presetId: '', gate: null, order: 20,
    promptCustomized: false, upstreamUpdated: false, sourceId: '', sourceVersion: 0
  };
}

export function fieldTypeName(type: string): string {
  if (type === 'Text') { return '一句话'; }
  if (type === 'Paragraph') { return '一段话'; }
  if (type === 'Bullets') { return '要点'; }
  if (type === 'Quotes') { return '原话'; }
  if (type === 'Number') { return '数字'; }
  if (type === 'Tags') { return '标签'; }
  if (type === 'Checklist') { return '清单'; }
  if (type === 'Rating') { return '评分'; }
  return type;
}

export const SKILL_ICONS: string[] = ['star', 'chat', 'heart', 'bulb', 'mic', 'meeting', 'sunset', 'calendar_week', 'review', 'timeline'];
export const FIELD_TYPES: string[] = ['Text', 'Paragraph', 'Bullets', 'Checklist', 'Quotes', 'Tags', 'Number', 'Rating'];

export class Skills {
  private static defs: SkillDef[] | null = null;
  private static running: Set<string> = new Set<string>();

  static root(ctx: common.Context): string {
    return `${ctx.filesDir}/skills`;
  }

  static keyOf(id: string): string {
    return `skill_on_${id}`;
  }

  private static overridePath(ctx: common.Context): string {
    return `${Skills.root(ctx)}/overrides.json`;
  }

  static promptPath(ctx: common.Context, id: string): string {
    return `${Skills.root(ctx)}/prompts/${id}.md`;
  }

  static mineDir(ctx: common.Context, id: string): string {
    return `${Skills.root(ctx)}/mine/${id}`;
  }

  private static cardsPath(ctx: common.Context): string {
    return `${Skills.root(ctx)}/cards.json`;
  }

  private static runsPath(ctx: common.Context): string {
    return `${Skills.root(ctx)}/runs.json`;
  }

  private static readOverrides(ctx: common.Context): Record<string, OverrideRec> {
    try {
      const p: string = Skills.overridePath(ctx);
      if (!fileIo.accessSync(p)) {
        return {};
      }
      return JSON.parse(readText(p)) as Record<string, OverrideRec>;
    } catch (e) {
      return {};
    }
  }

  private static writeOverrides(ctx: common.Context, all: Record<string, OverrideRec>): void {
    writeText(Skills.overridePath(ctx), JSON.stringify(all, null, 2));
  }

  private static legacyPref(ctx: common.Context, d: SkillDef): boolean {
    try {
      const p: preferences.Preferences = openPrefs(ctx);
      return p.getSync(Skills.keyOf(d.id), d.enabled) as boolean;
    } catch (e) {
      return d.enabled;
    }
  }

  /** 重新合并官方 + 我的版本 + overrides；所有写操作之后调用。 */
  static reload(ctx: common.Context): SkillDef[] {
    const out: SkillDef[] = [];
    for (let i = 0; i < BUILTINS.length; i++) {
      out.push(cloneDef(BUILTINS[i]));
    }
    try {
      const mineRoot: string = `${Skills.root(ctx)}/mine`;
      if (fileIo.accessSync(mineRoot)) {
        const ids: string[] = fileIo.listFileSync(mineRoot).slice().sort();
        for (let i = 0; i < ids.length; i++) {
          const id: string = ids[i];
          if (!id.startsWith('my_')) {
            continue;
          }
          const sp: string = `${mineRoot}/${id}/skill.json`;
          const pp: string = `${mineRoot}/${id}/prompt.md`;
          try {
            if (!fileIo.accessSync(sp) || !fileIo.accessSync(pp)) {
              continue;
            }
            const raw: SkillDef = JSON.parse(readText(sp)) as SkillDef;
            const d: SkillDef = normalizeDef(raw);
            if (d.id !== id || d.origin !== 'Mine') {
              continue;
            }
            d.promptCustomized = false;
            d.upstreamUpdated = false;
            if (d.sourceId !== '') {
              for (let k = 0; k < out.length; k++) {
                if (out[k].id === d.sourceId) {
                  d.upstreamUpdated = out[k].version > d.sourceVersion;
                  break;
                }
              }
            }
            out.push(d);
          } catch (e) {
            // 单个损坏的自建技能不阻止其它技能加载，也不覆盖损坏文件。
          }
        }
      }
    } catch (e) {
    }
    const ov: Record<string, OverrideRec> = Skills.readOverrides(ctx);
    for (let i = 0; i < out.length; i++) {
      const d: SkillDef = out[i];
      if (d.origin === 'Builtin') {
        d.enabled = Skills.legacyPref(ctx, d);
      }
      const o: OverrideRec | undefined = ov[d.id];
      if (o !== undefined) {
        if (o.enabled !== undefined) {
          d.enabled = o.enabled;
        }
        if (o.push !== undefined) {
          d.push = o.push;
        }
        if (o.presetId !== undefined) {
          d.presetId = o.presetId;
        }
        if (d.triggerType === 'Daily' && o.scheduleMinutes !== undefined) {
          d.triggerMinutes = o.scheduleMinutes;
          if (o.scheduleWeekdays !== undefined) {
            d.weekdays = o.scheduleWeekdays.slice();
          }
        }
      }
      try {
        if (fileIo.accessSync(Skills.promptPath(ctx, d.id))) {
          d.promptCustomized = true;
        }
      } catch (e) {
      }
    }
    out.sort((a: SkillDef, b: SkillDef) => a.order !== b.order ? a.order - b.order : (a.id < b.id ? -1 : 1));
    Skills.defs = out;
    return out;
  }

  static list(ctx: common.Context): SkillDef[] {
    if (Skills.defs === null) {
      return Skills.reload(ctx);
    }
    const out: SkillDef[] = [];
    for (let i = 0; i < Skills.defs.length; i++) {
      out.push(cloneDef(Skills.defs[i]));
    }
    return out;
  }

  private static current(ctx: common.Context): SkillDef[] {
    if (Skills.defs === null) {
      Skills.reload(ctx);
    }
    return Skills.defs as SkillDef[];
  }

  static byId(ctx: common.Context, id: string): SkillDef | undefined {
    const arr: SkillDef[] = Skills.current(ctx);
    for (let i = 0; i < arr.length; i++) {
      if (arr[i].id === id) {
        return cloneDef(arr[i]);
      }
    }
    return undefined;
  }

  static builtinDefOf(id: string): SkillDef | undefined {
    for (let i = 0; i < BUILTINS.length; i++) {
      if (BUILTINS[i].id === id) {
        return cloneDef(BUILTINS[i]);
      }
    }
    return undefined;
  }

  static defOf(id: string): BuiltinSkillDef | undefined {
    for (let i = 0; i < BUILTIN_SKILLS.length; i++) {
      if (BUILTIN_SKILLS[i].id === id) {
        return BUILTIN_SKILLS[i];
      }
    }
    return undefined;
  }

  static indexOf(id: string): number {
    for (let i = 0; i < BUILTIN_SKILLS.length; i++) {
      if (BUILTIN_SKILLS[i].id === id) {
        return i;
      }
    }
    return -1;
  }

  static isEnabled(ctx: common.Context, id: string): boolean {
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    return d !== undefined ? d.enabled : false;
  }

  /** 五个内置技能的开关（设置首页「开了 N 个」沿用）。 */
  static states(ctx: common.Context): boolean[] {
    const out: boolean[] = [];
    for (let i = 0; i < BUILTIN_SKILLS.length; i++) {
      out.push(Skills.isEnabled(ctx, BUILTIN_SKILLS[i].id));
    }
    return out;
  }

  private static change(ctx: common.Context, id: string, fn: (o: OverrideRec) => void): void {
    const arr: SkillDef[] = Skills.current(ctx);
    let exist: boolean = false;
    for (let i = 0; i < arr.length; i++) {
      if (arr[i].id === id) {
        exist = true;
        break;
      }
    }
    if (!exist) {
      return;
    }
    const all: Record<string, OverrideRec> = Skills.readOverrides(ctx);
    let o: OverrideRec = all[id];
    if (o === undefined) {
      o = {};
    }
    fn(o);
    all[id] = o;
    Skills.writeOverrides(ctx, all);
    Skills.reload(ctx);
  }

  static setEnabled(ctx: common.Context, id: string, on: boolean): void {
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    if (d === undefined) {
      return;
    }
    // 兼容旧入口：先写 preferences 同步缓存，再写 overrides 作为主事实源。
    try {
      const p: preferences.Preferences = openPrefs(ctx);
      p.putSync(Skills.keyOf(id), on);
      p.flush(() => {
      });
    } catch (e) {
    }
    if (d.origin === 'Mine') {
      d.enabled = on;
      Skills.saveMineDef(ctx, d);
    } else {
      Skills.change(ctx, id, (o: OverrideRec) => {
        o.enabled = on;
      });
    }
    Skills.notify();
  }

  static setPush(ctx: common.Context, id: string, on: boolean): void {
    Skills.change(ctx, id, (o: OverrideRec) => {
      o.push = on;
    });
  }

  static setPreset(ctx: common.Context, id: string, presetId: string): void {
    Skills.change(ctx, id, (o: OverrideRec) => {
      o.presetId = presetId;
    });
  }

  static setSchedule(ctx: common.Context, id: string, minutes: number, weekdays: number[]): void {
    const m: number = Math.max(0, Math.min(1439, Math.floor(minutes)));
    Skills.change(ctx, id, (o: OverrideRec) => {
      o.scheduleMinutes = m;
      o.scheduleWeekdays = weekdays.slice();
    });
  }

  static pushWindowOf(ctx: common.Context, id: string): SkillPushWindow | null {
    const o: OverrideRec | undefined = Skills.readOverrides(ctx)[id];
    if (o === undefined || o.pushStart === undefined || o.pushEnd === undefined) {
      return null;
    }
    if (o.pushStart < 0 || o.pushStart > 1439 || o.pushEnd < 0 || o.pushEnd > 1439 || o.pushStart === o.pushEnd) {
      return null;
    }
    return { start: o.pushStart, end: o.pushEnd };
  }

  static setPushWindow(ctx: common.Context, id: string, w: SkillPushWindow | null): void {
    Skills.change(ctx, id, (o: OverrideRec) => {
      if (w === null || w.start === w.end) {
        o.pushStart = undefined;
        o.pushEnd = undefined;
      } else {
        o.pushStart = w.start;
        o.pushEnd = w.end;
      }
    });
  }

  /** 官方默认要求；我的版本取 default.md，没有则当前 prompt。 */
  static defaultPrompt(ctx: common.Context, id: string): string {
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    if (d === undefined) {
      return '';
    }
    if (d.origin === 'Mine') {
      try {
        const p: string = `${Skills.mineDir(ctx, id)}/default.md`;
        if (fileIo.accessSync(p)) {
          return readText(p);
        }
      } catch (e) {
      }
    }
    return Skills.prompt(ctx, id);
  }

  static prompt(ctx: common.Context, id: string): string {
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    if (d === undefined) {
      return '';
    }
    try {
      const p: string = Skills.promptPath(ctx, id);
      if (fileIo.accessSync(p)) {
        return readText(p);
      }
    } catch (e) {
    }
    if (d.origin === 'Mine') {
      try {
        return readText(`${Skills.mineDir(ctx, id)}/prompt.md`);
      } catch (e) {
        return '';
      }
    }
    const bp: string | undefined = PROMPTS.get(id);
    return bp !== undefined ? bp : '';
  }

  static savePrompt(ctx: common.Context, id: string, text: string): boolean {
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    if (d === undefined || text.trim() === '') {
      return false;
    }
    try {
      if (d.origin === 'Mine') {
        writeText(`${Skills.mineDir(ctx, id)}/prompt.md`, text.trim());
      } else {
        writeText(Skills.promptPath(ctx, id), text.trim());
      }
      Skills.reload(ctx);
      Skills.notify();
      return true;
    } catch (e) {
      return false;
    }
  }

  static resetPrompt(ctx: common.Context, id: string): void {
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    if (d === undefined) {
      return;
    }
    try {
      const p: string = Skills.promptPath(ctx, id);
      if (fileIo.accessSync(p)) {
        fileIo.unlinkSync(p);
      }
      if (d.origin === 'Mine') {
        const def: string = Skills.defaultPrompt(ctx, id);
        writeText(`${Skills.mineDir(ctx, id)}/prompt.md`, def);
      }
    } catch (e) {
    }
    Skills.reload(ctx);
    Skills.notify();
  }

  private static saveMineDef(ctx: common.Context, d: SkillDef): boolean {
    try {
      const dir: string = Skills.mineDir(ctx, d.id);
      ensureDir(dir);
      writeText(`${dir}/skill.json`, JSON.stringify(d, null, 2));
      return true;
    } catch (e) {
      return false;
    }
  }

  /** 官方技能复制成我的版本：official 不动；重名自动 my_<id>_2..。 */
  static copyAsMine(ctx: common.Context, id: string): string {
    const src: SkillDef | undefined = Skills.byId(ctx, id);
    if (src === undefined || src.origin !== 'Builtin') {
      return '';
    }
    const arr: SkillDef[] = Skills.current(ctx);
    let target: string = `my_${id}`;
    let n: number = 2;
    let exists: boolean = true;
    while (exists) {
      exists = false;
      for (let i = 0; i < arr.length; i++) {
        if (arr[i].id === target) {
          exists = true;
          break;
        }
      }
      try {
        if (fileIo.accessSync(Skills.mineDir(ctx, target))) {
          exists = true;
        }
      } catch (e) {
      }
      if (exists) {
        target = `my_${id}_${n}`;
        n++;
      }
    }
    const copy: SkillDef = cloneDef(src);
    copy.id = target;
    copy.name = `${src.name}（我的版本）`;
    copy.origin = 'Mine';
    copy.promptCustomized = false;
    copy.upstreamUpdated = false;
    copy.gate = null;
    copy.sourceId = id;
    copy.sourceVersion = src.version;
    try {
      const dir: string = Skills.mineDir(ctx, target);
      ensureDir(dir);
      writeText(`${dir}/skill.json`, JSON.stringify(copy, null, 2));
      writeText(`${dir}/prompt.md`, Skills.prompt(ctx, id));
      writeText(`${dir}/default.md`, Skills.defaultPrompt(ctx, id));
      const w: SkillPushWindow | null = Skills.pushWindowOf(ctx, id);
      if (w !== null) {
        Skills.setPushWindow(ctx, target, w);
      }
      Skills.reload(ctx);
      Skills.notify();
      return target;
    } catch (e) {
      return '';
    }
  }

  static validateMine(s: SkillDef, prompt: string): string {
    if (s.name.trim() === '') {
      return '给技能起个名字';
    }
    if (s.fields.length === 0) {
      return '卡片上至少要有一项内容';
    }
    for (let i = 0; i < s.fields.length; i++) {
      const f: SkillFieldDef = s.fields[i];
      if (f.label.trim() === '') {
        return '每一项内容都要有名字';
      }
      if (!/^[a-z][a-z0-9_]*$/.test(f.key)) {
        return '内容项英文标识只能用小写字母、数字和下划线';
      }
      for (let j = 0; j < i; j++) {
        if (s.fields[j].key === f.key) {
          return '内容项英文标识不能重复';
        }
      }
    }
    if (prompt.trim() === '') {
      return '要求不能为空';
    }
    if (s.range !== 'Day' && s.range !== 'Week' && s.range !== 'SinceLastRun') {
      return '记录范围无效';
    }
    return '';
  }

  static saveMine(ctx: common.Context, s: SkillDef, prompt: string): string {
    if (s.origin !== 'Mine' || !s.id.startsWith('my_')) {
      return '只能保存我的版本';
    }
    const err: string = Skills.validateMine(s, prompt);
    if (err !== '') {
      return err;
    }
    const old: SkillDef | undefined = Skills.byId(ctx, s.id);
    const next: SkillDef = cloneDef(s);
    next.name = s.name.trim();
    next.summary = s.summary.trim() === '' ? next.name : s.summary.trim();
    next.enabled = s.enabled;
    if (s.speakers === 'MeOnly') {
      next.includeLines = true;
    }
    next.presetId = '';
    next.order = old !== undefined ? old.order : 20;
    next.origin = 'Mine';
    let changedFields: boolean = old === undefined;
    if (old !== undefined) {
      changedFields = JSON.stringify(old.fields) !== JSON.stringify(next.fields);
      next.sourceId = old.sourceId;
      next.sourceVersion = old.sourceVersion;
      next.gate = old.sourceId !== '' ? old.gate : next.gate;
    }
    next.version = old !== undefined ? old.version + (changedFields ? 1 : 0) : 1;
    next.promptCustomized = false;
    next.upstreamUpdated = false;
    try {
      const dir: string = Skills.mineDir(ctx, next.id);
      ensureDir(dir);
      writeText(`${dir}/skill.json`, JSON.stringify(next, null, 2));
      writeText(`${dir}/prompt.md`, prompt.trim());
      if (!fileIo.accessSync(`${dir}/default.md`)) {
        writeText(`${dir}/default.md`, prompt.trim());
      }
      const all: Record<string, OverrideRec> = Skills.readOverrides(ctx);
      if (all[next.id] !== undefined) {
        all[next.id] = {};
        Skills.writeOverrides(ctx, all);
      }
      const pp: string = Skills.promptPath(ctx, next.id);
      if (fileIo.accessSync(pp)) {
        fileIo.unlinkSync(pp);
      }
      Skills.reload(ctx);
      Skills.notify();
      return '';
    } catch (e) {
      return `没保存成功（${e}）`;
    }
  }

  static deleteMine(ctx: common.Context, id: string): boolean {
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    if (d === undefined || d.origin !== 'Mine') {
      return false;
    }
    try {
      const dir: string = Skills.mineDir(ctx, id);
      if (fileIo.accessSync(dir)) {
        fileIo.rmdirSync(dir);
      }
      const pp: string = Skills.promptPath(ctx, id);
      if (fileIo.accessSync(pp)) {
        fileIo.unlinkSync(pp);
      }
      const all: Record<string, OverrideRec> = Skills.readOverrides(ctx);
      if (all[id] !== undefined) {
        all[id] = {};
        Skills.writeOverrides(ctx, all);
      }
      // 已出的卡保留，清理运行状态。
      Skills.running.delete(id);
      Skills.reload(ctx);
      Skills.notify();
      return true;
    } catch (e) {
      return false;
    }
  }

  static triggerText(d: SkillDef): string {
    if (d.triggerType === 'AfterDigest') {
      return '说完自动识别';
    }
    if (d.triggerType === 'Manual') {
      return '手动生成';
    }
    return `${Skills.weekdayText(d.weekdays)} ${Skills.hm(d.triggerMinutes)}`;
  }

  static weekdayText(days: number[]): string {
    if (days.length === 0 || days.length === 7) {
      return '每天';
    }
    const has = (n: number): boolean => days.indexOf(n) >= 0;
    if (days.length === 5 && has(1) && has(2) && has(3) && has(4) && has(5)) {
      return '工作日';
    }
    if (days.length === 2 && has(6) && has(7)) {
      return '周末';
    }
    const names: string[] = ['一', '二', '三', '四', '五', '六', '日'];
    const sorted: number[] = days.slice().sort((a: number, b: number) => a - b);
    let s: string = '每周';
    for (let i = 0; i < sorted.length; i++) {
      s += `${i === 0 ? '' : '、'}${names[Math.max(0, Math.min(6, sorted[i] - 1))]}`;
    }
    return s;
  }

  static hm(minutes: number): string {
    const m: number = Math.max(0, Math.min(1439, Math.floor(minutes)));
    return `${Math.floor(m / 60)}:${pad2(m % 60)}`;
  }

  static windowLabel(w: SkillPushWindow | null): string {
    if (w === null || w.start === w.end) {
      return '全天';
    }
    return w.end < w.start ? `${Skills.hm(w.start)}–次日 ${Skills.hm(w.end)}` : `${Skills.hm(w.start)}–${Skills.hm(w.end)}`;
  }

  /** 某日期 00:00 的毫秒。 */
  static dayStart(date: string): number {
    const p: string[] = date.split('-');
    if (p.length !== 3) {
      return Date.now();
    }
    return new Date(Number(p[0]), Number(p[1]) - 1, Number(p[2]), 0, 0, 0, 0).getTime();
  }

  static dateOf(ms: number): string {
    const d: Date = new Date(ms);
    return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
  }

  static shiftDate(date: string, days: number): string {
    const t: number = Skills.dayStart(date);
    const d: Date = new Date(t);
    d.setDate(d.getDate() + days);
    return Skills.dateOf(d.getTime());
  }

  /** 周几：1=周一..7=周日。 */
  static weekdayOf(date: string): number {
    const w: number = new Date(Skills.dayStart(date)).getDay();
    return w === 0 ? 7 : w;
  }

  static mondayOf(date: string): string {
    return Skills.shiftDate(date, -(Skills.weekdayOf(date) - 1));
  }

  /** 未来下一次触发时间；Manual/AfterDigest 无固定下次，返回 0。 */
  static nextRunAt(d: SkillDef, from: number): number {
    if (d.triggerType !== 'Daily') {
      return 0;
    }
    const base: number = Skills.dayStart(Skills.dateOf(from));
    for (let i = 0; i < 9; i++) {
      const dayMs: number = base + i * 86400000;
      const date: string = Skills.dateOf(dayMs);
      const wd: number = Skills.weekdayOf(date);
      if (d.weekdays.length > 0 && d.weekdays.indexOf(wd) < 0) {
        continue;
      }
      const at: number = dayMs + d.triggerMinutes * 60000;
      if (at > from) {
        return at;
      }
    }
    return 0;
  }

  static isRunning(id: string): boolean {
    return Skills.running.has(id);
  }

  static setRunning(id: string, on: boolean): void {
    if (on) {
      Skills.running.add(id);
    } else {
      Skills.running.delete(id);
    }
  }

  // ---------- 运行记录 ----------

  static runs(ctx: common.Context): SkillRunRec[] {
    try {
      const p: string = Skills.runsPath(ctx);
      if (!fileIo.accessSync(p)) {
        return [];
      }
      const r: RunsFile = JSON.parse(readText(p)) as RunsFile;
      return r.runs !== undefined && r.runs !== null ? r.runs : [];
    } catch (e) {
      return [];
    }
  }

  static addRun(ctx: common.Context, r: SkillRunRec): void {
    const all: SkillRunRec[] = Skills.runs(ctx);
    all.push(r);
    const cutoff: number = Date.now() - 35 * 86400000;
    const kept: SkillRunRec[] = [];
    for (let i = 0; i < all.length; i++) {
      if (all[i].at >= cutoff) {
        kept.push(all[i]);
      }
    }
    const doc: RunsFile = { runs: kept };
    try {
      writeText(Skills.runsPath(ctx), JSON.stringify(doc));
    } catch (e) {
    }
  }

  static status(ctx: common.Context, id: string, now: number = Date.now()): SkillStatus {
    const d: SkillDef | undefined = Skills.byId(ctx, id);
    const runs: SkillRunRec[] = Skills.runs(ctx);
    let lastRunAt: number = 0;
    let lastResult: string = '';
    let lastFailed: boolean = false;
    let lastTrigger: string = '';
    let lastCardCount: number = 0;
    let tokens: number = 0;
    for (let i = 0; i < runs.length; i++) {
      const r: SkillRunRec = runs[i];
      if (r.skillId !== id) {
        continue;
      }
      if (r.at >= now - 30 * 86400000) {
        tokens += r.tokens;
      }
      const trial: boolean = r.trigger === 'trial';
      if (!trial && r.at >= lastRunAt) {
        lastRunAt = r.at;
        lastResult = r.detail;
        lastFailed = r.result === 'failed';
        lastTrigger = r.trigger;
        lastCardCount = r.cardCount;
      }
    }
    return {
      running: Skills.isRunning(id), lastRunAt: lastRunAt, lastResult: lastResult, lastFailed: lastFailed,
      lastTrigger: lastTrigger, nextRunAt: d !== undefined ? Skills.nextRunAt(d, now) : 0,
      tokens30d: tokens, lastCardCount: lastCardCount
    };
  }

  static statusLine(ctx: common.Context, id: string): string {
    const st: SkillStatus = Skills.status(ctx, id);
    if (st.running) {
      return '正在运行…';
    }
    if (st.lastRunAt > 0 && st.lastResult !== '') {
      const d: Date = new Date(st.lastRunAt);
      return `${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())} ${st.lastResult}`;
    }
    return '';
  }

  // ---------- 技能卡 ----------

  private static normalizeCard(c: SkillCard): SkillCard {
    if (c.values === undefined || c.values === null) {
      c.values = {};
    }
    if (c.fields === undefined || c.fields === null) {
      c.fields = [];
    }
    if (c.evidenceLineIds === undefined || c.evidenceLineIds === null) {
      c.evidenceLineIds = [];
    }
    if (c.endAt === undefined) {
      c.endAt = 0;
    }
    if (c.deletedAt === undefined) {
      c.deletedAt = 0;
    }
    if (c.edited === undefined) {
      c.edited = false;
    }
    if (c.manual === undefined) {
      c.manual = false;
    }
    if (c.entity === undefined || c.entity === null) {
      c.entity = '';
    }
    if (c.phoneNotificationPending === undefined) {
      c.phoneNotificationPending = false;
    }
    return c;
  }

  static allCards(ctx: common.Context, includeDeleted: boolean = false): SkillCard[] {
    try {
      const p: string = Skills.cardsPath(ctx);
      if (!fileIo.accessSync(p)) {
        return [];
      }
      const doc: CardsFile = JSON.parse(readText(p)) as CardsFile;
      const out: SkillCard[] = [];
      if (doc.cards !== undefined && doc.cards !== null) {
        for (let i = 0; i < doc.cards.length; i++) {
          const c: SkillCard = Skills.normalizeCard(doc.cards[i]);
          if (includeDeleted || c.deletedAt === 0) {
            out.push(c);
          }
        }
      }
      return out;
    } catch (e) {
      return [];
    }
  }

  private static writeCards(ctx: common.Context, cards: SkillCard[]): void {
    const doc: CardsFile = { cards: cards };
    writeText(Skills.cardsPath(ctx), JSON.stringify(doc));
  }

  static cardsOfDay(ctx: common.Context, date: string): SkillCard[] {
    const all: SkillCard[] = Skills.allCards(ctx, false);
    const out: SkillCard[] = [];
    for (let i = 0; i < all.length; i++) {
      if (all[i].date === date) {
        out.push(all[i]);
      }
    }
    out.sort((a: SkillCard, b: SkillCard) => a.at - b.at);
    return out;
  }

  static cardsOfSkillDay(ctx: common.Context, skillId: string, date: string, includeDeleted: boolean = false): SkillCard[] {
    const all: SkillCard[] = Skills.allCards(ctx, includeDeleted);
    const out: SkillCard[] = [];
    for (let i = 0; i < all.length; i++) {
      if (all[i].skillId === skillId && all[i].date === date) {
        out.push(all[i]);
      }
    }
    return out;
  }

  static cardById(ctx: common.Context, id: string): SkillCard | undefined {
    const all: SkillCard[] = Skills.allCards(ctx, true);
    for (let i = 0; i < all.length; i++) {
      if (all[i].id === id) {
        return all[i];
      }
    }
    return undefined;
  }

  static replaceCards(ctx: common.Context, cards: SkillCard[]): void {
    Skills.writeCards(ctx, cards);
    Skills.notify();
  }

  static upsertCards(ctx: common.Context, cards: SkillCard[]): void {
    const all: SkillCard[] = Skills.allCards(ctx, true);
    for (let i = 0; i < cards.length; i++) {
      const c: SkillCard = cards[i];
      let hit: boolean = false;
      for (let j = 0; j < all.length; j++) {
        if (all[j].id === c.id) {
          all[j] = c;
          hit = true;
          break;
        }
      }
      if (!hit) {
        all.push(c);
      }
    }
    Skills.writeCards(ctx, all);
    Skills.notify();
  }

  static deleteCard(ctx: common.Context, id: string): void {
    const all: SkillCard[] = Skills.allCards(ctx, true);
    console.info(`[TAOSHENG] skill_card_delete=${id}`);
    for (let i = 0; i < all.length; i++) {
      if (all[i].id === id) {
        all[i].deletedAt = Date.now();
        all[i].phoneNotificationPending = false;
      }
    }
    Skills.writeCards(ctx, all);
    Skills.notify();
  }

  static editCard(ctx: common.Context, id: string, title: string, summary: string,
    values: Record<string, SkillValue>): boolean {
    const all: SkillCard[] = Skills.allCards(ctx, true);
    for (let i = 0; i < all.length; i++) {
      const c: SkillCard = all[i];
      if (c.id !== id) {
        continue;
      }
      if (!c.edited) {
        c.originalValues = JSON.parse(JSON.stringify(c.values)) as Record<string, SkillValue>;
        c.originalTitle = c.title;
        c.originalSummary = c.summary;
      }
      c.title = title.trim();
      c.summary = summary.trim();
      c.values = values;
      c.edited = true;
      Skills.writeCards(ctx, all);
      Skills.notify();
      return true;
    }
    return false;
  }

  static restoreCard(ctx: common.Context, id: string): boolean {
    const all: SkillCard[] = Skills.allCards(ctx, true);
    for (let i = 0; i < all.length; i++) {
      const c: SkillCard = all[i];
      if (c.id !== id || !c.edited || c.originalValues === undefined) {
        continue;
      }
      c.values = c.originalValues;
      c.title = c.originalTitle !== undefined ? c.originalTitle : c.title;
      c.summary = c.originalSummary !== undefined ? c.originalSummary : c.summary;
      c.edited = false;
      c.originalValues = undefined;
      c.originalTitle = undefined;
      c.originalSummary = undefined;
      Skills.writeCards(ctx, all);
      Skills.notify();
      return true;
    }
    return false;
  }

  static notify(): void {
    try {
      AppStorage.setOrCreate('skillCardSeq', Date.now());
      AppStorage.setOrCreate('skillDataSeq', Date.now());
    } catch (e) {
    }
  }

  static count(list: boolean[]): number {
    let n: number = 0;
    for (let i = 0; i < list.length; i++) {
      if (list[i]) {
        n++;
      }
    }
    return n;
  }

  static enabledCount(ctx: common.Context): number {
    return Skills.count(Skills.states(ctx));
  }

  static summaryLine(ctx: common.Context): string {
    let n: number = 0;
    const arr: SkillDef[] = Skills.current(ctx);
    for (let i = 0; i < arr.length; i++) {
      if (arr[i].enabled && arr[i].origin !== 'Core') {
        n++;
      }
    }
    return `开了 ${n} 个`;
  }

  static summaryOf(list: boolean[]): string {
    return `开了 ${Skills.count(list)} 个`;
  }
}
