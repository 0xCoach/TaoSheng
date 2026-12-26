/**
 * 位置足迹：对齐原版 TaoSheng 的「定位点 → 停留 → 地名 → 整理情境」链路。
 *
 * - 采集：跟随常驻录音链路，约 5 分钟一个点；精度差于 200m 丢弃，同一分钟原地重复点去重。
 * - 停留：150m 内连续活动且 >=10 分钟；相邻点间隔 >20 分钟视为没有记录。
 * - 地名：系统逆地理编码 + 本地缓存；手动改名/标家优先。整理只读缓存，不在整理时现查网络。
 * - 只存手机本地，不上传；位置开关默认关，用户打开并授权后才采集。
 */
import { geoLocationManager } from '@kit.LocationKit';
import { abilityAccessCtrl, bundleManager, common, Permissions } from '@kit.AbilityKit';
import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { http } from '@kit.NetworkKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { AppFlags } from './Settings';
import { LocalSecrets, AmapLocal } from './LocalSecrets';

const DOMAIN: number = 0x0001;
const TAG: string = 'TAOSHENG';
const INTERVAL_MS: number = 5 * 60 * 1000;
const MAX_ACCURACY_M: number = 200;
const STAY_RADIUS_M: number = 150;
const STAY_MIN_MS: number = 10 * 60 * 1000;
const GAP_MS: number = 20 * 60 * 1000;
const HOME_MIN_MS: number = 60 * 60 * 1000;
const NAME_NEAR_M: number = 150;

function log(k: string, v: string | number): void {
  hilog.info(DOMAIN, TAG, '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : `${n}`;
}

function dayKey(ms: number): string {
  const d: Date = new Date(ms);
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`;
}

function clock(ms: number): string {
  const d: Date = new Date(ms);
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}

function readText(path: string): string {
  const st: fileIo.Stat = fileIo.statSync(path);
  const f: fileIo.File = fileIo.openSync(path, fileIo.OpenMode.READ_ONLY);
  const buf: ArrayBuffer = new ArrayBuffer(st.size);
  fileIo.readSync(f.fd, buf);
  fileIo.closeSync(f);
  return util.TextDecoder.create('utf-8').decodeToString(new Uint8Array(buf));
}

function writeText(path: string, body: string): void {
  const f: fileIo.File = fileIo.openSync(path,
    fileIo.OpenMode.CREATE | fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
  fileIo.writeSync(f.fd, body);
  fileIo.closeSync(f);
}

export interface LocPoint {
  t: number;
  lat: number;
  lng: number;
  acc: number;
}

export interface Stay {
  start: number;
  end: number;
  lat: number;
  lng: number;
  name: string;
  home: boolean;
  manual: boolean;
}

export interface ManualPlace {
  lat: number;
  lng: number;
  name: string;
  home: boolean;
  at: number;
}

export interface PlaceCache {
  key: string;
  lat: number;
  lng: number;
  name: string;
  address?: string;
  source?: string;
  at: number;
}

export interface TimeSpan {
  start: number;
  end: number;
  kind: string; // stay / move / gap
  home: boolean;
}

interface AmapStreetNumber {
  street?: string;
  number?: string;
}

interface AmapComponent {
  township?: string;
  streetNumber?: AmapStreetNumber;
}

interface AmapPoi {
  name?: string;
}

interface AmapRegeocode {
  formatted_address?: string;
  addressComponent?: AmapComponent;
  aois?: AmapPoi[];
  pois?: AmapPoi[];
}

interface AmapResp {
  status?: string;
  info?: string;
  regeocode?: AmapRegeocode;
}

interface GeocodeHit {
  name: string;
  address: string;
  source: string;
}

interface LatLng {
  lat: number;
  lng: number;
}

export interface LocDay {
  day: string;
  points: LocPoint[];
  stays: Stay[];
  distanceM: number;
  homeMs: number;
  outMs: number;
}

export interface LocStatus {
  enabled: boolean;
  permitted: boolean;
  systemOn: boolean;
  tracking: boolean;
  pointCount: number;
  lastText: string;
}

function distM(aLat: number, aLng: number, bLat: number, bLng: number): number {
  const r: number = 6371000;
  const rad: number = Math.PI / 180;
  const dLat: number = (bLat - aLat) * rad;
  const dLng: number = (bLng - aLng) * rad;
  const s: number = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
    Math.cos(aLat * rad) * Math.cos(bLat * rad) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
  return 2 * r * Math.atan2(Math.sqrt(s), Math.sqrt(1 - s));
}

function pointKey(lat: number, lng: number): string {
  return `${lat.toFixed(3)},${lng.toFixed(3)}`;
}

function cleanName(s: string): string {
  const t: string = s ? s.trim() : '';
  if (t.length <= 24) {
    return t;
  }
  return t.substring(0, 24);
}

function amapText(v: string | undefined): string {
  return typeof v === 'string' ? v.trim() : '';
}

/** 手机给的是 WGS-84，高德要 GCJ-02；境外不偏移。 */
function wgsToGcj(lat: number, lng: number): LatLng {
  if (lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271) {
    return { lat: lat, lng: lng };
  }
  const pi: number = Math.PI;
  const semiMajorAxis: number = 6378245.0;
  const eccentricitySquared: number = 0.00669342162296594323;
  const x: number = lng - 105.0;
  const y: number = lat - 35.0;
  const rootX: number = Math.sqrt(Math.abs(x));
  const wave: number = (20.0 * Math.sin(6.0 * x * pi) + 20.0 * Math.sin(2.0 * x * pi)) * 2.0 / 3.0;
  const north: number = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * rootX + wave +
    (20.0 * Math.sin(y * pi) + 40.0 * Math.sin(y / 3.0 * pi)) * 2.0 / 3.0 +
    (160.0 * Math.sin(y / 12.0 * pi) + 320.0 * Math.sin(y * pi / 30.0)) * 2.0 / 3.0;
  const east: number = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * rootX + wave +
    (20.0 * Math.sin(x * pi) + 40.0 * Math.sin(x / 3.0 * pi)) * 2.0 / 3.0 +
    (150.0 * Math.sin(x / 12.0 * pi) + 300.0 * Math.sin(x / 30.0 * pi)) * 2.0 / 3.0;
  const radLat: number = lat / 180.0 * pi;
  const latSine: number = Math.sin(radLat);
  const scale: number = 1 - eccentricitySquared * latSine * latSine;
  const meridian: number = (semiMajorAxis * (1 - eccentricitySquared)) / (scale * Math.sqrt(scale));
  const parallel: number = semiMajorAxis / Math.sqrt(scale) * Math.cos(radLat);
  return {
    lat: lat + north * 180.0 / (meridian * pi),
    lng: lng + east * 180.0 / (parallel * pi),
  };
}

/** 对齐原版 Places.parseAmap：区域/POI 名优先，其次门牌，再次街道/镇，最后完整地址。 */
function parseAmap(body: string): GeocodeHit {
  const result: AmapResp = JSON.parse(body) as AmapResp;
  if (result.status !== '1' || !result.regeocode) {
    throw new Error(`高德：${result.info ? result.info : '查询失败'}`);
  }
  const rg: AmapRegeocode = result.regeocode;
  const address: string = amapText(rg.formatted_address);
  let neighborhood: string = '';
  if (rg.aois && rg.aois.length > 0) {
    neighborhood = amapText(rg.aois[0].name);
  }
  if (neighborhood === '' && rg.pois && rg.pois.length > 0) {
    neighborhood = amapText(rg.pois[0].name);
  }
  const component: AmapComponent | undefined = rg.addressComponent;
  const door: AmapStreetNumber | undefined = component ? component.streetNumber : undefined;
  const doorName: string = `${door ? amapText(door.street) : ''}${door ? amapText(door.number) : ''}`;
  const district: string = component ? amapText(component.township) : '';
  const label: string = neighborhood !== '' ? neighborhood :
    (doorName !== '' ? doorName : (district !== '' ? district : address));
  if (label === '') {
    throw new Error('高德：没有返回地名');
  }
  return { name: cleanName(label), address: address, source: '高德' };
}

export class LocationStore {
  private static dir: string = '';
  private static dayCache: LocDay | undefined = undefined;
  private static cacheDay: string = '';
  private static manual: ManualPlace[] = [];
  private static names: PlaceCache[] = [];
  private static namesLoaded: boolean = false;
  private static permAt: number = 0;
  private static permOk: boolean = false;
  private static amapLoaded: boolean = false;
  private static amapKey: string = '';
  private static amapBase: string = 'https://restapi.amap.com/v3/geocode/regeo';

  static configure(ctx: common.Context): void {
    if (LocationStore.dir !== `${ctx.filesDir}/location`) {
      LocationStore.dir = `${ctx.filesDir}/location`;
      LocationStore.dayCache = undefined;
      LocationStore.cacheDay = '';
      LocationStore.namesLoaded = false;
    }
    if (!fileIo.accessSync(LocationStore.dir)) {
      fileIo.mkdirSync(LocationStore.dir);
    }
  }

  static today(): string {
    return dayKey(Date.now());
  }

  static dayOf(ms: number): string {
    return dayKey(ms);
  }

  static shiftDay(day: string, delta: number): string {
    const p: string[] = day.split('-');
    const d: Date = new Date(Number(p[0]), Number(p[1]) - 1, Number(p[2]));
    d.setDate(d.getDate() + delta);
    return dayKey(d.getTime());
  }

  static isEnabled(): boolean {
    return AppFlags.locationOn;
  }

  /** 通知常驻首页：位置开关/采集状态变了，需要同步长时任务的录音(+定位)模式。 */
  static notifyChanged(): void {
    try {
      const old: number | undefined = AppStorage.get<number>('locationSeq');
      AppStorage.setOrCreate<number>('locationSeq', (old === undefined ? 0 : old) + 1);
    } catch (e) {
      log('location_notify_error', `${e}`);
    }
  }

  static hasPermission(force: boolean = false): boolean {
    const now: number = Date.now();
    if (!force && LocationStore.permAt > 0 && now - LocationStore.permAt < 30000) {
      return LocationStore.permOk;
    }
    try {
      const mgr: abilityAccessCtrl.AtManager = abilityAccessCtrl.createAtManager();
      const info = bundleManager.getBundleInfoForSelfSync(bundleManager.BundleFlag.GET_BUNDLE_INFO_WITH_APPLICATION);
      const token: number = info.appInfo.accessTokenId;
      const coarse: boolean = mgr.checkAccessTokenSync(token, 'ohos.permission.APPROXIMATELY_LOCATION') ===
        abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
      const fine: boolean = mgr.checkAccessTokenSync(token, 'ohos.permission.LOCATION') ===
        abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED;
      LocationStore.permOk = coarse || fine;
    } catch (e) {
      LocationStore.permOk = false;
    }
    LocationStore.permAt = now;
    return LocationStore.permOk;
  }

  /**
   * 拉起定位授权。鸿蒙弹窗由系统出选项，App 不能指定“仅使用期间允许”；
   * 这里只负责申请两个位置权限：若系统连弹窗都没弹（dialogShownResults 全 false），
   * 再用 requestPermissionOnSetting 拉起系统半模态权限设置让用户改为“仅使用期间允许”。
   */
  static async requestPermission(ctx: common.UIAbilityContext): Promise<boolean> {
    const permissions: Permissions[] = [
      'ohos.permission.APPROXIMATELY_LOCATION',
      'ohos.permission.LOCATION',
    ];
    try {
      const mgr: abilityAccessCtrl.AtManager = abilityAccessCtrl.createAtManager();
      const result = await mgr.requestPermissionsFromUser(ctx, permissions);
      let granted: boolean = false;
      for (let i = 0; i < result.authResults.length; i++) {
        if (result.authResults[i] === 0) {
          granted = true;
        }
      }
      let dialogShown: boolean = true;
      if (result.dialogShownResults) {
        dialogShown = false;
        for (let i = 0; i < result.dialogShownResults.length; i++) {
          if (result.dialogShownResults[i]) {
            dialogShown = true;
          }
        }
      }
      if (!granted && !dialogShown) {
        try {
          const states: abilityAccessCtrl.GrantStatus[] = await mgr.requestPermissionOnSetting(ctx, permissions);
          for (let i = 0; i < states.length; i++) {
            if (states[i] === abilityAccessCtrl.GrantStatus.PERMISSION_GRANTED) {
              granted = true;
            }
          }
          log('location_perm_setting', granted ? 'granted' : 'denied');
        } catch (e2) {
          const err2 = e2 as BusinessError;
          log('location_perm_setting_error', `${err2.code}:${err2.message}`);
        }
      }
      LocationStore.permAt = 0;
      log('location_perm', granted ? 'granted' : 'denied');
      return granted;
    } catch (e) {
      const err = e as BusinessError;
      log('location_perm_error', `${err.code}:${err.message}`);
      return false;
    }
  }

  static systemOn(): boolean {
    try {
      return geoLocationManager.isLocationEnabled();
    } catch (e) {
      return false;
    }
  }

  static status(): LocStatus {
    const day: LocDay = LocationStore.loadDayCache(LocationStore.today());
    let lastText: string = '还没有定位点';
    if (day.points.length > 0) {
      const p: LocPoint = day.points[day.points.length - 1];
      lastText = `${clock(p.t)} · ${LocationStore.nameAt(p.lat, p.lng)}`;
    }
    return {
      enabled: AppFlags.locationOn,
      permitted: LocationStore.hasPermission(),
      systemOn: LocationStore.systemOn(),
      tracking: LocationTracker.isActive(),
      pointCount: day.points.length,
      lastText: lastText,
    };
  }

  static loadDay(ctx: common.Context, day: string): LocDay {
    LocationStore.configure(ctx);
    return LocationStore.loadDayCache(day);
  }

  static invalidate(): void {
    LocationStore.dayCache = undefined;
    LocationStore.cacheDay = '';
  }

  private static pathOf(day: string): string {
    return `${LocationStore.dir}/points-${day}.json`;
  }

  private static loadDayCache(day: string): LocDay {
    if (LocationStore.cacheDay === day && LocationStore.dayCache) {
      return LocationStore.dayCache as LocDay;
    }
    let pts: LocPoint[] = [];
    try {
      const p: string = LocationStore.pathOf(day);
      if (LocationStore.dir !== '' && fileIo.accessSync(p)) {
        const raw: string = readText(p);
        if (raw.trim() !== '') {
          pts = JSON.parse(raw) as LocPoint[];
        }
      }
    } catch (e) {
      const err = e as BusinessError;
      log('location_read_error', `${day}:${err.code}`);
    }
    const d: LocDay = LocationStore.buildDay(day, pts);
    LocationStore.dayCache = d;
    LocationStore.cacheDay = day;
    return d;
  }

  static addPoint(ctx: common.Context, lat: number, lng: number, acc: number, at: number): boolean {
    LocationStore.configure(ctx);
    if (!AppFlags.locationOn || lat === 0 || lng === 0 || acc > MAX_ACCURACY_M) {
      return false;
    }
    const day: string = dayKey(at);
    const d: LocDay = LocationStore.loadDayCache(day);
    const pts: LocPoint[] = d.points;
    if (pts.length > 0) {
      const last: LocPoint = pts[pts.length - 1];
      const gap: number = at - last.t;
      const moved: number = distM(last.lat, last.lng, lat, lng);
      // 同一分钟、没走出上一次精度范围、精度也没变好：重复点。
      if (gap >= 0 && gap < 60000 && moved <= Math.max(acc, last.acc) && acc >= last.acc - 3) {
        return false;
      }
      // 时钟回拨或异常旧点不写。
      if (gap < -60000) {
        return false;
      }
    }
    pts.push({ t: at, lat: lat, lng: lng, acc: acc });
    pts.sort((a: LocPoint, b: LocPoint) => a.t - b.t);
    try {
      writeText(LocationStore.pathOf(day), JSON.stringify(pts));
    } catch (e) {
      const err = e as BusinessError;
      log('location_write_error', `${day}:${err.code}`);
      return false;
    }
    LocationStore.dayCache = LocationStore.buildDay(day, pts);
    LocationStore.cacheDay = day;
    // 日志不写坐标，只记日期与定位精度，避免系统日志留存行踪。
    log('location_point', `${day}:acc=${Math.round(acc)}`);
    return true;
  }

  static clearDay(ctx: common.Context, day: string): void {
    LocationStore.configure(ctx);
    try {
      const p: string = LocationStore.pathOf(day);
      if (fileIo.accessSync(p)) {
        fileIo.unlinkSync(p);
      }
    } catch (e) {
      const err = e as BusinessError;
      log('location_clear_error', `${err.code}`);
    }
    LocationStore.dayCache = undefined;
    LocationStore.cacheDay = '';
  }

  /** 当天时间轴：停留按“家/外出”着色，点与点之间是路上，超过 20 分钟算没有记录。 */
  static timeline(day: string, d: LocDay, now: number): TimeSpan[] {
    const p: string[] = day.split('-');
    const from: number = new Date(Number(p[0]), Number(p[1]) - 1, Number(p[2]), 0, 0, 0).getTime();
    const dayEnd: number = from + 24 * 60 * 60 * 1000;
    const to: number = day === LocationStore.today() ? Math.min(now, dayEnd) : dayEnd;
    const out: TimeSpan[] = [];
    if (to <= from) {
      return out;
    }
    const append = (start: number, end: number, kind: string, home: boolean): void => {
      const a: number = Math.max(from, start);
      const b: number = Math.min(to, end);
      if (b <= a) {
        return;
      }
      if (out.length > 0) {
        const last: TimeSpan = out[out.length - 1];
        if (last.end === a && last.kind === kind && last.home === home) {
          last.end = b;
          return;
        }
      }
      out.push({ start: a, end: b, kind: kind, home: home });
    };
    const pts: LocPoint[] = d.points;
    if (pts.length === 0) {
      append(from, to, 'gap', false);
      return out;
    }
    append(from, pts[0].t, 'gap', false);
    for (let i = 0; i + 1 < pts.length; i++) {
      const a: number = pts[i].t;
      const b: number = pts[i + 1].t;
      if (b <= a) {
        continue;
      }
      if (b - a > GAP_MS) {
        append(a, b, 'gap', false);
        continue;
      }
      const mid: number = (a + b) / 2;
      let hit: Stay | undefined = undefined;
      for (let j = 0; j < d.stays.length; j++) {
        if (mid >= d.stays[j].start && mid <= d.stays[j].end) {
          hit = d.stays[j];
          break;
        }
      }
      append(a, b, hit ? 'stay' : 'move', hit ? hit.home : false);
    }
    const last: number = pts[pts.length - 1].t;
    append(last, to, to - last > GAP_MS ? 'gap' : 'move', false);
    return out;
  }

  private static buildDay(day: string, points: LocPoint[]): LocDay {
    const sorted: LocPoint[] = [];
    for (let i = 0; i < points.length; i++) {
      sorted.push(points[i]);
    }
    sorted.sort((a: LocPoint, b: LocPoint) => a.t - b.t);
    const stays: Stay[] = LocationStore.detectStays(sorted);
    let distance: number = 0;
    for (let i = 1; i < sorted.length; i++) {
      const gap: number = sorted[i].t - sorted[i - 1].t;
      if (gap <= GAP_MS) {
        distance += distM(sorted[i - 1].lat, sorted[i - 1].lng, sorted[i].lat, sorted[i].lng);
      }
    }
    // 家：手动标家优先；否则夜间 22:00–06:00 停留最久且 >=1 小时。
    let manualHome: ManualPlace | undefined = undefined;
    const mps: ManualPlace[] = LocationStore.manualPlaces();
    for (let i = 0; i < mps.length; i++) {
      if (mps[i].home) {
        manualHome = mps[i];
        break;
      }
    }
    let homeLat: number = 0;
    let homeLng: number = 0;
    let hasHome: boolean = false;
    if (manualHome) {
      homeLat = manualHome.lat;
      homeLng = manualHome.lng;
      hasHome = true;
    } else {
      let best: Stay | undefined = undefined;
      for (let i = 0; i < stays.length; i++) {
        const s: Stay = stays[i];
        if (s.end - s.start < HOME_MIN_MS) {
          continue;
        }
        const h: number = new Date(s.start).getHours();
        const night: boolean = h >= 22 || h < 6;
        if (!night) {
          continue;
        }
        if (!best || (s.end - s.start) > (best.end - best.start)) {
          best = s;
        }
      }
      if (best) {
        homeLat = best.lat;
        homeLng = best.lng;
        hasHome = true;
      }
    }
    let homeMs: number = 0;
    let outMs: number = 0;
    for (let i = 0; i < stays.length; i++) {
      const s: Stay = stays[i];
      const isHome: boolean = hasHome && distM(s.lat, s.lng, homeLat, homeLng) <= STAY_RADIUS_M;
      s.home = isHome;
      s.name = LocationStore.nameAt(s.lat, s.lng);
      s.manual = LocationStore.manualNameAt(s.lat, s.lng) !== '';
      if (isHome) {
        homeMs += s.end - s.start;
      } else {
        outMs += s.end - s.start;
      }
    }
    return {
      day: day,
      points: sorted,
      stays: stays,
      distanceM: distance,
      homeMs: homeMs,
      outMs: outMs,
    };
  }

  private static detectStays(points: LocPoint[]): Stay[] {
    const out: Stay[] = [];
    let i: number = 0;
    while (i < points.length) {
      const anchor: LocPoint = points[i];
      let j: number = i + 1;
      let sumLat: number = anchor.lat;
      let sumLng: number = anchor.lng;
      let n: number = 1;
      while (j < points.length) {
        if (points[j].t - points[j - 1].t > GAP_MS) {
          break;
        }
        const cLat: number = sumLat / n;
        const cLng: number = sumLng / n;
        if (distM(cLat, cLng, points[j].lat, points[j].lng) > STAY_RADIUS_M) {
          break;
        }
        sumLat += points[j].lat;
        sumLng += points[j].lng;
        n++;
        j++;
      }
      const start: number = anchor.t;
      const end: number = points[j - 1].t;
      if (end - start >= STAY_MIN_MS) {
        out.push({
          start: start,
          end: end,
          lat: sumLat / n,
          lng: sumLng / n,
          name: '',
          home: false,
          manual: false,
        });
        i = j;
      } else {
        // 没形成停留：从下一个点继续找，避免把移动中的点整段跳过。
        i++;
      }
    }
    // 同一地点被短暂离开切成两段时合并（间隔 <=20 分钟、150m 内）。
    const merged: Stay[] = [];
    for (let k = 0; k < out.length; k++) {
      const s: Stay = out[k];
      if (merged.length > 0) {
        const p: Stay = merged[merged.length - 1];
        if (s.start - p.end <= GAP_MS && distM(p.lat, p.lng, s.lat, s.lng) <= STAY_RADIUS_M) {
          p.end = s.end;
          p.lat = (p.lat + s.lat) / 2;
          p.lng = (p.lng + s.lng) / 2;
          continue;
        }
      }
      merged.push(s);
    }
    return merged;
  }

  private static manualPath(): string {
    return `${LocationStore.dir}/manual_places.json`;
  }

  private static namesPath(): string {
    return `${LocationStore.dir}/place_cache.json`;
  }

  private static manualPlaces(): ManualPlace[] {
    if (LocationStore.dir === '') {
      return [];
    }
    try {
      const p: string = LocationStore.manualPath();
      if (fileIo.accessSync(p)) {
        LocationStore.manual = JSON.parse(readText(p)) as ManualPlace[];
      }
    } catch (e) {
      LocationStore.manual = [];
    }
    return LocationStore.manual;
  }

  static manualNameAt(lat: number, lng: number): string {
    const ps: ManualPlace[] = LocationStore.manualPlaces();
    let best: ManualPlace | undefined = undefined;
    let bestD: number = NAME_NEAR_M;
    for (let i = 0; i < ps.length; i++) {
      const d: number = distM(lat, lng, ps[i].lat, ps[i].lng);
      if (d <= bestD) {
        best = ps[i];
        bestD = d;
      }
    }
    return best ? best.name : '';
  }

  static manualHomeAt(lat: number, lng: number): boolean {
    const ps: ManualPlace[] = LocationStore.manualPlaces();
    for (let i = 0; i < ps.length; i++) {
      if (ps[i].home && distM(lat, lng, ps[i].lat, ps[i].lng) <= NAME_NEAR_M) {
        return true;
      }
    }
    return false;
  }

  private static loadNames(): void {
    if (LocationStore.namesLoaded || LocationStore.dir === '') {
      return;
    }
    LocationStore.namesLoaded = true;
    try {
      const p: string = LocationStore.namesPath();
      if (fileIo.accessSync(p)) {
        const parsed: Object | null = JSON.parse(readText(p)) as Object | null;
        const out: PlaceCache[] = [];
        if (Array.isArray(parsed)) {
          const arr: PlaceCache[] = parsed as PlaceCache[];
          for (let i = 0; i < arr.length; i++) {
            const c: PlaceCache = arr[i];
            if (c && c.name !== undefined && c.name !== '') {
              out.push(c);
            }
          }
        } else if (parsed !== null) {
          // 兼容原版导入的旧 place_cache.json（对象映射）；新格式统一写数组。
          const rec: Record<string, PlaceCache> = parsed as Record<string, PlaceCache>;
          const keys: string[] = Object.keys(rec);
          for (let i = 0; i < keys.length; i++) {
            const c: PlaceCache = rec[keys[i]];
            if (c && c.name !== undefined && c.name !== '') {
              out.push(c);
            }
          }
        }
        LocationStore.names = out;
      }
    } catch (e) {
      LocationStore.names = [];
    }
  }

  private static saveNames(): void {
    try {
      writeText(LocationStore.namesPath(), JSON.stringify(LocationStore.names));
    } catch (e) {
      const err = e as BusinessError;
      log('location_name_save_error', `${err.code}`);
    }
  }

  static nameAt(lat: number, lng: number): string {
    const m: string = LocationStore.manualNameAt(lat, lng);
    if (m !== '') {
      return m;
    }
    LocationStore.loadNames();
    let best: PlaceCache | undefined = undefined;
    let bestD: number = NAME_NEAR_M;
    for (let i = 0; i < LocationStore.names.length; i++) {
      const c: PlaceCache = LocationStore.names[i];
      if (c.key === pointKey(lat, lng)) {
        return c.name;
      }
      const d: number = distM(lat, lng, c.lat, c.lng);
      if (d <= bestD) {
        best = c;
        bestD = d;
      }
    }
    return best ? best.name : '';
  }

  static saveManual(ctx: common.Context, lat: number, lng: number, name: string, home: boolean): void {
    LocationStore.configure(ctx);
    const ps: ManualPlace[] = LocationStore.manualPlaces();
    const next: ManualPlace[] = [];
    for (let i = 0; i < ps.length; i++) {
      if (distM(lat, lng, ps[i].lat, ps[i].lng) > NAME_NEAR_M) {
        next.push(ps[i]);
      } else if (ps[i].home && !home) {
        next.push({ lat: ps[i].lat, lng: ps[i].lng, name: ps[i].name, home: false, at: ps[i].at });
      }
    }
    if (home) {
      for (let i = 0; i < next.length; i++) {
        next[i].home = false;
      }
    }
    next.push({ lat: lat, lng: lng, name: cleanName(name), home: home, at: Date.now() });
    LocationStore.manual = next;
    try {
      writeText(LocationStore.manualPath(), JSON.stringify(next));
    } catch (e) {
      const err = e as BusinessError;
      log('location_manual_save_error', `${err.code}`);
    }
    LocationStore.dayCache = undefined;
    LocationStore.cacheDay = '';
    log('location_manual', `${cleanName(name)}:${home ? 1 : 0}`);
  }

  static clearManual(ctx: common.Context, lat: number, lng: number): void {
    LocationStore.configure(ctx);
    const ps: ManualPlace[] = LocationStore.manualPlaces();
    const next: ManualPlace[] = [];
    for (let i = 0; i < ps.length; i++) {
      if (distM(lat, lng, ps[i].lat, ps[i].lng) > NAME_NEAR_M) {
        next.push(ps[i]);
      }
    }
    LocationStore.manual = next;
    try {
      writeText(LocationStore.manualPath(), JSON.stringify(next));
    } catch (e) {
      log('location_manual_clear_error', `${e}`);
    }
    LocationStore.dayCache = undefined;
    LocationStore.cacheDay = '';
  }

  /** 高德 Web 服务 Key 从本机私有密钥读取；只驻留内存，不写日志、不回显。 */
  private static ensureAmap(ctx: common.Context): void {
    if (LocationStore.amapLoaded) {
      return;
    }
    LocationStore.amapLoaded = true;
    try {
      const cfg: AmapLocal = LocalSecrets.load(ctx).amap;
      LocationStore.amapKey = cfg.webKey !== '' ? cfg.webKey.trim() : '';
      if (cfg.baseUrl !== '' && cfg.baseUrl.trim() !== '') {
        LocationStore.amapBase = cfg.baseUrl.trim();
      }
      log('location_amap_key', LocationStore.amapKey !== '' ? 1 : 0);
    } catch (e) {
      log('location_amap_key_error', `${e}`);
    }
  }

  /** 设置页保存/清空高德 Key 后重新读取。 */
  static reloadAmap(): void {
    LocationStore.amapLoaded = false;
    LocationStore.amapKey = '';
  }

  static hasAmapKey(ctx: common.Context): boolean {
    LocationStore.ensureAmap(ctx);
    return LocationStore.amapKey !== '';
  }

  private static async amapGeocode(key: string, base: string, lat: number, lng: number): Promise<GeocodeHit> {
    const g: LatLng = wgsToGcj(lat, lng);
    const url: string = `${base}?key=${encodeURIComponent(key)}&location=${g.lng.toFixed(6)},${g.lat.toFixed(6)}` +
      '&extensions=all&radius=200&roadlevel=0';
    const req = http.createHttp();
    try {
      const resp = await req.request(url, {
        method: http.RequestMethod.GET,
        connectTimeout: 8000,
        readTimeout: 12000,
        expectDataType: http.HttpDataType.STRING,
      });
      const raw: string = typeof resp.result === 'string' ? resp.result as string : '';
      if (resp.responseCode !== 200) {
        throw new Error(`HTTP ${resp.responseCode}`);
      }
      return parseAmap(raw);
    } finally {
      req.destroy();
    }
  }

  /** 系统逆地理兜底：高德没配或请求失败时仍能出地名。 */
  private static async systemGeocode(lat: number, lng: number): Promise<GeocodeHit | undefined> {
    const list: geoLocationManager.GeoAddress[] = await geoLocationManager.getAddressesFromLocation({
      latitude: lat,
      longitude: lng,
      maxItems: 1,
      locale: 'zh',
    });
    if (!list || list.length === 0) {
      return undefined;
    }
    const a: geoLocationManager.GeoAddress = list[0];
    const parts: string[] = [];
    const add = (v: string | undefined): void => {
      if (v && v.trim() !== '') {
        const t: string = v.trim();
        if (!parts.includes(t)) {
          parts.push(t);
        }
      }
    };
    add(a.placeName);
    if (parts.length === 0) {
      add(a.premises);
    }
    if (parts.length === 0) {
      add(a.roadName);
    }
    if (parts.length === 0) {
      add(a.subLocality);
    }
    if (parts.length === 0) {
      add(a.locality);
    }
    if (parts.length === 0) {
      add(a.administrativeArea);
    }
    if (parts.length === 0 && a.descriptions && a.descriptions.length > 0) {
      add(a.descriptions[0]);
    }
    const name: string = cleanName(parts.join(' '));
    if (name === '') {
      return undefined;
    }
    return { name: name, address: name, source: '系统' };
  }

  /** 逆地理编码一个点：优先高德 Web 服务，失败回落系统；写缓存。页面和后台都调用。 */
  static async geocode(ctx: common.Context, lat: number, lng: number): Promise<string> {
    LocationStore.configure(ctx);
    if (!AppFlags.locationLookup) {
      return '';
    }
    const key: string = pointKey(lat, lng);
    LocationStore.loadNames();
    for (let i = 0; i < LocationStore.names.length; i++) {
      if (LocationStore.names[i].key === key && LocationStore.names[i].name !== '') {
        return LocationStore.names[i].name;
      }
    }
    let hit: GeocodeHit | undefined = undefined;
    LocationStore.ensureAmap(ctx);
    if (LocationStore.amapKey !== '') {
      try {
        hit = await LocationStore.amapGeocode(LocationStore.amapKey, LocationStore.amapBase, lat, lng);
      } catch (e) {
        log('location_amap_error', `${key}:${e}`);
      }
    }
    if (!hit) {
      try {
        hit = await LocationStore.systemGeocode(lat, lng);
      } catch (e) {
        const err = e as BusinessError;
        log('location_geocode_error', `${key}:${err.code}`);
        return '';
      }
    }
    if (!hit || hit.name === '') {
      return '';
    }
    let replaced: boolean = false;
    for (let i = 0; i < LocationStore.names.length; i++) {
      if (LocationStore.names[i].key === key) {
        LocationStore.names[i].name = hit.name;
        LocationStore.names[i].address = hit.address;
        LocationStore.names[i].source = hit.source;
        LocationStore.names[i].at = Date.now();
        replaced = true;
        break;
      }
    }
    if (!replaced) {
      LocationStore.names.push({
        key: key, lat: lat, lng: lng, name: hit.name, address: hit.address, source: hit.source, at: Date.now(),
      });
    }
    LocationStore.saveNames();
    log('location_geocode', `${key}:${hit.source}:${hit.name}`);
    return hit.name;
  }

  /** 交付自检：验证高德 Key 已加载，并用一个真实坐标跑一次逆地理。 */
  static async debugAmap(ctx: common.Context): Promise<string> {
    const name: string = await LocationStore.geocode(ctx, 22.1039051, 113.1946521);
    log('location_amap_selftest', name === '' ? '(空)' : name);
    return name;
  }

  /** 给某天所有还没地名的停留补名；每次最多 12 个，避免打开页面卡住。 */
  static async hydrateDay(ctx: common.Context, day: string): Promise<number> {
    const d: LocDay = LocationStore.loadDay(ctx, day);
    let n: number = 0;
    for (let i = 0; i < d.stays.length && n < 12; i++) {
      const s: Stay = d.stays[i];
      if (LocationStore.manualNameAt(s.lat, s.lng) !== '') {
        continue;
      }
      if (LocationStore.nameAt(s.lat, s.lng) !== '') {
        continue;
      }
      await LocationStore.geocode(ctx, s.lat, s.lng);
      n++;
    }
    if (n > 0) {
      LocationStore.dayCache = undefined;
      LocationStore.cacheDay = '';
    }
    return n;
  }

  /** 时段内重叠最长的停留点；没有权限/没开/不足时长 1/3 时返回 undefined。 */
  static stayDuring(ctx: common.Context, startMs: number, endMs: number): Stay | undefined {
    if (!AppFlags.locationOn || !AppFlags.includeSituation || endMs <= startMs) {
      return undefined;
    }
    if (!LocationStore.hasPermission() || !LocationStore.systemOn()) {
      return undefined;
    }
    LocationStore.configure(ctx);
    const day: string = dayKey(startMs);
    const d: LocDay = LocationStore.loadDayCache(day);
    let best: Stay | undefined = undefined;
    let bestOverlap: number = 0;
    for (let i = 0; i < d.stays.length; i++) {
      const s: Stay = d.stays[i];
      const a: number = Math.max(startMs, s.start);
      const b: number = Math.min(endMs, s.end);
      if (b > a && b - a > bestOverlap) {
        best = s;
        bestOverlap = b - a;
      }
    }
    if (!best || bestOverlap < (endMs - startMs) / 3) {
      return undefined;
    }
    return best;
  }

  /** 整理用：查询时段内重叠最长的停留；不足时长的 1/3 或没有名字返回空。 */
  static placeDuring(ctx: common.Context, startMs: number, endMs: number): string {
    const best: Stay | undefined = LocationStore.stayDuring(ctx, startMs, endMs);
    if (!best) {
      return '';
    }
    const name: string = LocationStore.nameAt(best.lat, best.lng);
    if (name !== '') {
      return name;
    }
    return '';
  }

  /**
   * 事件卡上的一行（对齐原版 `PlaceAt.label()`）：在家 / 在某某；没有停留点返回空。
   * 原版是先查停留点再判是不是家，鸿蒙这边「家」是用户在足迹页亲手标的坐标，同一个口径。
   */
  static placeLabelDuring(ctx: common.Context, startMs: number, endMs: number): string {
    const best: Stay | undefined = LocationStore.stayDuring(ctx, startMs, endMs);
    if (!best) {
      return '';
    }
    const name: string = LocationStore.nameAt(best.lat, best.lng);
    if (LocationStore.manualHomeAt(best.lat, best.lng)) {
      return '在家';
    }
    return name !== '' ? `在${name}` : '';
  }

  /** 交付自检：用合成停留验证“整理时按段/按地点变化插情境行”。 */
  static debugSituation(ctx: common.Context, day: string): string {
    const p: string[] = day.split('-');
    const y: number = Number(p[0]);
    const m: number = Number(p[1]) - 1;
    const d: number = Number(p[2]);
    const at = (h: number, min: number): number => new Date(y, m, d, h, min, 0).getTime();
    const rows: string[] = [];
    const slots: number[] = [at(8, 5), at(9, 40), at(11, 30)];
    for (let i = 0; i < slots.length; i++) {
      const place: string = LocationStore.placeDuring(ctx, slots[i], slots[i] + 5 * 60 * 1000);
      rows.push(`${clock(slots[i])}=${place === '' ? '(空)' : place}`);
    }
    const out: string = rows.join(' / ');
    log('location_selftest', out);
    return out;
  }
}

/** 位置采集器：跟随录音/常驻采集启动，进程存活期间每 5 分钟落一个点。 */
export class LocationTracker {
  private static ctx: common.Context | undefined = undefined;
  private static active: boolean = false;
  private static callback: ((loc: geoLocationManager.Location) => void) | undefined = undefined;
  private static timer: number = -1;
  private static lastAt: number = 0;
  private static lastGeoAt: number = 0;
  private static lastGeoLat: number = 0;
  private static lastGeoLng: number = 0;

  static isActive(): boolean {
    return LocationTracker.active;
  }

  static async start(ctx: common.Context): Promise<boolean> {
    if (!AppFlags.locationOn) {
      return false;
    }
    if (LocationTracker.active) {
      return true;
    }
    if (!LocationStore.hasPermission()) {
      log('location_track_no_perm', 1);
      return false;
    }
    if (!LocationStore.systemOn()) {
      log('location_track_system_off', 1);
      return false;
    }
    LocationStore.configure(ctx);
    LocationTracker.ctx = ctx;
    const cb = (loc: geoLocationManager.Location): void => {
      LocationTracker.accept(loc);
    };
    try {
      const req: geoLocationManager.ContinuousLocationRequest = {
        interval: 300,
        locationScenario: geoLocationManager.PowerConsumptionScenario.LOW_POWER_CONSUMPTION,
      };
      geoLocationManager.on('locationChange', req, cb);
      LocationTracker.callback = cb;
      LocationTracker.active = true;
      log('location_track_start', 1);
      LocationStore.notifyChanged();
    } catch (e) {
      const err = e as BusinessError;
      log('location_track_error', `${err.code}:${err.message}`);
      return false;
    }
    // 连续定位首点可能很慢，先主动取一次当前点。
    LocationTracker.once();
    LocationTracker.timer = setInterval(() => {
      // 回调长时间没来（系统省电策略）时主动补一个点，保证每 5 分钟附近有记录。
      if (Date.now() - LocationTracker.lastAt > INTERVAL_MS + 90000) {
        LocationTracker.once();
      }
    }, 60000);
    return true;
  }

  static stop(): void {
    const wasActive: boolean = LocationTracker.active;
    if (LocationTracker.timer !== -1) {
      clearInterval(LocationTracker.timer);
      LocationTracker.timer = -1;
    }
    if (LocationTracker.active) {
      try {
        if (LocationTracker.callback) {
          geoLocationManager.off('locationChange', LocationTracker.callback);
        } else {
          geoLocationManager.off('locationChange');
        }
      } catch (e) {
        log('location_off_error', `${e}`);
      }
    }
    LocationTracker.active = false;
    LocationTracker.callback = undefined;
    log('location_track_stop', 1);
    if (wasActive) {
      LocationStore.notifyChanged();
    }
  }

  private static once(): void {
    try {
      geoLocationManager.getCurrentLocation().then((loc: geoLocationManager.Location) => {
        LocationTracker.accept(loc);
      }).catch((e: BusinessError) => {
        log('location_once_error', `${e.code}`);
      });
    } catch (e) {
      log('location_once_throw', `${e}`);
    }
  }

  private static accept(loc: geoLocationManager.Location): void {
    if (!LocationTracker.ctx) {
      return;
    }
    const t: number = loc.timeStamp > 0 ? loc.timeStamp : Date.now();
    LocationTracker.lastAt = Date.now();
    const ok: boolean = LocationStore.addPoint(LocationTracker.ctx, loc.latitude, loc.longitude,
      loc.accuracy, t);
    if (!ok) {
      return;
    }
    if (!AppFlags.locationLookup) {
      return;
    }
    const now: number = Date.now();
    const moved: number = LocationTracker.lastGeoLat === 0 ? 999999 :
      distM(LocationTracker.lastGeoLat, LocationTracker.lastGeoLng, loc.latitude, loc.longitude);
    if (LocationTracker.lastGeoAt === 0 || now - LocationTracker.lastGeoAt > 30 * 60 * 1000 || moved > 300) {
      LocationTracker.lastGeoAt = now;
      LocationTracker.lastGeoLat = loc.latitude;
      LocationTracker.lastGeoLng = loc.longitude;
      LocationStore.geocode(LocationTracker.ctx, loc.latitude, loc.longitude).catch((e: Error) => {
        log('location_bg_geo_error', e.message);
      });
    }
  }
}
