/**
 * 事件文字匿名说话人标签改写 —— 对齐原版 digest/core/AnonSpeakers.kt。
 *
 * 口径（照原版，不自创）：
 * 1. 事件正文里不出现「说话人1」这类匿名标签：它只在同段录音内区分声音，读者对不上人，
 *    而部分模型会照抄原话里的标签。程序统一改写，不依赖模型遵守提示词。
 * 2. 未认出的声音里常有负责人本人，所以一般不写「对方」：只有紧跟「我和/我向……」之后
 *    的才写「对方」。并列两人写「双方」，并列多人写「几人」；单独出现按首次出现先后写
 *    「有人」「另一人」「又一人」，同一标签再次出现写「此人」。
 * 3. 「说话人」后面不跟数字的正常用词不动。
 * 4. 原始转写行（出处归属、喂模型上下文）不在此列，保留编号供标注页重判。
 */

const LABEL_G: RegExp = /说话人\s*\d+/g;
const LABEL_TEST: RegExp = /说话人\s*\d+/;
const GROUP_RE: RegExp =
  /说话人\s*\d+(?:\s*(?:与|和|跟|同|及|、|，)\s*说话人\s*\d+)+/g;
const WITH_ME_RE: RegExp =
  /我\s*(?:与|和|跟|同|向|对|给|问|告诉|请|让)\s*说话人\s*(\d+)/g;

const NAMES: string[] = ['有人', '另一人', '又一人'];

interface MatchSpan {
  start: number;
  end: number;
  rep: string;
}

/** 收集所有命中区间，从后往前替换，避免替换后位移错乱。 */
function scanReplace(text: string, re: RegExp,
  fn: (match: string, groups: string[]) => string): string {
  re.lastIndex = 0;
  const spans: MatchSpan[] = [];
  let m: RegExpExecArray | null = re.exec(text);
  while (m !== null) {
    const groups: string[] = [];
    for (let i = 1; i < m.length; i++) {
      groups.push(m[i] !== undefined ? m[i] : '');
    }
    spans.push({ start: m.index, end: m.index + m[0].length, rep: fn(m[0], groups) });
    if (m[0].length === 0) {
      re.lastIndex += 1;
    }
    m = re.exec(text);
  }
  let out: string = text;
  for (let i = spans.length - 1; i >= 0; i--) {
    out = out.substring(0, spans[i].start) + spans[i].rep + out.substring(spans[i].end);
  }
  return out;
}

function labelCount(text: string): number {
  LABEL_G.lastIndex = 0;
  let n: number = 0;
  let m: RegExpExecArray | null = LABEL_G.exec(text);
  while (m !== null) {
    n += 1;
    m = LABEL_G.exec(text);
  }
  return n;
}

function digitsOf(label: string): string {
  const d: RegExpExecArray | null = /(\d+)/.exec(label);
  return d !== null ? d[1] : '';
}

export class AnonSpeakers {
  static clean(text: string): string {
    if (text === '' || text === undefined || text === null) {
      return text;
    }
    if (!LABEL_TEST.test(text)) {
      return text;
    }
    // 并列组：正好两个标签 →「双方」，更多 →「几人」
    let grouped: string = scanReplace(text, GROUP_RE, (val: string): string => {
      return labelCount(val) === 2 ? '双方' : '几人';
    });
    // 「我和/我向……」后面的人一定不是负责人，写「对方」
    const names: Map<string, string> = new Map<string, string>();
    WITH_ME_RE.lastIndex = 0;
    let w: RegExpExecArray | null = WITH_ME_RE.exec(grouped);
    while (w !== null) {
      names.set(w[1], '对方');
      w = WITH_ME_RE.exec(grouped);
    }
    // 单标签：首次出现按顺序译「有人/另一人/又一人」，再现写「此人」
    let order: number = 0;
    grouped = scanReplace(grouped, LABEL_G, (val: string): string => {
      const id: string = digitsOf(val);
      const known: string | undefined = names.get(id);
      if (known === '对方') {
        return '对方';
      }
      if (known === undefined) {
        const nm: string = order < NAMES.length ? NAMES[order] : NAMES[NAMES.length - 1];
        order += 1;
        names.set(id, nm);
        return nm;
      }
      return '此人';
    });
    return grouped;
  }

  static cleanList(points: string[]): string[] {
    const out: string[] = [];
    for (let i = 0; i < points.length; i++) {
      out.push(AnonSpeakers.clean(points[i]));
    }
    return out;
  }

  /** pointsJson 字符串数组；解析不了原样返回。 */
  static cleanJson(json: string): string {
    if (json === '' || json === undefined || json === null) {
      return json;
    }
    if (!LABEL_TEST.test(json)) {
      return json;
    }
    try {
      const arr: string[] = JSON.parse(json) as string[];
      if (arr === undefined || arr === null) {
        return json;
      }
      const cleaned: string[] = AnonSpeakers.cleanList(arr);
      return JSON.stringify(cleaned);
    } catch (e) {
      return json;
    }
  }
}
