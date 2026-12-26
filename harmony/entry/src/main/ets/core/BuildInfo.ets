/**
 * 版本与变更日志的单一来源。
 *
 * 关于页、诊断包、设置页脚都从这里取，避免每个地方各写一份版本号和更新说明。
 * 变更日志写进包内，没网也能看（对齐原版 AboutPage 把 README 摘要内置的做法）。
 */
import { bundleManager } from '@kit.AbilityKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

/** 一条版本变更：日期 + 内部构建号 + 一句话标题 + 用户能感知的几条改动。 */
export interface ChangeItem {
  date: string;
  build: string;
  title: string;
  points: string[];
}

/** 项目主页与更新入口；不自建下载器，检查更新只跳链接。 */
export const HOMEPAGE_URL: string = 'https://github.com/0xCoach/TaoSheng';
export const RELEASES_URL: string = 'https://github.com/0xCoach/TaoSheng/releases';

const CHANGELOG: ChangeItem[] = [
  {
    date: '2026-12-14',
    build: 'build18',
    title: '关于 / 首次引导 / 崩溃反馈',
    points: [
      '新增“关于涛声”：版本、能做什么、隐私说明、更新日志都在一页；检查更新只跳链接，不偷偷下载',
      '第一次打开先走三步引导：麦克风 → 通知与常驻 → 怎么说才准',
      '闪退会自动留记录，首页给一条提示，可一键导出诊断包发给开发',
    ],
  },
  {
    date: '2026-12-14',
    build: 'build17',
    title: '夜间报告重新组织',
    points: [
      '夜间人声、媒体音自动转写，不用再手动点“转写夜间人声”',
      '“很响的一下”保留片段，可直接播放或者导出',
      '待确认最多 3 条；报告只显示最近 3 夜，更早的收进“查看更早”',
      '摘要里“我 / 老婆 / 说不清是谁”按声纹算，不再自相矛盾',
    ],
  },
  {
    date: '2026-12-14',
    build: 'build16',
    title: '睡眠时长口径修正',
    points: [
      '熄屏后躺床上说话不再被当成梦话，入睡点按人声密度重新判',
      '正常收尾的一夜不再被标成“中断”',
      '手动开始的夜间监测，早上醒来会自动结束',
    ],
  },
  {
    date: '2026-12-13',
    build: 'build15',
    title: '模型与用量',
    points: [
      '整理模型可增删、排序、测试连通；主备顺序自动切换',
      '用量页按天看花了多少，异常调用有记录',
    ],
  },
  {
    date: '2026-12-13',
    build: 'build14',
    title: '夜间周报与医生一页',
    points: [
      '攒够三个可用夜自动出一份周报，可推到坚果云',
      '给医生的一页 PDF：时长、鼾声、咳嗽、醒来次数',
      '多夜趋势折线：最近 7 晚一眼看明白',
    ],
  },
  {
    date: '2026-12-12',
    build: 'build13',
    title: '夜间事件细分',
    points: [
      '鼾声中断、巨响、翻身、记录缺口分开记，报告里能逐条看',
      '最响的一段鼾声可切片分享；任意事件可整段导出',
    ],
  },
  {
    date: '2026-12-11',
    build: 'build12',
    title: '常驻采集与位置足迹',
    points: [
      '一路常驻麦克风，锁屏熄屏都继续录；夜间自动切到睡眠监测',
      '位置足迹：标家、查地名、看当天时间轴',
    ],
  },
];

function log(k: string, v: string): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, v);
}

export class BuildInfo {
  private static versionCache: string = '';
  private static codeCache: number = 0;
  private static nameCache: string = '';

  /** 版本名（app.json5 的 versionName）；读不到时回落占位，不抛给页面。 */
  static version(): string {
    if (BuildInfo.versionCache !== '') {
      return BuildInfo.versionCache;
    }
    try {
      const info = bundleManager.getBundleInfoForSelfSync(bundleManager.BundleFlag.GET_BUNDLE_INFO_DEFAULT);
      BuildInfo.versionCache = `${info.versionName}`;
      BuildInfo.codeCache = info.versionCode;
      BuildInfo.nameCache = `${info.name}`;
    } catch (e) {
      log('buildinfo_version_error', `${e}`);
      BuildInfo.versionCache = '未知';
    }
    return BuildInfo.versionCache;
  }

  /** 包名：诊断包里要能对上装的到底是哪一个包。 */
  static bundle(): string {
    BuildInfo.version();
    return BuildInfo.nameCache !== '' ? BuildInfo.nameCache : 'app.resound.harmony';
  }

  static versionCode(): number {
    BuildInfo.version();
    return BuildInfo.codeCache;
  }

  /** 关于页和诊断包共用的一句版本描述。 */
  static label(): string {
    return `版本 ${BuildInfo.version()}（${BuildInfo.versionCode()}）`;
  }

  /** 最新一条变更的构建号，用来在“关于”里标“当前版本”。 */
  static latestBuild(): string {
    return CHANGELOG.length > 0 ? CHANGELOG[0].build : '';
  }

  static changes(): ChangeItem[] {
    return CHANGELOG;
  }

  static changesText(limit: number): string {
    const out: string[] = [];
    const n: number = limit <= 0 ? CHANGELOG.length : Math.min(limit, CHANGELOG.length);
    for (let i = 0; i < n; i++) {
      const c: ChangeItem = CHANGELOG[i];
      out.push(`${c.date} ${c.build} · ${c.title}`);
      for (let j = 0; j < c.points.length; j++) {
        out.push(`  · ${c.points[j]}`);
      }
    }
    return out.join('\n');
  }
}
