/**
 * N3 给医生的一页：把近 N 夜画成 A4 两页（图在前、明细在后），再交给 PdfDoc 落成 PDF。
 *
 * 画法对齐原版 DoctorPdf 的信息结构：四个数字 → 每晚作息条 → 每晚鼾声柱 → 明细表。
 * 但不用 Android Canvas，而是 OffscreenCanvas + toDataURL 出 JPEG 页；
 * 单位用默认 vp，等于按“点”排版，屏幕上 1pt≈1vp，打印出来字号就是设计值。
 *
 * 只用真实算得出来的字段：原版 DoctorPdf 的“鼾声中断”在 N6 已按 2 秒电平轨迹复刻
 * （安静 10–60 秒 → 爆响 → 30 秒内回到鼾声），明细表里有独立的“中断”列；
 * 另加“记录缺口”，缺口内没录到声音，不能算睡着。
 */
import { util } from '@kit.ArkTS';
import { PdfDoc } from './PdfDoc';
import { NightPoint, NightTrend, dayStartMs } from './NightTrend';

const M: number = 40;
const PW: number = 595;
const PH: number = 842;

const INK: string = '#2A2340';
const GRAY: string = '#7B7591';
const LINE: string = '#E7E2F0';
const CARD: string = '#F5F0FD';
const SLEEP: string = '#C3A8EE';
const SNORE: string = '#5E36A8';
const ZEBRA: string = '#FAF8FD';

export interface NightSheetPage {
  jpeg: Uint8Array;
  pxW: number;
  pxH: number;
}

export interface NightReport {
  from: string;
  to: string;
  days: number;
  /** 这段时间里有记录的夜（按起床日升序）。 */
  nights: NightPoint[];
  validCount: number;
  avgSleepMs: number;
  avgSnoreMs: number;
  coughTotal: number;
  talkTotal: number;
  awakeTotal: number;
  /** 疑似鼾声中断合计（只算可用于统计的夜）。 */
  breakTotal: number;
  /** 记录缺口合计（分钟）与出现的夜数。 */
  gapMs: number;
  gapNights: number;
  /** 翻身合计。 */
  turnTotal: number;
  /** 每晚都适用的一句统计说明。 */
  oneNight: boolean;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getHours()}:${pad2(d.getMinutes())}`;
}

function hm(ms: number): string {
  const m: number = Math.max(0, Math.floor(ms / 60000));
  return m >= 60 ? `${Math.floor(m / 60)}小时${m % 60}分` : `${m}分`;
}

const DOW: string[] = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];

function dow(ms: number): string {
  return DOW[new Date(ms).getDay()];
}

function dowOfDay(day: string): string {
  return DOW[new Date(`${day}T12:00:00`).getDay()];
}

function shortDay(day: string): string {
  return day.substring(5);
}

export class NightSheet {
  /** 汇总近 days 天的数据；只收有记录（上床/起床有效）的夜。 */
  static report(points: NightPoint[], days: number, now: number = Date.now()): NightReport {
    const fromMs: number = dayStartMs(now) - (days - 1) * 86400000;
    const nights: NightPoint[] = NightTrend.window(points, days, now);
    const valid: NightPoint[] = [];
    // 计数只在“可用于统计”的夜里累加：测试用的碎片会话（几十分钟的调试录音）里的咳嗽、
    // 说话、醒来次数不是真实夜间事件，累进来会把“9 次/晚”这种假数字送到医生手上。
    let cough: number = 0;
    let talk: number = 0;
    let awake: number = 0;
    let breaks: number = 0;
    let gapMs: number = 0;
    let gapNights: number = 0;
    let turns: number = 0;
    for (let i = 0; i < nights.length; i++) {
      if (!nights[i].valid) {
        continue;
      }
      valid.push(nights[i]);
      cough += nights[i].cough;
      talk += nights[i].talk;
      awake += nights[i].awakeCount;
      breaks += nights[i].breaks;
      gapMs += nights[i].gapMs;
      if (nights[i].gapCount > 0) {
        gapNights++;
      }
      turns += nights[i].turns;
    }
    const d: Date = new Date(fromMs);
    return {
      from: `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`,
      to: `${new Date(now).getFullYear()}-${pad2(new Date(now).getMonth() + 1)}-${pad2(new Date(now).getDate())}`,
      days: days,
      nights: nights,
      validCount: valid.length,
      avgSleepMs: NightTrend.avgSleep(nights),
      avgSnoreMs: NightTrend.avgSnore(nights),
      coughTotal: cough,
      talkTotal: talk,
      awakeTotal: awake,
      breakTotal: breaks,
      gapMs: gapMs,
      gapNights: gapNights,
      turnTotal: turns,
      oneNight: valid.length === 1,
    };
  }

  /** 出 JPEG 页。明细行少时并进第 1 页出单页，行多才拆第 2 页。 */
  static render(r: NightReport, pages: number = 2): NightSheetPage[] {
    const out: NightSheetPage[] = [];
    // 第 1 页主体是图和数字，明细表只印一次：两页都印同一张表，第 2 页会变成几乎空白的一张废纸。
    // 可用夜 ≤ 6 时表能塞进第 1 页，就出单页；更多时才拆第 2 页。
    const fits: boolean = NightSheet.validRows(r) <= 6;
    const total: number = (pages >= 2 && !fits) ? 2 : 1;
    out.push(NightSheet.renderPage(r, 1, total, fits));
    if (total === 2) {
      out.push(NightSheet.renderPage(r, 2, total, false));
    }
    return out;
  }

  /** 可用于统计的夜。 */
  private static validRows(r: NightReport): number {
    let n: number = 0;
    for (let i = 0; i < r.nights.length; i++) {
      if (r.nights[i].valid) {
        n++;
      }
    }
    return n;
  }
    private static renderPage(r: NightReport, index: number, total: number,
    withTable: boolean): NightSheetPage {
    const oc: OffscreenCanvas = new OffscreenCanvas(PW, PH);
    const ctx: OffscreenCanvasRenderingContext2D =
      oc.getContext('2d', new RenderingContextSettings(true));
    const ui: SheetPen = new SheetPen(ctx);
    ui.rect(0, 0, PW, PH, '#FFFFFF');
    if (index === 1) {
      NightSheet.pageOne(ui, r, withTable);
    } else {
      NightSheet.pageTwo(ui, r);
    }
    NightSheet.footer(ui, index, total);
    const url: string = ctx.toDataURL('image/jpeg', 0.92);
    const b64: string = url.substring(url.indexOf(',') + 1);
    const bytes: Uint8Array = new util.Base64Helper().decodeSync(b64);
    // PDF 里 Width/Height 必须等于 JPEG 真实像素；画布按 vp 建，实际像素取决于屏幕密度，
    // 所以直接从 JPEG 的 SOF 段读，不猜密度。
    const size: number[] = NightSheet.jpegSize(bytes);
    return { jpeg: bytes, pxW: size[0], pxH: size[1] };
  }

  /** 读 JPEG 宽高：扫 SOF0/SOF1/SOF2 段。 */
  static jpegSize(b: Uint8Array): number[] {
    let i: number = 2;
    while (i + 9 < b.length) {
      if (b[i] !== 0xFF) {
        i++;
        continue;
      }
      const marker: number = b[i + 1];
      if (marker === 0xC0 || marker === 0xC1 || marker === 0xC2 || marker === 0xC3) {
        const h: number = (b[i + 5] << 8) | b[i + 6];
        const w: number = (b[i + 7] << 8) | b[i + 8];
        return [w, h];
      }
      if (marker === 0xD8 || marker === 0xD9 || (marker >= 0xD0 && marker <= 0xD7)) {
        i += 2;
        continue;
      }
      const len: number = (b[i + 2] << 8) | b[i + 3];
      i += 2 + len;
    }
    return [PW, PH];
  }

  /** 直接落 PDF 文件字节。 */
  static pdf(r: NightReport, pages: NightSheetPage[]): Uint8Array {
    const doc: PdfDoc = new PdfDoc();
    for (let i = 0; i < pages.length; i++) {
      doc.addPage(pages[i].jpeg, pages[i].pxW, pages[i].pxH);
    }
    return doc.build();
  }

  // ---------- 第 1 页 ----------
  private static pageOne(ui: SheetPen, r: NightReport, withTable: boolean): void {
    let y: number = M + 18;
    ui.text('睡眠记录', M, y, 20, INK, true);
    ui.text(`${r.from} 至 ${r.to}`, PW - M, y, 10, GRAY, false, 'right');
    y += 18;
    const span: number = r.nights.length;
    ui.text(`最近 ${r.days} 天里有记录 ${span} 晚` +
      (r.validCount !== span ? `，其中可用于统计 ${r.validCount} 晚` : ''), M, y, 9.5, GRAY);
    y += 16;
    if (span === 0) {
      ui.text('这段时间没有夜里记录。', M, y + 20, 11, INK);
      return;
    }

    // 四个数字
    const gap: number = 10;
    const cw: number = (PW - 2 * M - 3 * gap) / 4;
    const ch: number = 64;
    const cards: string[][] = [
      [r.oneNight ? '睡眠' : '平均睡眠', r.avgSleepMs > 0 ? hm(r.avgSleepMs) : '—', `可用 ${r.validCount} 晚`],
      ['疑似鼾声', r.validCount > 0 ? `${Math.round(r.avgSnoreMs / 60000)} 分/晚` : '—',
        r.avgSleepMs > 0 ? `占睡眠 ${Math.round(r.avgSnoreMs * 100 / r.avgSleepMs)}%` : ''],
      ['咳嗽/清嗓', r.validCount > 0 ? `${Math.round(r.coughTotal / Math.max(1, r.validCount))} 次/晚` : `${r.coughTotal} 次`,
        `共 ${r.coughTotal} 次`],
      ['夜间人声', r.validCount > 0 ? `${Math.round(r.talkTotal / Math.max(1, r.validCount))} 段/晚` : `${r.talkTotal} 段`,
        `夜里醒来 ${r.awakeTotal} 次`],
    ];
    for (let i = 0; i < cards.length; i++) {
      const x: number = M + i * (cw + gap);
      ui.roundRect(x, y, cw, ch, CARD, 10);
      ui.text(cards[i][0], x + 10, y + 16, 8.5, GRAY);
      ui.text(cards[i][1], x + 10, y + 38, 15, INK, true);
      if (cards[i][2] !== '') {
        ui.text(cards[i][2], x + 10, y + 54, 7.5, GRAY);
      }
    }
    y += ch + 16;

    // 中断/缺口：这两项决定“这份记录能不能用于判断睡眠呼吸”，不能塞进四卡的小字里。
    const extra: string[] = [];
    if (r.breakTotal > 0) {
      extra.push(`疑似鼾声中断 ${r.breakTotal} 次` +
        (r.validCount > 1 ? `（平均 ${(r.breakTotal / Math.max(1, r.validCount)).toFixed(1)} 次/晚）` : ''));
    }
    if (r.gapNights > 0) {
      extra.push(`记录缺口 ${Math.round(r.gapMs / 60000)} 分钟（${r.gapNights} 晚，缺口内没有声音，未计入睡眠）`);
    }
    if (r.turnTotal > 0) {
      extra.push(`翻身 ${Math.round(r.turnTotal / Math.max(1, r.validCount))} 次/晚`);
    }
    if (extra.length > 0) {
      ui.text(extra.join(' · '), M, y, 8.5, INK);
      y += 16;
    }

    // 图上只画可用于统计的夜：调试碎片夜画进来只会让医生看到一排“短条”然后问这是什么。
    const shown: NightPoint[] = [];
    for (let i = 0; i < r.nights.length; i++) {
      if (r.nights[i].valid) {
        shown.push(r.nights[i]);
      }
    }
    // 每晚作息
    ui.text('每晚作息', M, y, 11, INK, true);
    NightSheet.legend(ui, y, [[SLEEP, '有记录的时间'], [SNORE, '其中疑似鼾声']]);
    y += 14;
    y = NightSheet.sleepChart(ui, shown, y);
    y += 18;

    if (shown.length >= 2) {
      ui.text('每晚疑似鼾声（分钟）', M, y, 11, INK, true);
      y += 10;
      y = NightSheet.snoreChart(ui, shown, y);
      y += 18;
    }

    // 说明
    ui.wrap('睡眠＝入睡到起床之间真正睡着的时间（扣掉半夜醒着）；入睡、起床按“最后动手机”的信号定位，' +
      '只有连续记录满 1 小时的夜才画进来。' +
      (r.nights.length > shown.length ? `另有 ${r.nights.length - shown.length} 晚记录太短，未列入。` : ''),
      M, y, PW - 2 * M, 8, GRAY);
    y += 26;

    if (withTable) {
      y = NightSheet.table(ui, r, y, PH - M - 34);
    }
  }

  // ---------- 第 2 页 ----------
  private static pageTwo(ui: SheetPen, r: NightReport): void {
    const y: number = M + 18;
    ui.text('每晚明细', M, y, 16, INK, true);
    ui.text(`${r.from} 至 ${r.to}`, PW - M, y, 10, GRAY, false, 'right');
    NightSheet.table(ui, r, y + 20, PH - M - 34);
  }

  /** 有记录的夜一晚一行；返回底部 y。 */
  private static table(ui: SheetPen, r: NightReport, top: number, bottom: number): number {
    const cols: string[] = ['日期', '星期', '上床', '入睡', '起床', '时长', '鼾声', '中断', '咳嗽', '人声', '醒来'];
    const widths: number[] = [52, 30, 40, 40, 40, 66, 48, 32, 32, 32, 30];
    let y: number = top;
    const rowH: number = 19;
    ui.roundRect(M, y, PW - 2 * M, rowH, CARD, 6);
    let x: number = M + 8;
    for (let i = 0; i < cols.length; i++) {
      ui.text(cols[i], x, y + 12.5, 8.5, INK, true);
      x += widths[i];
    }
    y += rowH;
    let shown: number = 0;
    const rows: NightPoint[] = [];
    for (let i = 0; i < r.nights.length; i++) {
      if (r.nights[i].valid) {
        rows.push(r.nights[i]);
      }
    }
    for (let i = 0; i < rows.length; i++) {
      if (y + rowH > bottom) {
        break;
      }
      const n: NightPoint = rows[i];
      if (i % 2 === 1) {
        ui.rect(M, y, PW - 2 * M, rowH, ZEBRA);
      }
      const cells: string[] = [
        shortDay(n.day), dow(n.dayMs), clock(n.bedMs),
        `${n.onsetEstimated ? '~' : ''}${clock(n.onsetMs)}`,
        `${n.wakeEstimated ? '~' : ''}${clock(n.wakeMs)}`,
        hm(n.sleepMs), `${Math.round(n.snoreMs / 60000)} 分`, `${n.breaks}`, `${n.cough}`, `${n.talk}`, `${n.awakeCount}`,
      ];
      x = M + 8;
      for (let k = 0; k < cells.length; k++) {
        ui.text(cells[k], x, y + 12.5, 8.5, k === 0 ? GRAY : INK);
        x += widths[k];
      }
      y += rowH;
      shown++;
    }
    ui.line(M, y, PW - M, y, LINE, 0.6);
    y += 16;
    if (shown < rows.length) {
      y = ui.wrap(`表格只列最近 ${shown} 晚，其余在 App 里看。`, M, y, PW - 2 * M, 8, GRAY) + 6;
    }
    const skipped: number = r.nights.length - rows.length;
    if (skipped > 0) {
      y = ui.wrap(`另有 ${skipped} 晚记录不足 1 小时（开机调试或临时试录），不列入明细。`, M, y, PW - 2 * M, 8, GRAY) + 6;
    }
    y = ui.wrap('入睡＝上床后第一段连续 15 分钟安静（若更早有鼾声则以鼾声为准）；' +
      '起床＝晚上最后一次动手机（拿起、亮屏超过 30 秒、拔掉充电线）的时刻，之后又睡回去的不算。' +
      '带 ~ 的是没有足够信号、按记录起止估计的值。', M, y, PW - 2 * M, 8, GRAY) + 6;
    y = ui.wrap('疑似鼾声中断＝打鼾时安静 10–60 秒，随后被一声明显的喘气/爆响打断、30 秒内又回到鼾声；' +
      '这是呼吸暂停的声学形态，但只是筛查线索，不是诊断。记录缺口＝同一夜两段录音之间超过 5 分钟的空档，' +
      '缺口里没录到声音，不能当睡着。', M, y, PW - 2 * M, 8, GRAY) + 6;
    y = ui.wrap('由手机麦克风自动统计，仅供参考，不是医疗检查结果；鼾声、咳嗽都是“疑似”，' +
      '受手机位置、背景响声和两人同床影响。', M, y, PW - 2 * M, 8, GRAY);
    return y;
  }

  /** 一晚一行：上床→起床的条，鼾声段涂深色，醒来超过 2 分钟的断开。 */
  private static sleepChart(ui: SheetPen, nights: NightPoint[], top: number): number {
    const left: number = M + 52;
    const right: number = PW - M;
    const from: number = 2 * 60;
    const to: number = 18 * 60;
    const xOf = (ms: number): number => {
      const m: number = Math.min(to, Math.max(from, NightTrend.eveningMinutes(ms)));
      return left + (m - from) * (right - left) / (to - from);
    };
    const row: number = Math.min(22, Math.max(8, 300 / Math.max(1, nights.length)));
    const bar: number = row * 0.62;
    const bottom: number = top + 10 + row * nights.length;
    for (let h = 20; h <= 36; h += 2) {
      const gx: number = left + (h - 20) * 60 * (right - left) / (to - from);
      ui.line(gx, top + 6, gx, bottom, LINE, 0.6);
      ui.text(`${h % 24}:00`, gx, top + 4, 7, GRAY, false, 'center');
    }
    for (let i = 0; i < nights.length; i++) {
      const n: NightPoint = nights[i];
      const cy: number = top + 10 + row * i + row / 2;
      if (i % 2 === 1) {
        ui.rect(M, cy - row / 2, right - M, row, ZEBRA);
      }
      ui.text(`${shortDay(n.day)} ${dowOfDay(n.day)}`, M, cy + 2.6, 7, GRAY);
      const alpha: number = n.valid ? 1 : 0.42;
      // 条 = 入睡 → 起床（原版口径）：先画一根浅条表示“在床上”，
      // 再把醒着的时间挖白，最后按“鼾声占记录时长”的比例从条头铺深色（不伪造事件位置）。
      const keep: number = n.recordedMs > 0 ? Math.min(1, n.snoreMs / n.recordedMs) : 0;
      const xa0: number = xOf(n.onsetMs);
      const xb0: number = Math.max(xa0 + 1, xOf(n.wakeMs));
      ui.roundRectAlpha(xa0, cy - bar / 2, xb0 - xa0, bar, SLEEP, bar / 2, alpha * 0.45);
      for (let k = 0; k + 1 < n.segs.length; k += 2) {
        const a: number = n.segs[k];
        const b: number = n.segs[k + 1];
        const xa: number = xOf(Math.max(a, n.onsetMs));
        const xb: number = Math.max(xa + 0.8, xOf(Math.min(b, n.wakeMs)));
        if (xb <= xa) {
          continue;
        }
        ui.roundRectAlpha(xa, cy - bar / 2, xb - xa, bar, SLEEP, bar / 2, alpha);
        if (keep > 0) {
          ui.roundRectAlpha(xa, cy - bar / 2, (xb - xa) * keep, bar, SNORE, bar / 2, alpha);
        }
      }
      // 醒着：从条上挖掉，一眼能看出“睡了几段、中间醒了几次”
      for (let k = 0; k + 1 < n.awakeSegs.length; k += 2) {
        const a: number = n.awakeSegs[k];
        const b: number = n.awakeSegs[k + 1];
        const xa: number = xOf(Math.max(a, n.onsetMs));
        const xb: number = Math.max(xa + 0.6, xOf(Math.min(b, n.wakeMs)));
        if (xb > xa) {
          ui.rect(xa, cy - bar / 2 - 0.5, xb - xa, bar + 1, '#FFFFFF');
        }
      }
      if (n.interrupted) {
        ui.text('中断', right + 2, cy + 2.4, 6, GRAY);
      }
    }
    // 鼾声比例条：把“这一夜鼾声占睡眠的比例”画成第二根细条，比伪造事件位置更诚实
    return bottom;
  }

  private static snoreChart(ui: SheetPen, nights: NightPoint[], top: number): number {
    const left: number = M + 52;
    const right: number = PW - M;
    const h: number = 70;
    const base: number = top + 14 + h;
    let maxMin: number = 10;
    for (let i = 0; i < nights.length; i++) {
      maxMin = Math.max(maxMin, Math.ceil(nights[i].snoreMs / 60000));
    }
    maxMin = Math.ceil(maxMin / 10) * 10;
    const marks: number[] = [0, maxMin / 2, maxMin];
    for (let i = 0; i < marks.length; i++) {
      const gy: number = base - marks[i] * h / maxMin;
      ui.line(left, gy, right, gy, LINE, 0.6);
      ui.text(`${Math.round(marks[i])}`, left - 6, gy + 2.5, 7, GRAY, false, 'right');
    }
    const slot: number = Math.min(40, (right - left) / Math.max(1, nights.length));
    const every: number = Math.max(1, Math.ceil(nights.length / 10));
    for (let i = 0; i < nights.length; i++) {
      const n: NightPoint = nights[i];
      const cx: number = left + slot * i + slot / 2;
      if (i % every === 0 || i === nights.length - 1) {
        ui.text(shortDay(n.day), cx, base + 10, 6.5, GRAY, false, 'center');
      }
      const m: number = n.snoreMs / 60000;
      const w: number = Math.min(9, slot * 0.32);
      if (m > 0) {
        ui.roundRectAlpha(cx - w, base - m * h / maxMin, w * 2, m * h / maxMin, SNORE,
          Math.min(1.5, w / 3), n.valid ? 1 : 0.42);
      }
    }
    return base + 12;
  }

  private static legend(ui: SheetPen, y: number, items: string[][]): void {
    let x: number = PW - M;
    for (let i = items.length - 1; i >= 0; i--) {
      const label: string = items[i][1];
      const w: number = ui.measure(label, 7.5);
      ui.text(label, x, y, 7.5, GRAY, false, 'right');
      x -= w + 4;
      ui.rect(x - 9, y - 6, 9, 6, items[i][0]);
      x -= 16;
    }
  }

  private static footer(ui: SheetPen, page: number, total: number): void {
    const y: number = PH - M + 14;
    ui.line(M, y - 12, PW - M, y - 12, LINE, 0.6);
    ui.text('由手机录音和用机情况自动统计，仅供参考，不是医疗检查结果。', M, y, 7.5, GRAY);
    ui.text(`第 ${page} 页 / 共 ${total} 页`, PW - M, y, 7.5, GRAY, false, 'right');
  }
}

/** 画布笔：把 PDF 点坐标直接当 vp 用，统一放文字/线/圆角框。 */
class SheetPen {
  private ctx: OffscreenCanvasRenderingContext2D;

  constructor(ctx: OffscreenCanvasRenderingContext2D) {
    this.ctx = ctx;
    this.ctx.textBaseline = 'alphabetic';
  }

  measure(s: string, size: number): number {
    this.ctx.font = `${size}px sans-serif`;
    return this.ctx.measureText(s).width;
  }

  text(s: string, x: number, y: number, size: number, color: string, bold: boolean = false,
    align: string = 'left'): void {
    this.ctx.font = `${size}px sans-serif`;
    this.ctx.fillStyle = color;
    let dx: number = x;
    if (align === 'right') {
      dx = x - this.ctx.measureText(s).width;
    } else if (align === 'center') {
      dx = x - this.ctx.measureText(s).width / 2;
    }
    this.ctx.fillText(s, dx, y);
  }

  rect(x: number, y: number, w: number, h: number, color: string): void {
    this.ctx.fillStyle = color;
    this.ctx.fillRect(x, y, w, h);
  }

  roundRect(x: number, y: number, w: number, h: number, color: string, r: number): void {
    this.roundRectAlpha(x, y, w, h, color, r, 1);
  }

  roundRectAlpha(x: number, y: number, w: number, h: number, color: string, r: number, alpha: number): void {
    if (w <= 0 || h <= 0) {
      return;
    }
    const old: number = this.ctx.globalAlpha;
    this.ctx.globalAlpha = alpha;
    this.ctx.fillStyle = color;
    const rr: number = Math.min(r, Math.min(w, h) / 2);
    this.ctx.beginPath();
    this.ctx.moveTo(x + rr, y);
    this.ctx.lineTo(x + w - rr, y);
    this.ctx.arc(x + w - rr, y + rr, rr, -Math.PI / 2, 0);
    this.ctx.lineTo(x + w, y + h - rr);
    this.ctx.arc(x + w - rr, y + h - rr, rr, 0, Math.PI / 2);
    this.ctx.lineTo(x + rr, y + h);
    this.ctx.arc(x + rr, y + h - rr, rr, Math.PI / 2, Math.PI);
    this.ctx.lineTo(x, y + rr);
    this.ctx.arc(x + rr, y + rr, rr, Math.PI, Math.PI * 1.5);
    this.ctx.closePath();
    this.ctx.fill();
    this.ctx.globalAlpha = old;
  }

  line(x1: number, y1: number, x2: number, y2: number, color: string, width: number): void {
    this.ctx.strokeStyle = color;
    this.ctx.lineWidth = width;
    this.ctx.beginPath();
    this.ctx.moveTo(x1, y1);
    this.ctx.lineTo(x2, y2);
    this.ctx.stroke();
  }

  /** 按宽度换行，返回最后一行的基线 y + 行高。 */
  wrap(s: string, x: number, y: number, width: number, size: number, color: string): number {
    this.ctx.font = `${size}px sans-serif`;
    this.ctx.fillStyle = color;
    let line: string = '';
    let yy: number = y;
    for (let i = 0; i < s.length; i++) {
      const ch: string = s.charAt(i);
      if (this.ctx.measureText(line + ch).width > width && line !== '') {
        this.ctx.fillText(line, x, yy);
        line = '';
        yy += size * 1.5;
      }
      line += ch;
    }
    if (line !== '') {
      this.ctx.fillText(line, x, yy);
    }
    return yy + size * 0.5;
  }
}
