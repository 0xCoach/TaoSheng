/**
 * R4 长音频导出页：整段 / 区间，紧凑拼接 / 保留时间轴，先看预估再导。
 *
 * 为什么单独一页而不是塞进原文页：导出要选范围、选拼法、看体积，还要显示进度，
 * 挤在原文页那一行里会变成一堆 chip。原文页只留一个入口，细节都在这。
 */
import { router } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { promptAction } from '@kit.ArkUI';
import { AppColors, AppHeader, AppMetrics, SectionCard } from '../common/AppUi';
import { AudioExport, AudioExportPlan, AudioExportReq, AudioExportResult, AudioFormat, ExportMode,
  ExportTitleEvent, TIMELINE_HARD_MAX_MS } from '../core/AudioExport';
import { ExportTextPart, ExportTextFormat } from '../core/Export';
import { AacTranscoder } from '../core/AacTranscoder';
import { hilog } from '@kit.PerformanceAnalysisKit';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

interface ExportParams {
  day: string;
  /** 事件详情「导出」带入的精确起止毫秒（秒级，不能只按分钟取整，否则短事件会变成 0 分钟）。 */
  fromMs?: number;
  toMs?: number;
  eventTitle?: string;
  /** 原版 exportTitle 规则预填的文件名（事件导出时由事件详情带入；可再手改）。 */
  suggestedTitle?: string;
}

@Entry
@Component
struct AudioExportPage {
  @State day: string = '';
  /** true=整天 */
  @State whole: boolean = true;
  /** 从事件详情进来：按精确毫秒区间导出（显示到秒，点时间选择器后回到按分钟区间）。 */
  @State exactRange: boolean = false;
  @State exactFromMs: number = 0;
  @State exactToMs: number = 0;
  @State eventTitle: string = '';
  /** 事件导出默认文件名（原版 exportTitle）：`2026-12-24 11.10 事件标题`。 */
  @State suggestedTitle: string = '';
  /** 文件名输入框当前值（对齐原版 ExportSheet 的「文件名」可编辑，最多 60 字）。 */
  @State fileName: string = '';
  @State fromH: number = 0;
  @State fromM: number = 0;
  @State toH: number = 23;
  @State toM: number = 59;
  @State mode: ExportMode = ExportMode.Compact;
  /** 默认 M4A：用户导出音频的动机基本是「发出去」，WAV 只是需要无损复核时才选。 */
  @State format: AudioFormat = AudioFormat.M4a;
  /** 文字里放哪几节（ExportTextPart）；空数组 = 只出音频。默认与原版一致：只带原话。 */
  @State parts: number[] = [ExportTextPart.Lines];
  @State textFormat: ExportTextFormat = ExportTextFormat.Txt;
  /** 字幕 .srt：时间轴对齐合成后的音频，播放器里原话跟着走。 */
  @State withSrt: boolean = true;
  /** 跳过媒体片段：电视、视频的声音不导出（音频和文字都跳）。 */
  @State skipMedia: boolean = true;
  @State segments: number = 0;
  @State missing: number = 0;
  @State mediaSkipped: number = 0;
  @State durationText: string = '';
  @State sizeText: string = '';
  @State warn: string = '';
  /** 当前设置导不出来（保留时间轴但时间跨度太长）：直接禁掉导出按钮，别让人等到中途失败。 */
  @State blocked: boolean = false;
  @State busy: boolean = false;
  @State progress: string = '';
  @State doneName: string = '';
  @State donePath: string = '';
  @State msg: string = '';
  /** 结果附注（例如「压缩失败已保留 WAV」），与 msg 分开展示成琥珀色提示。 */
  @State doneNote: string = '';

  aboutToAppear(): void {
    const p = router.getParams() as ExportParams;
    if (p !== undefined && p !== null && p.day !== undefined && p.day !== '') {
      this.day = p.day;
    } else {
      this.day = this.today();
    }
    if (p !== undefined && p !== null && p.fromMs !== undefined && p.toMs !== undefined
      && p.fromMs > 0 && p.toMs > p.fromMs) {
      this.whole = false;
      this.exactRange = true;
      this.exactFromMs = p.fromMs;
      this.exactToMs = p.toMs;
      this.eventTitle = p.eventTitle !== undefined ? p.eventTitle : '';
      if (p.suggestedTitle !== undefined && p.suggestedTitle !== '') {
        this.suggestedTitle = p.suggestedTitle;
      } else if (this.eventTitle !== '') {
        const ev: ExportTitleEvent = { start: p.fromMs, end: p.toMs, title: this.eventTitle };
        this.suggestedTitle = AudioExport.exportTitle([ev], p.fromMs, p.toMs);
      }
      this.fileName = this.suggestedTitle;
      const fd: Date = new Date(p.fromMs);
      const td: Date = new Date(p.toMs);
      this.fromH = fd.getHours();
      this.fromM = fd.getMinutes();
      this.toH = td.getHours();
      this.toM = td.getMinutes();
    }
    this.recalc();
  }

  private hhmmss(ms: number): string {
    const d: Date = new Date(ms);
    return `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
  }

  private today(): string {
    const d: Date = new Date();
    return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
  }

  /** 当天某时刻的绝对毫秒。 */
  private at(h: number, m: number): number {
    const parts: string[] = this.day.split('-');
    const y: number = Number.parseInt(parts[0], 10);
    const mo: number = Number.parseInt(parts[1], 10);
    const d: number = Number.parseInt(parts[2], 10);
    return new Date(y, mo - 1, d, h, m, 0, 0).getTime();
  }

  /** 真正用于请求的文件名：手改优先，空则回退默认标题；非事件导出为空走原日期区间命名。 */
  private titleValue(): string {
    const typed: string = this.fileName.trim();
    if (typed !== '') {
      return typed;
    }
    return this.suggestedTitle;
  }

  private req(): AudioExportReq {
    if (this.whole) {
      return {
        day: this.day, fromMs: this.at(0, 0), toMs: this.at(0, 0) + 24 * 3600 * 1000,
        mode: this.mode, whole: true, format: this.format, title: this.titleValue(),
        parts: this.parts, textFormat: this.textFormat,
        withSrt: this.withSrt, skipMedia: this.skipMedia,
      };
    }
    if (this.exactRange && this.exactFromMs > 0 && this.exactToMs > this.exactFromMs) {
      return {
        day: this.day, fromMs: this.exactFromMs, toMs: this.exactToMs, mode: this.mode, whole: false,
        format: this.format, title: this.titleValue(), parts: this.parts, textFormat: this.textFormat,
        withSrt: this.withSrt, skipMedia: this.skipMedia,
      };
    }
    let from: number = this.at(this.fromH, this.fromM);
    let to: number = this.at(this.toH, this.toM);
    if (to <= from) {
      // 结束早于开始：按跨到第二天处理，比直接拦下更符合直觉。
      to += 24 * 3600 * 1000;
    }
    return {
      day: this.day, fromMs: from, toMs: to, mode: this.mode, whole: false,
      format: this.format, title: this.titleValue(), parts: this.parts, textFormat: this.textFormat,
      withSrt: this.withSrt, skipMedia: this.skipMedia,
    };
  }

  private has(part: number): boolean {
    return this.parts.indexOf(part) >= 0;
  }

  private togglePart(part: number): void {
    const next: number[] = [];
    let hit: boolean = false;
    for (let i = 0; i < this.parts.length; i++) {
      if (this.parts[i] === part) {
        hit = true;
      } else {
        next.push(this.parts[i]);
      }
    }
    if (!hit) {
      next.push(part);
    }
    next.sort((a: number, b: number): number => a - b);
    this.parts = next;
    log('export_parts', next.join(','));
    this.recalc();
  }

  /** 产物清单：导出前就把将要生成的几个文件说清楚。 */
  private sideHint(): string {
    if (this.parts.length === 0) {
      return this.withSrt ? '只出音频 + 字幕' : '只出音频';
    }
    const names: string[] = [];
    const ext: string = this.textFormat === ExportTextFormat.Markdown ? '.md' : '.txt';
    names.push(`文字${ext}`);
    if (this.withSrt) {
      names.push('字幕.srt');
    }
    return `${names.join(' + ')}，和音频同目录`;
  }

  /**
   * M4A 说明按「编码器真实码率」写，不写死 32kbps。
   * 这台机器的 AAC 编码器下限就是 96k，硬写 32k 会变成一句骗人的话。
   */
  private m4aHint(): string {
    const kb: number = Math.max(1, Math.round(AacTranscoder.bitrate(this.exportDir()) / 1000));
    const ratio: number = Math.max(1, Math.round(256 / kb));
    return `AAC ${kb}kbps 单声道，约 WAV 的 1/${ratio}，微信能直接发`;
  }

  private exportDir(): string {
    return `${(getContext() as common.UIAbilityContext).filesDir}/export`;
  }

  private recalc(keepResult: boolean = false): void {
    const ctx = getContext() as common.UIAbilityContext;
    // 整段没有「保留时间轴」这个选项（会产生十几小时空音轨），切回整段时自动退回紧凑，
    // 不让页面停在一个永远导不出的状态上。
    if (this.whole && this.mode === ExportMode.Timeline) {
      this.mode = ExportMode.Compact;
    }
    const req: AudioExportReq = this.req();
    const plan: AudioExportPlan = AudioExport.estimate(ctx, req);
    this.segments = plan.segments;
    this.missing = plan.missing;
    this.mediaSkipped = plan.mediaSkipped;
    this.durationText = AudioExport.humanDuration(plan.durationMs);
    this.sizeText = AudioExport.humanSize(plan.bytes);
    if (!keepResult) {
      // 参数一改，上一次的结果就不再对应这次的范围/拼法，连提示一起清掉，
      // 否则旧文件名会以灰字留在底部，让人误以为这次导的就是它。
      this.doneName = '';
      this.donePath = '';
      this.msg = '';
      this.doneNote = '';
    }
    let w: string = '';
    this.blocked = plan.tooBig;
    if (plan.segments === 0) {
      w = '这段时间里没有能导出的人声段';
    } else if (plan.tooBig) {
      w = `保留时间轴最长只能导 ${AudioExport.humanDuration(TIMELINE_HARD_MAX_MS)}，这段时间有 ${this.durationText}。` +
        '整天请用「紧凑拼接」，要复核安静多久就在上面把区间收窄';
    } else if (plan.missing > 0) {
      w = `有 ${plan.missing} 段录音文件不在（可能已过保留期），导出时会跳过`;
    } else if (this.skipMedia && plan.mediaSkipped > 0) {
      w = `已跳过 ${plan.mediaSkipped} 段电视/视频的声音，要带上就关掉下面的「跳过媒体片段」`;
    }
    this.warn = w;
  }

  private pickFrom(): void {
    log('export_pick_open', 'from');
    TimePickerDialog.show({
      selected: new Date(2026, 0, 1, this.fromH, this.fromM),
      useMilitaryTime: true,
      onAccept: (value: TimePickerResult) => {
        log('export_pick_accept', `from=${value.hour}:${value.minute}`);
        this.fromH = value.hour;
        this.fromM = value.minute;
        this.whole = false;
        this.exactRange = false;
        this.recalc();
      },
      onCancel: () => {
        log('export_pick_cancel', 'from');
      },
      onDidDisappear: () => {
        log('export_pick_gone', 'from');
      },
    });
  }

  private pickTo(): void {
    log('export_pick_open', 'to');
    TimePickerDialog.show({
      selected: new Date(2026, 0, 1, this.toH, this.toM),
      useMilitaryTime: true,
      onAccept: (value: TimePickerResult) => {
        log('export_pick_accept', `to=${value.hour}:${value.minute}`);
        this.toH = value.hour;
        this.toM = value.minute;
        this.whole = false;
        this.exactRange = false;
        this.recalc();
      },
      onCancel: () => {
        log('export_pick_cancel', 'to');
      },
      onDidDisappear: () => {
        log('export_pick_gone', 'to');
      },
    });
  }

  private async doExport(): Promise<void> {
    if (this.busy || this.segments === 0 || this.blocked) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    this.busy = true;
    this.progress = `正在导出 0/${this.segments}`;
    this.doneName = '';
    this.donePath = '';
    this.msg = '';
    this.doneNote = '';
    log('audio_export_start', `${this.day}:${this.segments}:${this.mode}:${this.format}`);
    const r: AudioExportResult = await AudioExport.run(ctx, this.req(),
      (done: number, total: number) => {
        this.progress = `正在导出 ${done}/${total}`;
      },
      (phase: string) => {
        this.progress = phase === 'm4a' ? '正在压缩成 M4A…' : '正在写文字…';
      });
    this.busy = false;
    this.progress = '';
    if (r.ok) {
      this.doneName = r.name;
      this.donePath = r.path;
      const parts: string[] = [`${r.name} · ${AudioExport.humanDuration(r.durationMs)} · ${AudioExport.humanSize(r.bytes)}`];
      if (r.textName !== undefined && r.textName !== '') {
        parts.push(`＋ ${r.textName}`);
      }
      if (r.srtName !== undefined && r.srtName !== '') {
        parts.push(`＋ ${r.srtName}`);
      }
      this.msg = parts.join('  ');
      // 请求 M4A 结果退回 WAV 时必须说出来，不能让用户以为压过了。
      this.doneNote = r.reason;
      log('audio_export_ok', `${r.name}:${r.segments}:${r.format}`);
      // 录音还在继续时，刚导完又多了新段；把预估刷成最新，但不抹掉结果条。
      this.recalc(true);
    } else {
      this.msg = r.reason !== '' ? r.reason : '导出失败';
      log('audio_export_fail', `${r.name}:${r.reason}`);
    }
  }

  private async doShare(): Promise<void> {
    if (this.donePath === '') {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    const tip: string = await AudioExport.share(ctx, this.donePath, this.doneName);
    this.msg = tip;
  }

  build() {
    Column({ space: 12 }) {
      AppHeader({
        title: '导出音频',
        subtitle: this.eventTitle !== ''
          ? `导出「${this.eventTitle}」这段事件的录音与文字`
          : '把这一天的人声拼成一条音轨，可整段也可只导一段',
        onBack: () => {
          router.back();
        },
      })

      // 选项多了一组之后会超过一屏，选项区可滚，主操作（导出）固定在底部。
      Scroll() {
        Column({ space: 12 }) {
      // 原版 ExportSheet 的「文件名」：事件导出默认按 exportTitle 带事件标题，可手改（最多 60 字）
      if (this.suggestedTitle !== '') {
        SectionCard({ title: '文件名', hint: '默认按事件标题生成，可改；导出的是这条音频和同名文字' }) {
          TextInput({ text: this.fileName, placeholder: '录音标题' })
            .fontSize(15).fontColor(AppColors.text).placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(12).height(44).width('100%')
            .maxLength(60)
            .onChange((v: string) => {
              this.fileName = v.substring(0, 60);
            })
          Text(`导出后：${AudioExport.safeName(this.titleValue())}.m4a / .txt / .srt`)
            .fontSize(10).fontColor(AppColors.faint).width('100%').maxLines(2)
            .textOverflow({ overflow: TextOverflow.Ellipsis })
        }
      }

      SectionCard({ title: this.day, hint: '范围' }) {
        Row({ space: 8 }) {
          Button('整段')
            .layoutWeight(1).height(36).fontSize(13)
            .backgroundColor(this.whole ? AppColors.primary : AppColors.card)
            .fontColor(this.whole ? AppColors.onAccent : AppColors.sub).borderRadius(12)
            .onClick(() => {
              this.whole = true;
              this.exactRange = false;
              this.recalc();
            })
          Button('指定区间')
            .layoutWeight(1).height(36).fontSize(13)
            .backgroundColor(this.whole ? AppColors.card : AppColors.primary)
            .fontColor(this.whole ? AppColors.sub : '#FFFFFF').borderRadius(12)
            .onClick(() => {
              this.whole = false;
              this.recalc();
            })
        }.width('100%')

        if (!this.whole) {
          Row({ space: 8 }) {
            Button(this.exactRange ? `从 ${this.hhmmss(this.exactFromMs)}` : `从 ${pad2(this.fromH)}:${pad2(this.fromM)}`)
              .layoutWeight(1).height(34).fontSize(12)
              .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(10)
              .onClick(() => {
                this.pickFrom();
              })
            Button(this.exactRange ? `到 ${this.hhmmss(this.exactToMs)}` : `到 ${pad2(this.toH)}:${pad2(this.toM)}`)
              .layoutWeight(1).height(34).fontSize(12)
              .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(10)
              .onClick(() => {
                this.pickTo();
              })
          }.width('100%')
        }
      }

      SectionCard({ title: '怎么拼', hint: '整段用紧凑；复核某段用保留时间轴' }) {
        Row({ space: 8 }) {
          Button('紧凑拼接')
            .layoutWeight(1).height(36).fontSize(13)
            .backgroundColor(this.mode === ExportMode.Compact ? AppColors.primary : AppColors.card)
            .fontColor(this.mode === ExportMode.Compact ? AppColors.onAccent : AppColors.sub).borderRadius(12)
            .onClick(() => {
              this.mode = ExportMode.Compact;
              this.recalc();
            })
          Button('保留时间轴')
            .layoutWeight(1).height(36).fontSize(13)
            .backgroundColor(this.mode === ExportMode.Timeline ? AppColors.primary
              : (this.whole ? AppColors.bg : AppColors.card))
            .fontColor(this.mode === ExportMode.Timeline ? AppColors.onAccent
              : (this.whole ? AppColors.faint : AppColors.sub)).borderRadius(12)
            .enabled(!this.whole)
            .onClick(() => {
              this.mode = ExportMode.Timeline;
              this.recalc();
            })
        }.width('100%')
        Text(this.whole ?
          `整天不提供保留时间轴：从 0 点填静音到最后一句会得到十几个小时的空音轨。要复核安静多久，先在上面选「指定区间」` :
          (this.mode === ExportMode.Timeline ?
            (this.blocked ?
              `这段时间有 ${this.durationText}，超过时间轴的 ${AudioExport.humanDuration(TIMELINE_HARD_MAX_MS)} 上限：把区间收窄，或改「紧凑拼接」` :
              '按真实时刻填静音，适合复核这段时间安静了多久') :
            '段与段之间只留 0.5 秒，适合把几件事拼成一条发给别人'))
          .fontSize(10).fontColor(this.whole || this.blocked ? AppColors.amber : AppColors.faint).width('100%')
      }

      SectionCard({ title: '音频格式', hint: '发出去选 M4A；要无损复核选 WAV' }) {
        Row({ space: 8 }) {
          Button('M4A 小体积')
            .layoutWeight(1).height(36).fontSize(13)
            .backgroundColor(this.format === AudioFormat.M4a ? AppColors.primary : AppColors.card)
            .fontColor(this.format === AudioFormat.M4a ? AppColors.onAccent : AppColors.sub).borderRadius(12)
            .onClick(() => {
              this.format = AudioFormat.M4a;
              this.recalc();
            })
          Button('WAV 无损')
            .layoutWeight(1).height(36).fontSize(13)
            .backgroundColor(this.format === AudioFormat.Wav ? AppColors.primary : AppColors.card)
            .fontColor(this.format === AudioFormat.Wav ? AppColors.onAccent : AppColors.sub).borderRadius(12)
            .onClick(() => {
              this.format = AudioFormat.Wav;
              this.recalc();
            })
        }.width('100%')
        Text(this.format === AudioFormat.M4a ? this.m4aHint() :
          '原始 16k 采样一小时约 115MB，适合逐段核对')
          .fontSize(10).fontColor(AppColors.faint).width('100%')
      }

      SectionCard({ title: '一起导出什么', hint: '音频之外，文字挑几节' }) {
        Row({ space: 8 }) {
          Button(this.has(ExportTextPart.Summary) ? '摘要 ✓' : '摘要')
            .layoutWeight(1).height(34).fontSize(12).borderRadius(10)
            .backgroundColor(this.has(ExportTextPart.Summary) ? AppColors.primarySoft : AppColors.bg)
            .fontColor(this.has(ExportTextPart.Summary) ? AppColors.primary : AppColors.sub)
            .onClick(() => {
              this.togglePart(ExportTextPart.Summary);
            })
          Button(this.has(ExportTextPart.Todos) ? '待办 ✓' : '待办')
            .layoutWeight(1).height(34).fontSize(12).borderRadius(10)
            .backgroundColor(this.has(ExportTextPart.Todos) ? AppColors.primarySoft : AppColors.bg)
            .fontColor(this.has(ExportTextPart.Todos) ? AppColors.primary : AppColors.sub)
            .onClick(() => {
              this.togglePart(ExportTextPart.Todos);
            })
          Button(this.has(ExportTextPart.Lines) ? '原话 ✓' : '原话')
            .layoutWeight(1).height(34).fontSize(12).borderRadius(10)
            .backgroundColor(this.has(ExportTextPart.Lines) ? AppColors.primarySoft : AppColors.bg)
            .fontColor(this.has(ExportTextPart.Lines) ? AppColors.primary : AppColors.sub)
            .onClick(() => {
              this.togglePart(ExportTextPart.Lines);
            })
        }.width('100%')

        if (this.parts.length > 0) {
          Row({ space: 8 }) {
            Button('TXT')
              .layoutWeight(1).height(32).fontSize(12).borderRadius(10)
              .backgroundColor(this.textFormat === ExportTextFormat.Txt ? AppColors.primary : AppColors.bg)
              .fontColor(this.textFormat === ExportTextFormat.Txt ? AppColors.onAccent : AppColors.sub)
              .onClick(() => {
                this.textFormat = ExportTextFormat.Txt;
                this.recalc();
              })
            Button('Markdown')
              .layoutWeight(1).height(32).fontSize(12).borderRadius(10)
              .backgroundColor(this.textFormat === ExportTextFormat.Markdown ? AppColors.primary : AppColors.bg)
              .fontColor(this.textFormat === ExportTextFormat.Markdown ? AppColors.onAccent : AppColors.sub)
              .onClick(() => {
                this.textFormat = ExportTextFormat.Markdown;
                this.recalc();
              })
          }.width('100%')
        }

        Row({ space: 6 }) {
          Checkbox({ name: 'withSrt' })
            .select(this.withSrt)
            .selectedColor(AppColors.primary)
            .width(20).height(20)
            .onChange((v: boolean) => {
              this.withSrt = v;
              log('export_srt', `${v}`);
              this.recalc();
            })
          Column({ space: 1 }) {
            Text('字幕文件（.srt）').fontSize(11).fontColor(AppColors.sub)
            Text('和录音放一起，播放时原话跟着滚动').fontSize(9).fontColor(AppColors.faint)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
        }.width('100%')

        Row({ space: 6 }) {
          Checkbox({ name: 'skipMedia' })
            .select(this.skipMedia)
            .selectedColor(AppColors.primary)
            .width(20).height(20)
            .onChange((v: boolean) => {
              this.skipMedia = v;
              log('export_skip_media', `${v}`);
              this.recalc();
            })
          Column({ space: 1 }) {
            Text('跳过媒体片段').fontSize(11).fontColor(AppColors.sub)
            Text('电视、视频的声音不导出（音频和文字一起跳）').fontSize(9).fontColor(AppColors.faint)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
        }.width('100%')

        Text(this.sideHint()).fontSize(10).fontColor(AppColors.faint).width('100%')
      }

      SectionCard({ title: '这次会导出什么', hint: '' }) {
        Row({ space: 12 }) {
          Text(`${this.segments} 段`).fontSize(15).fontWeight(FontWeight.Bold).fontColor(AppColors.text)
          Text(this.durationText).fontSize(13).fontColor(AppColors.sub)
          Text(this.sizeText).fontSize(13).fontColor(AppColors.sub)
        }.width('100%')
        if (this.warn !== '') {
          Text(this.warn).fontSize(10).fontColor(AppColors.amber).width('100%')
        }
        if (this.missing > 0 && this.warn === '') {
          Text(`有 ${this.missing} 段录音文件不在，导出时会跳过`).fontSize(10).fontColor(AppColors.amber).width('100%')
        }
      }

      if (this.doneName !== '') {
        Row({ space: 8 }) {
          Text(this.msg).fontSize(11).fontColor(AppColors.sub).layoutWeight(1)
          Button('分享').height(32).fontSize(12).padding({ left: 14, right: 14 })
            .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(16)
            .onClick(() => {
              this.doShare();
            })
        }.width('100%').padding(10).backgroundColor(AppColors.card).borderRadius(12)
        if (this.doneNote !== '') {
          Text(this.doneNote).fontSize(10).fontColor(AppColors.amber).width('100%')
        }
      } else if (this.msg !== '') {
        Text(this.msg).fontSize(11).fontColor(AppColors.amber).width('100%')
      }
        }
        .width('100%')
        .alignItems(HorizontalAlign.Start)
      }
      .layoutWeight(1)
      .width('100%')
      .scrollBar(BarState.Off)
      .align(Alignment.TopStart)

      Button(this.busy ? (this.progress !== '' ? this.progress : '正在导出…') : (this.blocked ? '时间轴太长，改紧凑或收窄区间' : '导出'))
        .width('100%').height(46).fontSize(15).borderRadius(14)
        .backgroundColor(this.segments === 0 || this.busy || this.blocked ? AppColors.card : AppColors.primary)
        .fontColor(this.segments === 0 || this.busy || this.blocked ? AppColors.faint : '#FFFFFF')
        .enabled(this.segments > 0 && !this.busy && !this.blocked)
        .onClick(() => {
          this.doExport();
        })
    }
    .padding(AppMetrics.pagePadding)
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
    .alignItems(HorizontalAlign.Start)
  }
}
