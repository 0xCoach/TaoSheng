/**
 * 转写标注页：把一条转写的说话人标成「我 / 老婆 / 新名字」，
 * 标注的同时把该段声纹并入这个人的模板库 —— 标得越多，认人越准。
 */
import { promptAction } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { TranscriptRow, SegmentStore } from '../core/SegmentStore';
import { Voiceprint, PersonView } from '../core/Voiceprint';
import { SpeakerProfile } from '../core/SpeakerProfile';
import { MediaGuard, MediaRange } from '../core/MediaGuard';
import { Labels } from '../core/Labels';
import { SituationStore } from '../core/SituationStore';
import { PlaybackStore } from '../core/PlaybackStore';
import { Player } from '../core/Player';
import { AppColors, AppHeader, AppMetrics, EmptyState, StatusPill } from '../common/AppUi';
import { Nav } from '../common/Nav';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

class LabelItem {
  id: string = '';
  /** 原转写行 id；历史长段拆句后仍然用它标人。 */
  markId: string = '';
  day: string = '';
  clock: string = '';
  durSec: number = 0;
  text: string = '';
  speaker: number = 0;
  spkName: string = '';
  spkScore: number = 0;
  spkTag: string = '';
  /** 当天说话人档案 id；spkName 为空时按它回显档案名（档案攒够样本后会被命名）。 */
  spkProfile: string = '';
  manual: boolean = false;
  overlap: boolean = false;
  hasSeg: boolean = false;
  segPath: string = '';
  /** 这条句子在原始 WAV 内的相对起点/终点（秒），用于单独播放这一句。 */
  clipStart: number = 0;
  clipEnd: number = 0;
  /** 历史长段拆出来的子句：标人时只取 clip 范围入库。 */
  isSplit: boolean = false;
  /** 落在外放媒体时间段里（电视/播客/短视频），不是屋里的对话。 */
  media: boolean = false;
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayOf(offset: number): string {
  const d: Date = new Date(Date.now() - offset * 86400000);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

@Entry
@Component
struct LabelPage {
  @State items: LabelItem[] = [];
  @State day: string = dayOf(0);
  @State msg: string = '';
  @State selected: string = '';
  @State newName: string = '';
  /** 「存为新人」缺条件时的行内提示：toast 有时会被系统吞，行内提示一定能看见。 */
  @State tip: string = '';
  /** 上一次标注的结果（入库了几条 / 为什么没入库），刷新列表也不会丢。 */
  @State result: string = '';
  @State stat: string = '';
  @State playingId: string = '';
  @State speed: number = Player.speed;
  @State limit: number = 40;
  @State people: PersonView[] = [];
  /** 列表加载中：首屏显示轻量加载态，不再闪一下“还没有转写”。 */
  @State loading: boolean = true;
  /** 「新名字」输入条默认收起，把纵向空间留给标注列表。 */
  @State newOpen: boolean = false;
  /** 夜间模式：卡片描边对齐原版 RsCard 的 0.5vp 细白边（日间用阴影）。 */
  @StorageProp('appThemeDark') isDark: boolean = false;
  private allItems: LabelItem[] = [];
  /** 当天分段 WAV 不再枚举目录：路径由「转写 id + 段起点毫秒」直接推导。 */
  private segIndexDay: string = '';
  private tempPath: string = '';
  /** 分块解析用的游标与原文行，避免上千条 JSON 一次性压在主线程上。 */
  private loadToken: number = 0;
  private rawLines: string[] = [];
  private parsedRows: TranscriptRow[] = [];
  private parseCursor: number = 0;
  private loadT0: number = 0;

  aboutToAppear(): void {
    const ctx = getContext() as common.UIAbilityContext;
    // 首帧先出页面骨架；读盘与解析都按块推进，任何一块都不允许长时间占住主线程。
    // 之前一次性 listFileSync 上千个分段文件 + 解析上千条转写，主线程被占满 6 秒，
    // 系统判 APP_FREEZE 直接杀进程，表现出来就是「点进去白屏 / 返回直接关掉 App / 计时归零」。
    this.msg = `${this.day} 正在加载…`;
    PlaybackStore.start(ctx);
    // 标注页可能被直接打开（不经录音页），声纹引擎就得在这里自己加载，
    // 否则 addTemplate 会因 ready=false 静默返回空，表现成「点了没反应、模板永远 0 条」。
    const vpOk: boolean = Voiceprint.load(ctx);
    log('label_voiceprint_load', vpOk ? 1 : 0);
    this.beginLoad(ctx);
  }

  private beginLoad(ctx: common.UIAbilityContext): void {
    this.loadToken++;
    const token: number = this.loadToken;
    this.loadT0 = Date.now();
    this.parsedRows = [];
    this.parseCursor = 0;
    this.allItems = [];
    this.items = [];
    this.loading = true;
    this.rawLines = this.readLines(ctx);
    if (this.rawLines.length === 0) {
      this.buildItems(token);
      return;
    }
    setTimeout(() => {
      this.parseChunk(ctx, token);
    }, 0);
  }

  private readLines(ctx: common.UIAbilityContext): string[] {
    const out: string[] = [];
    const path: string = `${ctx.filesDir}/transcripts/${this.day}.jsonl`;
    if (!fileIo.accessSync(path)) {
      return out;
    }
    try {
      const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
      const st = fileIo.statSync(path);
      const buf: ArrayBuffer = new ArrayBuffer(st.size);
      fileIo.readSync(f.fd, buf);
      fileIo.closeSync(f);
      const text: string = util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
      const lines: string[] = text.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const s: string = lines[i].trim();
        if (s !== '') {
          out.push(s);
        }
      }
    } catch (e) {
      log('label_read_error', `${e}`);
    }
    return out;
  }

  private parseChunk(ctx: common.UIAbilityContext, token: number): void {
    if (token !== this.loadToken) {
      return;
    }
    const chunk: number = 80;
    const end: number = Math.min(this.parseCursor + chunk, this.rawLines.length);
    for (let i = this.parseCursor; i < end; i++) {
      try {
        this.parsedRows.push(JSON.parse(this.rawLines[i]) as TranscriptRow);
      } catch (e) {
      }
    }
    this.parseCursor = end;
    if (end < this.rawLines.length) {
      this.msg = `${this.day} 正在加载 ${end}/${this.rawLines.length}`;
      setTimeout(() => {
        this.parseChunk(ctx, token);
      }, 0);
      return;
    }
    this.buildItems(token);
  }

  aboutToDisappear(): void {
    this.stopPlay();
  }

  private makeItem(r: TranscriptRow, basePath: string, id: string, text: string,
    startMs: number, durMs: number, clipStart: number, clipEnd: number,
    speaker: number, spkTag: string, isSplit: boolean, media: MediaRange[]): LabelItem {
    const it: LabelItem = new LabelItem();
    it.id = id;
    it.markId = r.id;
    it.day = r.day;
    const d: Date = new Date(startMs);
    it.clock = `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
    it.durSec = durMs / 1000;
    it.text = text;
    it.speaker = speaker;
    it.spkName = r.spkName;
    it.spkScore = r.spkScore;
    it.spkTag = spkTag;
    it.spkProfile = r.spkProfile !== undefined ? r.spkProfile : '';
    it.media = MediaGuard.isMedia(startMs, media);
    const rec: Record<string, Object> = r as object as Record<string, Object>;
    it.manual = rec.spkManual === true;
    // 历史一条长段拆出来的子句各自可标；父行的 overlap 不再压到每一句上。
    it.overlap = isSplit ? false : rec.overlap === true;
    it.hasSeg = basePath !== '';
    it.segPath = basePath;
    it.clipStart = Number.isNaN(clipStart) ? 0 : Math.max(0, clipStart);
    it.clipEnd = Number.isNaN(clipEnd) ? 0 : Math.max(0, clipEnd);
    it.isSplit = isSplit;
    return it;
  }

  private buildItems(token: number): void {
    if (token !== this.loadToken) {
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    SpeakerProfile.load(ctx);
    const rows: TranscriptRow[] = this.parsedRows;
    const media: MediaRange[] = MediaGuard.ranges(rows);
    if (media.length > 0) {
      log('label_media', `${this.day}:${MediaGuard.describe(media)}`);
    }
    const list: LabelItem[] = [];
    for (let i = 0; i < rows.length; i++) {
      const r: TranscriptRow = rows[i];
      const hash: number = r.id.indexOf('#');
      // 分段路径直接推导，不枚举目录；文件真不存时点播放会提示不可播。
      const basePath: string = Labels.segPathById(ctx, this.day, r.id, r.startMs);
      let segs: Record<string, Object>[] = [];
      try {
        segs = JSON.parse(r.segments) as Record<string, Object>[];
      } catch (e) {
        segs = [];
      }
      // 历史上「云端多句但标签没对齐」被并成一行的大段，这里按 segments 拆回气泡；
      // 新录的数据已在 Record 侧逐句落盘，不会再有这种大段。
      if (segs.length > 1 && hash < 0) {
        for (let k = 0; k < segs.length; k++) {
          const s: Record<string, Object> = segs[k];
          const txt: string = `${s.text}`;
          if (txt.trim() === '') {
            continue;
          }
          const st: number = Number(s.start);
          const en: number = Number(s.end);
          const spk: number = s.speaker === undefined ? r.speaker : Number(s.speaker);
          const tag: string = r.spkTag !== undefined && r.spkTag !== '' ? r.spkTag : `S${spk}`;
          list.push(this.makeItem(r, basePath, `${r.id}#s${k + 1}`, txt,
            r.startMs + Math.round(st * 1000), Math.round((en - st) * 1000),
            st, en, spk, tag, true, media));
        }
      } else {
        let clipStart: number = 0;
        let clipEnd: number = 0;
        if (segs.length > 0) {
          clipStart = Number(segs[0].start);
          clipEnd = Number(segs[segs.length - 1].end);
        }
        list.push(this.makeItem(r, basePath, r.id, r.text, r.startMs, r.durMs,
          clipStart, clipEnd, r.speaker, r.spkTag !== undefined ? r.spkTag : '', false, media));
      }
    }
    list.reverse();
    this.allItems = list;
    this.items = this.allItems.slice(0, this.limit);
    this.people = Voiceprint.listPeople();
    const statParts: string[] = this.people.map((p: PersonView) => `${p.name} ${Voiceprint.count(p.name)} 条`);
    this.stat = statParts.length > 0 ? `模板：${statParts.join(' / ')}` : '还没有注册人物';
    this.loading = false;
    this.msg = `共 ${list.length} 条 · 已显示 ${this.items.length} 条`;
    log('label_page', `${this.day}:${list.length}:show${this.items.length}:${Date.now() - this.loadT0}ms`);
  }

  private loadMore(): void {
    if (this.items.length >= this.allItems.length) {
      return;
    }
    this.limit += 40;
    this.items = this.allItems.slice(0, this.limit);
    this.msg = `共 ${this.allItems.length} 条 · 已显示 ${this.items.length} 条`;
  }

  private switchDay(d: string): void {
    if (this.day === d) {
      return;
    }
    this.stopPlay();
    this.selected = '';
    this.tip = '';
    this.day = d;
    this.limit = 40;
    this.beginLoad(getContext() as common.UIAbilityContext);
  }

  /** 这一行的名字：写入时的名字优先，其次按当天档案 id 回显（档案后命名也能追出来）。 */
  private whoOf(it: LabelItem): string {
    if (it.spkName !== '') {
      return it.spkName;
    }
    if (it.spkProfile !== '') {
      return SpeakerProfile.profileName(it.day, it.spkProfile);
    }
    return '';
  }

  private speakerLabel(it: LabelItem): string {
    if (it.media) {
      return '外放';
    }
    const who: string = this.whoOf(it);
    if (who !== '') {
      return who;
    }
    if (it.overlap) {
      return '多人';
    }
    if (it.spkTag !== '') {
      const n: number = Number(it.spkTag.substring(1)) + 1;
      return `说话人${Number.isNaN(n) ? it.spkTag.substring(1) : `${n}`}`;
    }
    return '未知';
  }

  /**
   * 说话人配色全部走主题语义色（AppColors token），浅色/夜间模式由资源自动切换，
   * 不再使用写死的浅色十六进制色值，避免夜间模式下气泡刺眼或文字对比度不足。
   */
  private speakerFg(it: LabelItem): Resource {
    if (it.media) {
      return AppColors.sub;
    }
    const who: string = this.whoOf(it);
    if (who === '我') {
      return AppColors.primary;
    }
    if (who === '老婆') {
      return AppColors.violet;
    }
    if (who !== '') {
      return AppColors.blue;
    }
    if (it.overlap) {
      return AppColors.amber;
    }
    if (it.spkTag === 'S0') {
      return AppColors.success;
    }
    if (it.spkTag === 'S1') {
      return AppColors.violet;
    }
    if (it.spkTag === 'S2') {
      return AppColors.blue;
    }
    if (it.spkTag === 'S3') {
      return AppColors.amber;
    }
    return AppColors.sub;
  }

  private speakerBg(it: LabelItem): Resource {
    if (it.media) {
      return AppColors.cardSoft;
    }
    const who: string = this.whoOf(it);
    if (who === '我') {
      return AppColors.primarySoft;
    }
    if (who === '老婆') {
      return AppColors.violetSoft;
    }
    if (who !== '') {
      return AppColors.blueSoft;
    }
    if (it.overlap) {
      return AppColors.amberSoft;
    }
    if (it.spkTag === 'S0') {
      return AppColors.successSoft;
    }
    if (it.spkTag === 'S1') {
      return AppColors.violetSoft;
    }
    if (it.spkTag === 'S2') {
      return AppColors.blueSoft;
    }
    if (it.spkTag === 'S3') {
      return AppColors.amberSoft;
    }
    return AppColors.cardSoft;
  }

  private playLabel(it: LabelItem): string {
    if (this.playingId === it.id) {
      return '播放中';
    }
    return it.hasSeg ? '试听' : '无音频';
  }

  private playFg(it: LabelItem): Resource {
    if (this.playingId === it.id) {
      return AppColors.amber;
    }
    return it.hasSeg ? AppColors.primary : AppColors.faint;
  }

  private playBg(it: LabelItem): Resource {
    if (this.playingId === it.id) {
      return AppColors.amberSoft;
    }
    return it.hasSeg ? AppColors.primarySoft : AppColors.cardSoft;
  }

  /** 人物色板对齐原版 VoiceprintUi.personColor：我=主题橙，其他人按 id 轮换语义色。 */
  private personColor(p: PersonView): Resource {
    if (p.me) {
      return AppColors.primary;
    }
    const palette: Resource[] = [AppColors.violet, AppColors.blue, AppColors.success, AppColors.amber];
    const idx: number = Math.abs(p.id) % palette.length;
    return palette[idx];
  }

  private personBg(it: LabelItem, p: PersonView): Resource {
    if (this.whoOf(it) === p.name) {
      return this.personColor(p);
    }
    return AppColors.cardSoft;
  }

  private personFg(it: LabelItem, p: PersonView): Resource {
    if (this.whoOf(it) === p.name) {
      return AppColors.onAccent;
    }
    return this.personColor(p);
  }

  /** 点气泡播放这一句；只截该句在原始 WAV 里的时间范围，不把整段混在一起放。 */
  private async playItem(it: LabelItem): Promise<void> {
    if (this.playingId === it.id) {
      await this.stopPlay();
      return;
    }
    await this.stopPlay();
    if (!it.hasSeg || it.segPath === '') {
      promptAction.showToast({ message: '这段原声已不在了' });
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    let playPath: string = it.segPath;
    try {
      if (it.clipEnd > it.clipStart) {
        const pcm: Float32Array = Voiceprint.readWav(it.segPath);
        const a: number = Math.max(0, Math.round(it.clipStart * 16000));
        const b: number = Math.min(pcm.length, Math.round(it.clipEnd * 16000));
        if (b - a >= 1600) {
          const safe: string = it.id.replace(/[^0-9A-Za-z_]/g, '_');
          const tmp: string = SegmentStore.writeTempWav(ctx, `label_${safe}`, pcm.slice(a, b));
          this.tempPath = tmp;
          playPath = tmp;
        }
      }
      this.playingId = it.id;
      const ok: boolean = await Player.play({
        path: playPath,
        onEnded: () => {
          this.playingId = '';
        },
        onNotice: (text: string) => {
          this.playingId = '';
          promptAction.showToast({ message: text });
        },
      });
      if (!ok) {
        this.playingId = '';
        promptAction.showToast({ message: '播放失败，这段原声可能已清理' });
      } else {
        // 告诉情境判定"这是自己放出来的声音"，别又当成一次说话。
        SituationStore.notePlaybackStart();
      }
      log('label_play', `${it.id}:${it.clipStart}-${it.clipEnd}`);
    } catch (e) {
      const err = e as BusinessError;
      log('label_play_error', `${err.code}:${err.message}`);
      promptAction.showToast({ message: `播放失败：${err.message}` });
      await this.stopPlay();
    }
  }

  private async stopPlay(): Promise<void> {
    try {
      SituationStore.notePlaybackStop(getContext() as common.UIAbilityContext);
    } catch (e) {
    }
    this.playingId = '';
    await Player.stop();
    if (this.tempPath !== '') {
      try {
        fileIo.unlinkSync(this.tempPath);
      } catch (e) {
        // 临时文件已被删除则忽略
      }
      this.tempPath = '';
    }
  }

  /** 页面内提示 + toast。鸿蒙这台机器上 toast 经常不弹，页面内文字才是用户真正能看见的反馈。 */
  private say(t: string): void {
    this.result = t;
    log('label_say', t);
    promptAction.showToast({ message: t });
  }

  private mark(it: LabelItem, name: string): void {
    const ctx = getContext() as common.UIAbilityContext;
    this.stopPlay();
    if (!Voiceprint.ready) {
      Voiceprint.load(ctx);
    }
    if (!it.hasSeg) {
      this.say('这段原声已不在了，没法入库');
      return;
    }
    // 人工标注就是真值：多人重叠段也按你标的人入库（force=true），否则这段永远标不动。
    // 多人重叠段默认不标（2026-12-17 用户定案）：两人的声音混在一段里，标了会互相串音。
    // 但必须明确告诉他为什么，不能像以前那样静默失败。
    if (name !== '' && it.overlap) {
      this.say('这段是两个人同时在说，标了会串音；点一句单独的再标。');
      return;
    }
    const stat: string = Labels.mark(ctx, it.day, it.markId, name,
      it.clipStart, it.clipEnd, false);
    const parts: string[] = stat.split(':');
    const total: number = name === '' ? 0 : Voiceprint.count(name);
    if (name === '') {
      // 清空只改标注，不动声纹库：这里不能落到「没入库」的失败提示上。
      this.say('已清成未知（声纹库里的模板没动）');
      this.selected = '';
      this.beginLoad(getContext() as common.UIAbilityContext);
      return;
    }
    if (stat === '' || stat === '0:0:0') {
      this.say(Voiceprint.ready
        ? '这段没入库（样本太短或取不到原声），看 hilog label_seg_*'
        : '声纹引擎刚启动没加载好，已重试，请再点一次');
      return;
    }
    if (parts[0] === '0') {
      this.say(`这段之前已标过 ${name}，模板没变（${name} 现有 ${total} 条）`);
    } else {
      this.say(`已入库 ${parts[0]} 条，${name} 现有 ${total} 条模板`);
    }
    this.selected = '';
    this.beginLoad(getContext() as common.UIAbilityContext);
  }

  onBackPress(): boolean {
    Nav.backOrHome();
    return true;
  }

  build() {
    Column({ space: 10 }) {
      AppHeader({
        title: '转写标注',
        subtitle: '点气泡试听；选中后点已有人物，或输入新名字存为新人',
        back: true,
        actionText: '刷新',
        onBack: () => {
          Nav.backOrHome();
        },
        onAction: () => {
          this.beginLoad(getContext() as common.UIAbilityContext);
        }
      })

      // 顶部工具条：日期切换（对齐原版 Segments：轨道胶囊 + 白滑块）+ 试听倍速 + 新建人物。
      Row({ space: 8 }) {
        Row({ space: 3 }) {
          Button('今天')
            .layoutWeight(1).height(34).fontSize(13).padding(0)
            .fontWeight(this.day === dayOf(0) ? FontWeight.Medium : FontWeight.Normal)
            .backgroundColor(this.day === dayOf(0) ? AppColors.trackThumb : AppColors.track)
            .fontColor(this.day === dayOf(0) ? AppColors.text : AppColors.sub)
            .borderRadius(17)
            .onClick(() => {
              this.switchDay(dayOf(0));
            })
          Button('昨天')
            .layoutWeight(1).height(34).fontSize(13).padding(0)
            .fontWeight(this.day === dayOf(1) ? FontWeight.Medium : FontWeight.Normal)
            .backgroundColor(this.day === dayOf(1) ? AppColors.trackThumb : AppColors.track)
            .fontColor(this.day === dayOf(1) ? AppColors.text : AppColors.sub)
            .borderRadius(17)
            .onClick(() => {
              this.switchDay(dayOf(1));
            })
        }
        .layoutWeight(1)
        .height(40)
        .padding(3)
        .backgroundColor(AppColors.track)
        .borderRadius(20)

        // 逐行试听也要能变速：点一下循环 0.75 → 1 → 1.25 → 1.5 → 2，只改快慢不改音调。
        Button(`试听 ${Player.label(this.speed)}`)
          .height(36).fontSize(13).padding({ left: 12, right: 12 })
          .backgroundColor(this.speed === 1 ? AppColors.card : AppColors.primarySoft)
          .fontColor(this.speed === 1 ? AppColors.sub : AppColors.primary)
          .borderRadius(18)
          .onClick(() => {
            this.speed = Player.nextSpeed(this.speed);
            Player.setSpeed(this.speed);
          })

        Button(this.newOpen ? '收起' : '＋ 人物')
          .height(36).fontSize(13).padding({ left: 12, right: 12 })
          .backgroundColor(this.newOpen ? AppColors.card : AppColors.primarySoft)
          .fontColor(this.newOpen ? AppColors.sub : AppColors.primary)
          .borderRadius(18)
          .onClick(() => {
            this.newOpen = !this.newOpen;
          })
      }.width('100%')

      Row({ space: 8 }) {
        Text(this.stat).fontSize(12).fontColor(AppColors.faint)
          .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        if (this.selected !== '') {
          StatusPill({ label: '已选 1 句', tone: 'primary' })
        }
        Text(this.msg).fontSize(12).fontColor(AppColors.sub).maxLines(1)
      }.width('100%').alignItems(VerticalAlign.Center)

      if (this.newOpen) {
        Row({ space: 8 }) {
          TextInput({ placeholder: '新名字（如：某人）', text: this.newName })
            .onChange((v: string) => {
              this.newName = v;
            })
            .layoutWeight(1)
            .height(42).fontSize(15)
            .fontColor(AppColors.text)
            .placeholderColor(AppColors.faint)
            .backgroundColor(AppColors.cardSoft).borderRadius(21)
            .border({ width: 1, color: AppColors.line })
          Button('存为新人')
            .height(42).fontSize(14).fontWeight(FontWeight.Medium).padding({ left: 16, right: 16 })
            .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(21)
            // 按钮永远可点：缺什么就在点击时明确告诉你缺什么，不做灰按钮（灰按钮＝看起来是坏的）。
            .onClick(() => {
              log('label_save_new_tap', `${this.newName.length}:${this.selected}`);
              if (this.newName.trim() === '') {
                this.tip = '先在上面输入一个新名字，再点「存为新人」';
                promptAction.showToast({ message: this.tip });
                return;
              }
              if (this.selected === '') {
                this.tip = '先点一句气泡选中它（会试听），再点「存为新人」';
                promptAction.showToast({ message: this.tip });
                return;
              }
              this.tip = '';
              const hit: LabelItem | undefined = this.items.find((x: LabelItem) => x.id === this.selected);
              if (hit) {
                this.mark(hit, this.newName.trim());
                if (this.selected === '') {
                  this.newOpen = false;
                  this.newName = '';
                }
              }
            })
        }.width('100%')
      }

      if (this.tip !== '') {
        Row({ space: 7 }) {
          Text('!').fontSize(13).fontWeight(FontWeight.Bold).fontColor(AppColors.amber)
          Text(this.tip).fontSize(12).fontColor(AppColors.amber)
            .layoutWeight(1).lineHeight(17).maxLines(2)
        }
        .width('100%')
        .padding({ left: 12, right: 12, top: 10, bottom: 10 })
        .backgroundColor(AppColors.amberSoft)
        .borderRadius(12)
      }

      if (this.result !== '') {
        Row({ space: 7 }) {
          Text('✓').fontSize(13).fontWeight(FontWeight.Bold).fontColor(AppColors.primary)
          Text(this.result).fontSize(12).fontColor(AppColors.primary)
            .layoutWeight(1).lineHeight(17).maxLines(2)
        }
        .width('100%')
        .padding({ left: 12, right: 12, top: 10, bottom: 10 })
        .backgroundColor(AppColors.primarySoft)
        .borderRadius(12)
      }

      if (this.items.length === 0) {
        if (this.loading) {
          Column({ space: 10 }) {
            LoadingProgress().width(30).height(30).color(AppColors.primary)
            Text('正在加载转写…').fontSize(13).fontColor(AppColors.sub)
          }
          .layoutWeight(1)
          .width('100%')
          .justifyContent(FlexAlign.Center)
        } else {
          EmptyState({ title: '这一天还没有可标注的转写', hint: '先录音转写，或切到昨天看看。' })
        }
      } else {
        List({ space: 10 }) {
          ForEach(this.items, (it: LabelItem) => {
            ListItem() {
              Column({ space: 9 }) {
                // 卡片头：说话人徽标 + 状态标签 + 时间/时长 + 试听状态。
                Row({ space: 6 }) {
                  Row({ space: 5 }) {
                    Text('●').fontSize(8).fontColor(this.speakerFg(it))
                    Text(this.speakerLabel(it)).fontSize(13).fontWeight(FontWeight.Medium)
                      .fontColor(this.speakerFg(it)).maxLines(1)
                      .constraintSize({ maxWidth: 120 })
                      .textOverflow({ overflow: TextOverflow.Ellipsis })
                  }
                  .padding({ left: 9, right: 10, top: 4, bottom: 4 })
                  .backgroundColor(this.speakerBg(it))
                  .borderRadius(13)
                  .alignItems(VerticalAlign.Center)
                  if (it.manual) {
                    StatusPill({ label: '人工', tone: 'warn' })
                  }
                  if (it.overlap) {
                    StatusPill({ label: '多人', tone: 'danger' })
                  }
                  Text(`${it.clock} · ${it.durSec.toFixed(1)}s`)
                    .fontSize(12).fontColor(AppColors.faint).maxLines(1)
                  Blank()
                  Text(this.playLabel(it)).fontSize(12).fontWeight(FontWeight.Medium)
                    .fontColor(this.playFg(it))
                    .padding({ left: 9, right: 9, top: 4, bottom: 4 })
                    .backgroundColor(this.playBg(it))
                    .borderRadius(12)
                }.width('100%').alignItems(VerticalAlign.Center)

                Text(it.text).fontSize(15).fontColor(AppColors.text).width('100%').maxLines(6).lineHeight(21)
                  .textOverflow({ overflow: TextOverflow.Ellipsis })

                Divider().color(AppColors.line).strokeWidth(1)

                // 人物胶囊可换行：对齐原版 AssignPersonDialog —— 头像圆点 + 名字，选中实心人物色。
                Flex({ wrap: FlexWrap.Wrap }) {
                  ForEach(this.people, (p: PersonView) => {
                    Row({ space: 6 }) {
                      Stack({ alignContent: Alignment.Center }) {
                        Circle().width(28).height(28)
                          .fill(this.whoOf(it) === p.name ? AppColors.onAccent : this.personColor(p))
                          .opacity(this.whoOf(it) === p.name ? 0.22 : 0.15)
                        Text(p.name.length > 0 ? p.name.substring(0, 1) : '?')
                          .fontSize(13).fontWeight(FontWeight.Medium).fontColor(this.personFg(it, p))
                      }.width(28).height(28)
                      Text(p.name).fontSize(13).fontWeight(FontWeight.Medium)
                        .fontColor(this.personFg(it, p)).maxLines(1)
                        .constraintSize({ maxWidth: 160 })
                        .textOverflow({ overflow: TextOverflow.Ellipsis })
                    }
                    .height(36)
                    .padding({ left: 4, right: 12, top: 4, bottom: 4 })
                    .backgroundColor(this.personBg(it, p))
                    .borderRadius(18)
                    .margin({ right: 6, bottom: 6 })
                    .onClick(() => {
                      this.mark(it, p.name);
                    })
                  }, (p: PersonView) => `${p.id}:${p.name}`)
                  Button('清空').height(36).fontSize(13)
                    .padding({ left: 12, right: 12 })
                    .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(18)
                    .margin({ right: 6, bottom: 6 })
                    .onClick(() => {
                      this.mark(it, '');
                    })
                }.width('100%')
              }
              .width('100%')
              .padding({ left: 18, right: 18, top: 16, bottom: 14 })
              .borderRadius(AppMetrics.cardRadius)
              .backgroundColor(this.selected === it.id ? AppColors.cardPressed : AppColors.card)
              .shadow({ radius: 10, color: AppColors.shadow, offsetX: 0, offsetY: 0 })
              .border({
                width: this.selected === it.id ? 1.5 : (this.isDark ? 0.5 : 0),
                color: this.selected === it.id ? AppColors.primary : AppColors.line
              })
              .onClick(() => {
                this.selected = this.selected === it.id ? '' : it.id;
                this.playItem(it);
              })
            }
          }, (it: LabelItem) => `${it.id}|${this.whoOf(it)}|${it.spkTag}|${it.manual}|${it.spkScore}|${this.playingId}|${this.selected === it.id}`)

          if (this.items.length < this.allItems.length) {
            ListItem() {
              Button(`加载更早的转写（还有 ${this.allItems.length - this.items.length} 条）`)
                .width('100%').height(42).fontSize(13)
                .backgroundColor(AppColors.card).fontColor(AppColors.primary).borderRadius(14)
                .onClick(() => {
                  this.loadMore();
                })
            }
          }
        }
        .layoutWeight(1)
        .width('100%')
        .scrollBar(BarState.Auto)
        .cachedCount(4)
        .padding({ bottom: 24 })
      }
    }
    .padding(AppMetrics.pagePadding)
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }
}
