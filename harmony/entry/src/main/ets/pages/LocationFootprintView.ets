/**
 * 位置足迹内容体（可嵌入设置二级页，也可被独立 LocationPage 包一层 AppHeader 使用）。
 * 结构按用户 12-24 要求合并：当天轨迹直接放在设置→位置足迹二级页，不再点“查看”进三级页；
 * 同类设置合并为「位置记录 / 地名与整理」两张卡，避免与独立页重复出现两个“当时在/地名查询”。
 */
import { promptAction } from '@kit.ArkUI';
import { common } from '@kit.AbilityKit';
import { LocationStore, LocationTracker, LocDay, LocPoint, Stay, LocStatus, TimeSpan } from '../core/LocationStore';
import { Settings, AppFlags } from '../core/Settings';
import { Runtime } from '../core/Runtime';
import { Digest, DigestEvent, DigestResult } from '../core/Digest';
import { MemoryStore } from '../core/MemoryStore';
import { TranscriptRow } from '../core/SegmentStore';
import { Footprint, FootprintBuilder } from '../core/Footprint';
import { LocalSecrets, AmapLocal } from '../core/LocalSecrets';
import { AppColors, EmptyState, SectionCard, StatusPill } from '../common/AppUi';
import { ThemeManager } from '../common/AppTheme';

const MAP_H: number = 188;

interface StayEvent {
  title: string;
  start: number;
  end: number;
}

function two(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${two(d.getHours())}:${two(d.getMinutes())}`;
}

function dayLabel(day: string): string {
  const today: string = LocationStore.today();
  if (day === today) {
    return '今天';
  }
  const p: string[] = day.split('-');
  return `${Number(p[1])}月${Number(p[2])}日`;
}

/** 原版 LocationPage 的日期标题：12月24日 周四 · 今天。 */
function dayLong(day: string): string {
  const p: string[] = day.split('-');
  const d: Date = new Date(Number(p[0]), Number(p[1]) - 1, Number(p[2]));
  const wk: string[] = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
  const base: string = `${Number(p[1])}月${Number(p[2])}日 ${wk[d.getDay()]}`;
  return day === LocationStore.today() ? `${base} · 今天` : base;
}

function dur(ms: number): string {
  if (ms <= 0) {
    return '0 分';
  }
  const m: number = Math.round(ms / 60000);
  if (m < 60) {
    return `${m} 分`;
  }
  return `${Math.floor(m / 60)} 小时 ${m % 60} 分`;
}

@Component
export struct LocationFootprintView {
  @State day: string = '';
  @State points: LocPoint[] = [];
  @State stays: Stay[] = [];
  @State spans: TimeSpan[] = [];
  @State distanceM: number = 0;
  @State homeMs: number = 0;
  @State outMs: number = 0;
  @State locOn: boolean = false;
  @State lookup: boolean = true;
  @State includeSituation: boolean = true;
  @State amapOn: boolean = false;
  @State amapKeyInput: string = '';
  @State permitted: boolean = false;
  @State systemOn: boolean = false;
  @State tracking: boolean = false;
  @State lastText: string = '';
  @State msg: string = '';
  @State settingMsg: string = '';
  @State busy: boolean = false;
  @State editIdx: number = -1;
  @State editName: string = '';
  @State editHome: boolean = false;
  @State selectedSpan: number = -1;
  @State spanHint: string = '点时间轴看每段在哪';
  @State timeW: number = 0;
  // #244 P1 对齐原版 LocationPage：时间轴 / 路线 分段切换 + 每段停留关联当时整理出的事件。
  @State viewMode: string = 'timeline';
  @State dayEvents: StayEvent[] = [];
  private hydrating: boolean = false;
  private refreshTimer: number = -1;
  private mapCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));
  private timeCtx: CanvasRenderingContext2D = new CanvasRenderingContext2D(new RenderingContextSettings(true));

  aboutToAppear(): void {
    const ctx = getContext() as common.UIAbilityContext;
    Settings.load(ctx);
    this.locOn = AppFlags.locationOn;
    this.lookup = AppFlags.locationLookup;
    this.includeSituation = AppFlags.includeSituation;
    this.amapOn = LocationStore.hasAmapKey(ctx);
    this.day = LocationStore.today();
    this.reload(true);
    if (this.locOn && LocationStore.hasPermission() && LocationStore.systemOn()) {
      LocationTracker.start(ctx).then(() => {
        this.syncStatus();
      }).catch(() => {
      });
    }
    this.refreshTimer = setInterval(() => {
      this.reload(false);
    }, 15000);
    if (Runtime.locTest) {
      setTimeout(() => {
        const p: string = LocationStore.debugSituation(ctx, this.day);
        const d: string = Digest.debugSituation(ctx, this.day);
        const fp: Footprint | undefined = FootprintBuilder.build(ctx, this.day);
        this.msg = `位置自检：${p}；整理自检：${d}；足迹自检：${fp ? fp.body.split('\n')[0] : '(空)'}`;
        LocationStore.debugAmap(ctx).then((name: string) => {
          this.msg += `；高德自检：${name === '' ? '(空)' : name}`;
        }).catch(() => {
        });
      }, 1200);
    }
  }

  aboutToDisappear(): void {
    if (this.refreshTimer !== -1) {
      clearInterval(this.refreshTimer);
      this.refreshTimer = -1;
    }
  }

  private syncStatus(): void {
    const st: LocStatus = LocationStore.status();
    this.permitted = st.permitted;
    this.systemOn = st.systemOn;
    this.tracking = st.tracking;
    this.lastText = st.lastText;
  }

  private reload(withHydrate: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    LocationStore.invalidate();
    const d: LocDay = LocationStore.loadDay(ctx, this.day);
    this.points = d.points;
    this.stays = d.stays;
    this.spans = LocationStore.timeline(this.day, d, Date.now());
    this.distanceM = d.distanceM;
    this.homeMs = d.homeMs;
    this.outMs = d.outMs;
    this.loadDayEvents(ctx);
    this.syncStatus();
    setTimeout(() => {
      if (this.viewMode === 'route') {
        this.drawMap();
      } else {
        this.drawTimeline();
      }
    }, 40);
    if (withHydrate && this.locOn && this.lookup && !this.hydrating) {
      this.hydrating = true;
      LocationStore.hydrateDay(ctx, this.day).then((n: number) => {
        this.hydrating = false;
        if (n > 0) {
          this.reload(false);
        }
      }).catch(() => {
        this.hydrating = false;
      });
    }
  }

  /** 对齐原版 StayEvents：把当天整理出的事件按时间映射到每段停留里。 */
  private loadDayEvents(ctx: common.UIAbilityContext): void {
    const out: StayEvent[] = [];
    try {
      const dr: DigestResult = MemoryStore.loadDay(ctx, this.day);
      const rows: TranscriptRow[] = MemoryStore.transcripts(ctx, this.day);
      for (let i = 0; i < dr.events.length; i++) {
        const e: DigestEvent = dr.events[i];
        let st: number = e.startMs !== undefined && e.startMs > 0 ? e.startMs : 0;
        let en: number = e.endMs !== undefined && e.endMs > st ? e.endMs : st;
        if (st <= 0 && e.from > 0 && e.from <= rows.length) {
          st = rows[e.from - 1].startMs;
        }
        if (en <= st && e.to > 0 && e.to <= rows.length) {
          const r: TranscriptRow = rows[e.to - 1];
          en = r.startMs + (r.durMs > 0 ? r.durMs : 0);
        }
        if (st > 0) {
          out.push({ title: e.title, start: st, end: en > st ? en : st });
        }
      }
    } catch (e) {
      this.dayEvents = [];
      return;
    }
    this.dayEvents = out;
  }

  private eventsForStay(s: Stay): StayEvent[] {
    const out: StayEvent[] = [];
    for (let i = 0; i < this.dayEvents.length; i++) {
      const e: StayEvent = this.dayEvents[i];
      if (e.start <= s.end && e.end >= s.start) {
        out.push(e);
      }
    }
    return out;
  }

  private async toggleLocation(on: boolean): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    if (this.busy) {
      return;
    }
    this.busy = true;
    if (on) {
      const ok: boolean = await LocationStore.requestPermission(ctx);
      Settings.saveLocationOn(ctx, true);
      this.locOn = true;
      // 即使系统定位总开关没开/采集尚未起来，也先让已在运行的录音长时任务同步为“录音+定位”。
      LocationStore.notifyChanged();
      if (!ok) {
        this.msg = '没有定位权限：请在系统设置 → 应用 → 涛声 → 位置信息里选“仅使用期间允许”';
        promptAction.showToast({ message: '请授权定位，选“仅使用期间允许”' });
        this.busy = false;
        this.syncStatus();
        return;
      }
      if (!LocationStore.systemOn()) {
        this.msg = '系统“位置信息”总开关是关的，打开后才会开始记录';
        promptAction.showToast({ message: '请先打开系统位置信息' });
      } else {
        const started: boolean = await LocationTracker.start(ctx);
        this.msg = started ? '位置足迹已打开，约每 5 分钟记一个点' : '位置已打开，但采集启动失败，稍后重试';
      }
    } else {
      Settings.saveLocationOn(ctx, false);
      LocationTracker.stop();
      this.locOn = false;
      LocationStore.notifyChanged();
      this.msg = '位置足迹已关闭，之后不再记录新位置；已有记录保留';
    }
    this.busy = false;
    this.reload(false);
    setTimeout(() => {
      this.reload(false);
    }, 3000);
  }

  private async retryStart(): Promise<void> {
    const ctx = getContext() as common.UIAbilityContext;
    if (!this.locOn) {
      promptAction.showToast({ message: '先打开“记录全天位置”' });
      return;
    }
    const ok: boolean = await LocationStore.requestPermission(ctx);
    if (!ok) {
      this.msg = '还没拿到定位权限：点“去授权”时请选“仅使用期间允许”，不要选“每次使用询问”';
      this.syncStatus();
      return;
    }
    const started: boolean = await LocationTracker.start(ctx);
    LocationStore.notifyChanged();
    this.msg = started ? '定位采集已启动' : '系统定位未开或服务不可用';
    this.reload(false);
  }

  private saveAmapSecret(): void {
    const ctx = getContext() as common.UIAbilityContext;
    const d: AmapLocal = LocalSecrets.load(ctx).amap;
    const key: string = this.amapKeyInput.trim() !== '' ? this.amapKeyInput.trim() : d.webKey;
    if (key === '') {
      this.settingMsg = '请填写高德 Web 服务 Key';
      return;
    }
    const ok: boolean = LocalSecrets.saveAmap(ctx, key, d.baseUrl);
    if (ok) {
      LocationStore.reloadAmap();
      this.amapKeyInput = '';
      this.amapOn = LocationStore.hasAmapKey(ctx);
      this.settingMsg = '高德 Key 已存本机（不随包、不进备份；地名查询下次生效）';
    } else {
      this.settingMsg = '保存失败：请检查本机存储空间';
    }
  }

  private shift(delta: number): void {
    const next: string = LocationStore.shiftDay(this.day, delta);
    if (next > LocationStore.today()) {
      return;
    }
    this.day = next;
    this.editIdx = -1;
    this.selectedSpan = -1;
    this.spanHint = '点时间轴看每段在哪';
    this.msg = '';
    this.reload(true);
  }

  private beginEdit(s: Stay, i: number): void {
    this.editIdx = i;
    this.editName = s.name;
    this.editHome = s.home;
  }

  private saveEdit(s: Stay): void {
    const name: string = this.editName.trim();
    if (name === '') {
      promptAction.showToast({ message: '地点名不能为空' });
      return;
    }
    const ctx = getContext() as common.UIAbilityContext;
    LocationStore.saveManual(ctx, s.lat, s.lng, name, this.editHome);
    this.editIdx = -1;
    this.msg = `已保存地点：${name}${this.editHome ? '（家）' : ''}`;
    this.reload(false);
  }

  /** 一键标家/取消家：标家后这个坐标 150m 内的时间段都按“在家”算。 */
  private markHome(s: Stay, home: boolean): void {
    const ctx = getContext() as common.UIAbilityContext;
    const name: string = s.name.trim();
    LocationStore.saveManual(ctx, s.lat, s.lng, name, home);
    this.editIdx = -1;
    const label: string = name !== '' ? `“${name}”` : '这个地点';
    this.msg = home ? `已把${label}标为家，时间轴按这里算在家` : '已取消家标记，改回按夜间停留推断';
    promptAction.showToast({ message: this.msg });
    this.reload(false);
  }

  private resetName(s: Stay): void {
    const ctx = getContext() as common.UIAbilityContext;
    LocationStore.clearManual(ctx, s.lat, s.lng);
    this.editIdx = -1;
    this.msg = '已恢复自动地名';
    this.reload(false);
    LocationStore.geocode(ctx, s.lat, s.lng).then(() => {
      this.reload(false);
    }).catch(() => {
    });
  }

  private clearDay(): void {
    promptAction.showDialog({
      title: '清空当天位置',
      message: `只删除 ${this.day} 的定位点和停留，不影响整理结果。`,
      buttons: [
        { text: '取消', color: '#66736F' },
        { text: '清空', color: '#B42318' },
      ],
    }).then((res: promptAction.ShowDialogSuccessResponse) => {
      if (res.index === 1) {
        const ctx = getContext() as common.UIAbilityContext;
        LocationStore.clearDay(ctx, this.day);
        this.editIdx = -1;
        this.msg = '当天位置已清空';
        this.settingMsg = '当天位置已清空';
        this.reload(false);
      }
    });
  }

  private spanName(s: TimeSpan): string {
    if (s.kind === 'move') {
      return '路上';
    }
    if (s.kind === 'gap') {
      return '没有记录';
    }
    for (let i = 0; i < this.stays.length; i++) {
      const st: Stay = this.stays[i];
      if (st.start === s.start && st.end === s.end) {
        if (s.home) {
          return st.name !== '' && st.name !== '家' ? `家 · ${st.name}` : '家';
        }
        return st.name !== '' ? st.name : '停留';
      }
    }
    return s.home ? '家' : '停留';
  }

  /** 点时间轴：按 0–24 点比例定位到某段；再点同段取消选中。 */
  private selectSpanAt(xVp: number, widthVp: number): void {
    if (this.points.length === 0 || widthVp <= 0) {
      return;
    }
    const p: string[] = this.day.split('-');
    const dayStart: number = new Date(Number(p[0]), Number(p[1]) - 1, Number(p[2]), 0, 0, 0).getTime();
    const total: number = 24 * 60 * 60 * 1000;
    const fraction: number = Math.max(0, Math.min(0.9999, xVp / widthVp));
    const at: number = dayStart + fraction * total;
    let hit: number = -1;
    for (let i = 0; i < this.spans.length; i++) {
      if (at >= this.spans[i].start && at < this.spans[i].end) {
        hit = i;
        break;
      }
    }
    this.selectedSpan = hit === this.selectedSpan ? -1 : hit;
    if (this.selectedSpan < 0) {
      this.spanHint = '点时间轴看每段在哪';
    } else {
      const s: TimeSpan = this.spans[this.selectedSpan];
      this.spanHint = `${clock(s.start)}–${clock(s.end)} · ${this.spanName(s)} · ${dur(s.end - s.start)}`;
    }
    this.drawTimeline();
  }

  private drawMap(): void {
    const w: number = this.mapCtx.width;
    const h: number = this.mapCtx.height;
    if (w <= 0 || h <= 0) {
      return;
    }
    this.mapCtx.clearRect(0, 0, w, h);
    this.mapCtx.fillStyle = ThemeManager.hex('cardSoft');
    this.mapCtx.fillRect(0, 0, w, h);
    if (this.points.length === 0) {
      return;
    }
    let minLat: number = this.points[0].lat;
    let maxLat: number = this.points[0].lat;
    let minLng: number = this.points[0].lng;
    let maxLng: number = this.points[0].lng;
    for (let i = 1; i < this.points.length; i++) {
      const p: LocPoint = this.points[i];
      minLat = Math.min(minLat, p.lat);
      maxLat = Math.max(maxLat, p.lat);
      minLng = Math.min(minLng, p.lng);
      maxLng = Math.max(maxLng, p.lng);
    }
    const pad: number = 18;
    const midLat: number = (minLat + maxLat) / 2 * Math.PI / 180;
    const spanX: number = Math.max((maxLng - minLng) * Math.cos(midLat), 0.003);
    const spanY: number = Math.max(maxLat - minLat, 0.003);
    const scale: number = Math.min((w - pad * 2) / spanX, (h - pad * 2) / spanY);
    const cx: number = (minLng + maxLng) / 2;
    const cy: number = (minLat + maxLat) / 2;
    const xOf = (lng: number): number => w / 2 + (lng - cx) * Math.cos(midLat) * scale;
    const yOf = (lat: number): number => h / 2 - (lat - cy) * scale;
    this.mapCtx.strokeStyle = ThemeManager.hex('primary');
    this.mapCtx.globalAlpha = 0.55;
    this.mapCtx.lineWidth = 2.5;
    this.mapCtx.beginPath();
    for (let i = 0; i < this.points.length; i++) {
      const p: LocPoint = this.points[i];
      if (i === 0) {
        this.mapCtx.moveTo(xOf(p.lng), yOf(p.lat));
      } else {
        this.mapCtx.lineTo(xOf(p.lng), yOf(p.lat));
      }
    }
    this.mapCtx.stroke();
    this.mapCtx.globalAlpha = 1;
    for (let i = 0; i < this.points.length; i++) {
      const q: LocPoint = this.points[i];
      this.mapCtx.beginPath();
      this.mapCtx.fillStyle = ThemeManager.hex('primary');
      this.mapCtx.globalAlpha = 0.5;
      this.mapCtx.arc(xOf(q.lng), yOf(q.lat), 2, 0, Math.PI * 2);
      this.mapCtx.fill();
    }
    this.mapCtx.globalAlpha = 1;
    for (let i = 0; i < this.stays.length; i++) {
      const s: Stay = this.stays[i];
      this.mapCtx.beginPath();
      this.mapCtx.fillStyle = s.home ? ThemeManager.hex('success') : ThemeManager.hex('primary');
      this.mapCtx.arc(xOf(s.lng), yOf(s.lat), 6, 0, Math.PI * 2);
      this.mapCtx.fill();
      const label: string = s.name !== '' ? s.name : (s.home ? '家' : '停留');
      this.mapCtx.fillStyle = ThemeManager.hex('text');
      this.mapCtx.font = '10px sans-serif';
      this.mapCtx.fillText(label, xOf(s.lng) + 8, yOf(s.lat) - 6);
    }
    const first: LocPoint = this.points[0];
    const last: LocPoint = this.points[this.points.length - 1];
    this.mapCtx.beginPath();
    this.mapCtx.fillStyle = ThemeManager.hex('blue');
    this.mapCtx.arc(xOf(first.lng), yOf(first.lat), 7, 0, Math.PI * 2);
    this.mapCtx.fill();
    this.mapCtx.beginPath();
    this.mapCtx.fillStyle = ThemeManager.hex('danger');
    this.mapCtx.arc(xOf(last.lng), yOf(last.lat), 7, 0, Math.PI * 2);
    this.mapCtx.fill();
  }

  private drawTimeline(): void {
    const w: number = this.timeCtx.width;
    const h: number = this.timeCtx.height;
    if (w <= 0 || h <= 0) {
      return;
    }
    this.timeCtx.clearRect(0, 0, w, h);
    this.timeCtx.fillStyle = ThemeManager.hex('line');
    this.timeCtx.fillRect(0, 0, w, h);
    const p: string[] = this.day.split('-');
    const dayStart: number = new Date(Number(p[0]), Number(p[1]) - 1, Number(p[2]), 0, 0, 0).getTime();
    const total: number = 24 * 60 * 60 * 1000;
    for (let i = 0; i < this.spans.length; i++) {
      const s: TimeSpan = this.spans[i];
      const x0: number = (s.start - dayStart) / total * w;
      const x1: number = (s.end - dayStart) / total * w;
      this.timeCtx.globalAlpha = this.selectedSpan >= 0 && this.selectedSpan !== i ? 0.35 : 1;
      if (s.kind === 'gap') {
        this.timeCtx.fillStyle = ThemeManager.hex('line');
      } else if (s.kind === 'move') {
        this.timeCtx.fillStyle = ThemeManager.hex('sub');
        this.timeCtx.globalAlpha = (this.selectedSpan >= 0 && this.selectedSpan !== i ? 0.35 : 1) * 0.35;
      } else {
        this.timeCtx.fillStyle = s.home ? ThemeManager.hex('success') : ThemeManager.hex('primary');
      }
      this.timeCtx.fillRect(x0, 0, Math.max(1, x1 - x0), h);
      this.timeCtx.globalAlpha = 1;
      if (this.selectedSpan === i) {
        this.timeCtx.strokeStyle = ThemeManager.hex('text');
        this.timeCtx.lineWidth = 1.5;
        this.timeCtx.strokeRect(x0 + 0.75, 0.75, Math.max(1, x1 - x0) - 1.5, h - 1.5);
      }
    }
    const now: number = Date.now();
    if (this.day === LocationStore.today() && now >= dayStart && now < dayStart + total) {
      this.timeCtx.fillStyle = ThemeManager.hex('danger');
      this.timeCtx.fillRect((now - dayStart) / total * w, 0, 2, h);
    }
  }

  @Builder
  legendDot(color: ResourceColor, text: string) {
    Row({ space: 5 }) {
      Circle({ width: 8, height: 8 }).fill(color)
      Text(text).fontSize(12).fontColor(AppColors.sub)
    }
  }

  build() {
    Column({ space: 16 }) {
      // ① 位置记录：对齐原版 LocationPage 第一张卡（headline 16 + subhead 13 + 50x30 主题橙开关）。
      SectionCard() {
        Row({ space: 12 }) {
          Column({ space: 4 }) {
            Text('记录全天位置')
              .fontSize(16).fontWeight(600).fontColor(AppColors.text)
            Text('跟随收音服务，约每 5 分钟记一个点；位置记录只存手机本地。')
              .fontSize(13).fontColor(AppColors.sub).lineHeight(18).maxLines(3)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          Toggle({ type: ToggleType.Switch, isOn: this.locOn })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.toggleLocation(on);
            })
        }.width('100%').alignItems(VerticalAlign.Top)

        Row({ space: 6 }) {
          StatusPill({ label: this.permitted ? '已授权' : '未授权', tone: this.permitted ? 'success' : 'danger' })
          StatusPill({ label: this.systemOn ? '系统定位开' : '系统定位关', tone: this.systemOn ? 'success' : 'danger' })
          StatusPill({ label: this.tracking ? '采集中' : '未采集', tone: this.tracking ? 'primary' : 'neutral' })
        }.width('100%')

        if (this.lastText !== '') {
          Text(this.lastText).fontSize(13).fontColor(AppColors.sub).width('100%').maxLines(2).lineHeight(18)
        }
        if (!this.permitted || !this.systemOn || (this.locOn && !this.tracking)) {
          Column({ space: 8 }) {
            Text(!this.permitted ? '需要定位权限' : (!this.systemOn ? '系统定位没开' : '采集没有在跑'))
              .fontSize(16).fontWeight(600).fontColor(AppColors.text).width('100%')
            Text(this.msg !== '' ? this.msg : (!this.permitted ? '点“去授权”后请选“仅使用期间允许”；选“每次使用询问”或“本次使用允许”退到后台后可能不记录。' :
              (!this.systemOn ? '手机“位置信息”总开关关着，打开后才会开始记录。' : '定位采集没有在跑，点下面重新启动。')))
              .fontSize(13).fontColor(AppColors.sub).width('100%').lineHeight(18)
            Button(!this.permitted ? '去授权' : (!this.systemOn ? '重新检查' : '重新启动采集')).height(36).fontSize(13).fontWeight(FontWeight.Medium)
              .padding({ left: 16, right: 16 })
              .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(18)
              .onClick(() => {
                this.retryStart();
              })
          }
          .width('100%').padding(14).backgroundColor(AppColors.primarySoft).borderRadius(14)
          .alignItems(HorizontalAlign.Start)
        } else if (this.msg !== '') {
          Text(this.msg).fontSize(13).fontColor(AppColors.primary).width('100%').maxLines(2).lineHeight(18)
        }
      }

      // ② 当天/所选日足迹：日期切换、时间轴/路线分段（原版 Segments 轨道胶囊）、统计与停留事件。
      SectionCard({ title: `${dayLabel(this.day)}的足迹`, hint: `${this.points.length} 个定位点` }) {
        Row() {
          Text('‹').fontSize(20).fontColor(AppColors.primary)
            .padding({ left: 10, right: 10, top: 2, bottom: 2 })
            .onClick(() => {
              this.shift(-1);
            })
          Text(dayLong(this.day))
            .fontSize(16).fontWeight(600).fontColor(AppColors.text)
            .layoutWeight(1).textAlign(TextAlign.Center)
          Text('›').fontSize(20)
            .fontColor(this.day === LocationStore.today() ? AppColors.faint : AppColors.primary)
            .padding({ left: 10, right: 10, top: 2, bottom: 2 })
            .onClick(() => {
              this.shift(1);
            })
        }.width('100%').alignItems(VerticalAlign.Center)

        Row({ space: 3 }) {
          Text('时间轴').fontSize(13).textAlign(TextAlign.Center).layoutWeight(1)
            .fontWeight(this.viewMode === 'timeline' ? FontWeight.Medium : FontWeight.Normal)
            .fontColor(this.viewMode === 'timeline' ? AppColors.text : AppColors.sub)
            .backgroundColor(this.viewMode === 'timeline' ? AppColors.trackThumb : AppColors.track)
            .padding({ top: 7, bottom: 7 }).borderRadius(17)
            .onClick(() => {
              this.viewMode = 'timeline';
              setTimeout(() => {
                this.drawTimeline();
              }, 30);
            })
          Text('路线').fontSize(13).textAlign(TextAlign.Center).layoutWeight(1)
            .fontWeight(this.viewMode === 'route' ? FontWeight.Medium : FontWeight.Normal)
            .fontColor(this.viewMode === 'route' ? AppColors.text : AppColors.sub)
            .backgroundColor(this.viewMode === 'route' ? AppColors.trackThumb : AppColors.track)
            .padding({ top: 7, bottom: 7 }).borderRadius(17)
            .onClick(() => {
              this.viewMode = 'route';
              setTimeout(() => {
                this.drawMap();
              }, 30);
            })
        }.width('100%').padding(3).backgroundColor(AppColors.track).borderRadius(20)

        if (this.viewMode === 'timeline') {
          Text(this.spanHint)
            .fontSize(13)
            .fontColor(this.selectedSpan >= 0 ? AppColors.text : AppColors.faint)
            .width('100%').maxLines(1).lineHeight(18)
          Stack({ alignContent: Alignment.TopStart }) {
            Canvas(this.timeCtx)
              .width('100%')
              .height(34)
              .borderRadius(10)
              .clip(true)
              .onAreaChange((_old: Area, area: Area) => {
                this.timeW = Number(area.width);
              })
              .onReady(() => {
                this.drawTimeline();
              })
            Row()
              .width('100%')
              .height(34)
              .backgroundColor('#01000000')
              .hitTestBehavior(HitTestMode.Block)
              .onClick((event: ClickEvent) => {
                this.selectSpanAt(event.x, this.timeW);
              })
          }
          .width('100%')
          .height(34)
          Row() {
            Text('0').fontSize(12).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.Start)
            Text('6').fontSize(12).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.Center)
            Text('12').fontSize(12).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.Center)
            Text('18').fontSize(12).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.Center)
            Text('24').fontSize(12).fontColor(AppColors.faint).layoutWeight(1).textAlign(TextAlign.End)
          }.width('100%')
          Row({ space: 12 }) {
            this.legendDot(AppColors.success, '在家')
            this.legendDot(AppColors.primary, '外出停留')
            this.legendDot(ThemeManager.hex('sub'), '路上')
            this.legendDot(ThemeManager.hex('line'), '无记录')
          }.width('100%')
          if (this.points.length === 0) {
            Column() {
              Text('这一天没有位置记录').fontSize(13).fontColor(AppColors.faint)
            }.width('100%').height(80).justifyContent(FlexAlign.Center)
          }
        } else {
          if (this.points.length === 0) {
            Column() {
              Text('这一天没有位置记录').fontSize(13).fontColor(AppColors.faint)
            }.width('100%').height(80).justifyContent(FlexAlign.Center)
          } else {
            Canvas(this.mapCtx)
              .width('100%')
              .height(MAP_H)
              .borderRadius(14)
              .clip(true)
              .onReady(() => {
                this.drawMap();
              })
            Row({ space: 14 }) {
              this.legendDot(AppColors.success, '起点')
              this.legendDot(AppColors.danger, '终点')
              this.legendDot(AppColors.primary, '停留')
            }.width('100%')
            if (this.dayEvents.length > 0) {
              Text(`沿途整理出 ${this.dayEvents.length} 件事，按时间列在下面每段停留里`)
                .fontSize(13).fontColor(AppColors.sub).width('100%').lineHeight(18)
            }
          }
        }
        Divider().color(AppColors.line)
        Row() {
          Text(`在家 ${dur(this.homeMs)}`).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.success)
            .layoutWeight(1).textAlign(TextAlign.Center)
          Text(`外出 ${dur(this.outMs)}`).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.primary)
            .layoutWeight(1).textAlign(TextAlign.Center)
          Text(`移动 ${(this.distanceM / 1000).toFixed(1)} km`).fontSize(13).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
            .layoutWeight(1).textAlign(TextAlign.Center)
        }.width('100%').alignItems(VerticalAlign.Center)
      }

      // ③ 停留地点：对齐原版停留列表（headline 16 地名 + caption 12 时间 + 细分隔线）。
      SectionCard({ title: '停留地点', hint: this.stays.length > 0 ? `${this.stays.length} 段` : '暂无' }) {
        Text('标为家后，这个地点 150 米内的时间段都按“在家”算，时间轴和在家时长会同步更新；不再只靠夜里自动猜。')
          .fontSize(13).fontColor(AppColors.sub).width('100%').lineHeight(18)
        if (this.stays.length === 0) {
          Text('识别到停留后，这里会出现地点和时间段；点“改名”可以纠正地名。')
            .fontSize(13).fontColor(AppColors.faint).width('100%').lineHeight(18)
        }
        ForEach(this.stays, (s: Stay, i: number) => {
          Column({ space: 8 }) {
            Row({ space: 8 }) {
              Text(`${clock(s.start)}–${clock(s.end)}`).fontSize(12).fontColor(AppColors.sub).maxLines(1)
              Text(s.home ? '家' : (s.name !== '' ? s.name : '未命名地点'))
                .fontSize(16).fontWeight(600)
                .fontColor(s.home ? AppColors.success : AppColors.text)
                .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
              StatusPill({ label: s.home ? '在家' : '外出', tone: s.home ? 'success' : 'primary' })
              if (s.manual) {
                StatusPill({ label: '手动', tone: 'primary' })
              }
              StatusPill({ label: dur(s.end - s.start), tone: 'neutral' })
            }.width('100%').alignItems(VerticalAlign.Center)
            if (this.editIdx === i) {
              Column({ space: 8 }) {
                TextInput({ text: $$this.editName, placeholder: '例如：公司 / 香山湖 / 家' })
                  .height(42).width('100%').fontSize(15)
                  .fontColor(AppColors.text).placeholderColor(AppColors.faint)
                  .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(14)
                Text('标为家后，这个地点 150 米内都算“在家”，不再按夜里自动猜。')
                  .fontSize(12).fontColor(AppColors.sub).width('100%').lineHeight(16)
                Row({ space: 8 }) {
                  Button(this.editHome ? '已标为家' : '标为家').height(36).fontSize(13)
                    .backgroundColor(this.editHome ? AppColors.successSoft : AppColors.cardSoft)
                    .fontColor(this.editHome ? AppColors.success : AppColors.sub).borderRadius(18)
                    .onClick(() => {
                      this.editHome = !this.editHome;
                    })
                  Blank()
                  Button('取消').height(36).fontSize(13).padding({ left: 14, right: 14 })
                    .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(18)
                    .onClick(() => {
                      this.editIdx = -1;
                    })
                  Button('保存').height(36).fontSize(13).padding({ left: 16, right: 16 })
                    .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(18)
                    .onClick(() => {
                      this.saveEdit(s);
                    })
                }.width('100%')
              }.width('100%')
            } else {
              Row({ space: 8 }) {
                Button('改名').height(32).fontSize(13).padding({ left: 12, right: 12 })
                  .backgroundColor(AppColors.primarySoft).fontColor(AppColors.primary).borderRadius(16)
                  .onClick(() => {
                    this.beginEdit(s, i);
                  })
                Button(s.home ? '取消家' : '标为家').height(32).fontSize(13).padding({ left: 12, right: 12 })
                  .backgroundColor(s.home ? AppColors.successSoft : AppColors.cardSoft)
                  .fontColor(s.home ? AppColors.success : AppColors.sub).borderRadius(16)
                  .onClick(() => {
                    this.markHome(s, !s.home);
                  })
                if (s.manual) {
                  Button('恢复自动').height(32).fontSize(13).padding({ left: 12, right: 12 })
                    .backgroundColor(AppColors.cardSoft).fontColor(AppColors.sub).borderRadius(16)
                    .onClick(() => {
                      this.resetName(s);
                    })
                }
                Blank()
                Text(s.lat.toFixed(4) + ', ' + s.lng.toFixed(4)).fontSize(12).fontColor(AppColors.faint)
              }.width('100%').alignItems(VerticalAlign.Center)
            }
            if (this.eventsForStay(s).length > 0) {
              Column({ space: 4 }) {
                ForEach(this.eventsForStay(s).slice(0, 2), (ev: StayEvent, idx: number) => {
                  Row({ space: 8 }) {
                    Text(clock(ev.start)).fontSize(12).fontColor(AppColors.faint).width(42)
                    Text(ev.title).fontSize(13).fontColor(AppColors.text).layoutWeight(1).maxLines(1)
                      .textOverflow({ overflow: TextOverflow.Ellipsis })
                  }.width('100%')
                }, (ev: StayEvent, idx: number) => `${ev.start}_${idx}`)
                if (this.eventsForStay(s).length > 2) {
                  Text(`还有 ${this.eventsForStay(s).length - 2} 件事`).fontSize(12).fontColor(AppColors.faint).width('100%')
                }
              }
              .width('100%')
              .padding({ left: 10, right: 10, top: 8, bottom: 8 })
              .backgroundColor(AppColors.cardSoft)
              .borderRadius(12)
            }
          }
          .padding({ top: 10, bottom: 10 })
          .width('100%')
          .border({ width: { bottom: 1 }, color: AppColors.line })
        }, (s: Stay) => `${s.start}_${s.end}_${s.home ? 'h' : 'o'}_${s.manual ? 'm' : 'a'}_${s.name}_${s.lat.toFixed(4)}`)
      }

      // ④ 地名与整理：原版 PlaceSettings（headline 16 标题 + subhead 13 说明 + 橙开关）。
      SectionCard({ title: '地名与整理', hint: '位置只在本机' }) {
        Row({ space: 12 }) {
          Column({ space: 4 }) {
            Text('位置地名查询').fontSize(16).fontWeight(600).fontColor(AppColors.text)
            Text(this.lookup
              ? (this.amapOn ? '已配置高德 Key，优先用高德把坐标翻成中文地名；关掉只记经纬度、不出网'
                : '未配置高德 Key：用系统逆地理；关掉只记经纬度、不出网')
              : '已关闭：只记经纬度，不出网；已有地名保留')
              .fontSize(13).fontColor(AppColors.sub).maxLines(4).lineHeight(18)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          Toggle({ type: ToggleType.Switch, isOn: this.lookup })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.lookup = on;
              const ctx = getContext() as common.UIAbilityContext;
              Settings.saveLocationLookup(ctx, on);
              this.settingMsg = on ? '已开启地名查询（需要填写高德 Key；未填用系统逆地理）'
                : '已关闭地名查询（只记经纬度，不出网）';
              if (on) {
                this.reload(true);
              }
            })
        }.width('100%').alignItems(VerticalAlign.Top)

        Column({ space: 8 }) {
          Text('高德地名查询密钥（可选）').fontSize(13).fontColor(AppColors.sub).width('100%')
          Row({ space: 8 }) {
            TextInput({ placeholder: '粘贴高德 Web 服务 Key（已保存可留空）', text: this.amapKeyInput })
              .height(42).layoutWeight(1).fontSize(15).type(InputType.Password)
              .fontColor(AppColors.text).placeholderColor(AppColors.faint)
              .backgroundColor(AppColors.cardSoft).border({ width: 1, color: AppColors.line }).borderRadius(14)
              .onChange((v: string) => {
                this.amapKeyInput = v;
              })
            Button('保存').height(42).fontSize(14).fontWeight(FontWeight.Medium).padding({ left: 16, right: 16 })
              .backgroundColor(AppColors.primary).fontColor(AppColors.onAccent).borderRadius(21)
              .onClick(() => {
                this.saveAmapSecret();
              })
          }.width('100%')
          Text('只存本机，不随安装包、备份或设置导出携带；不回显、不写日志；留空保存沿用旧 Key。')
            .fontSize(12).fontColor(AppColors.faint).width('100%').lineHeight(16)
        }.width('100%').padding(14).backgroundColor(AppColors.cardSoft).borderRadius(14)

        Divider().color(AppColors.line)
        Row({ space: 12 }) {
          Column({ space: 4 }) {
            Text('整理时带上“当时在”').fontSize(16).fontWeight(600).fontColor(AppColors.text)
            Text('把地点作为资料交给模型，帮助判断场景和事件 place；以原话为准')
              .fontSize(13).fontColor(AppColors.sub).maxLines(3).lineHeight(18)
          }.alignItems(HorizontalAlign.Start).layoutWeight(1)
          Toggle({ type: ToggleType.Switch, isOn: this.includeSituation })
            .selectedColor(AppColors.primary)
            .width(50).height(30)
            .onChange((on: boolean) => {
              this.includeSituation = on;
              const ctx = getContext() as common.UIAbilityContext;
              Settings.saveIncludeSituation(ctx, on);
              this.settingMsg = on ? '已开启：整理会带上地点情境（下一次整理生效）' : '已关闭：整理不再发送地点';
            })
        }.width('100%').alignItems(VerticalAlign.Top)

        Divider().color(AppColors.line)
        Text(`位置只保存在本机 files/location/，不会上传坚果云；地名查询会把坐标发给${this.amapOn ? '高德 Web 服务' : '系统定位服务'}，整理时只读本地缓存。`)
          .fontSize(12).fontColor(AppColors.faint).width('100%').lineHeight(17)
        Row({ space: 10 }) {
          Button('清空当天位置').height(36).fontSize(13)
            .padding({ left: 14, right: 14 })
            .backgroundColor(AppColors.dangerSoft).fontColor(AppColors.danger).borderRadius(18)
            .onClick(() => {
              this.clearDay();
            })
          if (this.settingMsg !== '') {
            Text(this.settingMsg).fontSize(12).fontColor(AppColors.primary).layoutWeight(1).maxLines(3).lineHeight(16)
          }
        }.width('100%').alignItems(VerticalAlign.Center)
      }

      Text('涛声 · 位置足迹').fontSize(12).fontColor(AppColors.faint).width('100%')
        .textAlign(TextAlign.Center).padding({ top: 4, bottom: 4 })
    }
    .width('100%')
    .alignItems(HorizontalAlign.Start)
  }
}
