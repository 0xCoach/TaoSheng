/**
 * 批次 D1：备份范围的唯一事实源。
 *
 * 旧实现把备份硬编码成 transcripts/digest/location 三个平铺目录，导致待办、寻物、
 * 星标、声纹、睡眠、播放、提示词、设置等用户数据全部漏备。这里改成第一性口径：
 *
 *   递归收集 filesDir 下的用户数据，减去“明确可再生 / 属于备份自身 / 体积大的原件”，
 *   再对“凭据类文件”加一道加密门。新业务模块默认被备份覆盖，不再需要逐个登记目录。
 *
 * 三条安全规则：
 * 1. 路径必须是 filesDir 内的相对路径，拒绝绝对路径、盘符、`..` 穿越、空字节（恢复侧同样调用）。
 * 2. 备份产物自身、临时恢复目录、音频/媒体原件、运行水位与日志不进包。
 * 3. push_email.json / providers.json 可能含授权码或模型 Key：只有设置了备份口令、
 *    整包走 AES 加密（.zip.enc）时才收集；明文包一律排除。备份口令本身不通过 settings 导出。
 *
 * 注意：segments/ 整个目录按“音频原件”排除，但段索引 segments/index.jsonl 由 Backup
 * 每次扫描后显式合成进包，因此这里的目录排除不会让段索引丢失。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { preferences } from '@kit.ArkData';
import { STORE_NAME } from './Settings';

/** 清单范围版本：写入 manifest.scope；旧包无此字段按 legacy 三目录解析。 */
export const BACKUP_SCOPE_VERSION: string = 'all-files-v2';
export const SETTINGS_EXPORT_NAME: string = 'settings.json';

/** filesDir 下的一级排除目录（备份产物、暂存、导出、崩溃/用量等）。 */
const EXCLUDE_TOP_DIRS: Set<string> = new Set<string>([
  'segments',                // 音频 wav 原件；仅保留合成的 index.jsonl
  'backups',                 // 备份 zip / index.jsonl / delta base.json
  'backup-staging',          // 全量打包暂存
  'backup-delta-staging',    // 增量打包暂存
  'export',                  // 用户导出的音频/文档成品
  'crash',                   // 崩溃记录
  'usage',                   // 用量统计
  'cache',                   // 缓存（若有）
  'tmp-inspect',             // 备份包预览解压目录
  'before-restore',          // 恢复前强制快照与恢复事务 journal（回滚源，不能再被打进常规包）
  'env-sound',               // #240 环境声模型缓存（rawfile 解出约 27MB 的 onnx/csv，可重建）；env-sound.json 设置与 env_sounds.jsonl 记录仍在根目录正常备份
  'om',                      // #251 NPU OM 缓存（rawfile 解出约 895MB 的 7 个 chunk，可重建）；误收会把自动备份拖成 2GB 同步拷贝+哈希，主线程冻结 8s 被系统杀
  'om128',                   // #262 #259 新增的 T128 短帧桶 OM 缓存（约 916MB，可重建）：漏排除后 23:00 自动备份同步拷贝+哈希把主线程卡死 ≥6s，被系统 THREAD_BLOCK 杀掉并循环重启
  'speaker-model',           // #253 声纹 campplus 模型缓存（rawfile 解出 28MB，可重建）；不随备份走
  'ms',                      // NPU 调优期遗留的 MindSpore/探针模型（约 1.2GB，代码已不再引用，可删除）
  'sleep-model',             // #240 睡眠环境音 rawfile 缓存（约 26MB，可重建）
]);

/** 任意层级按文件名排除的运行态/水位/日志文件（可重建或不应跨机覆盖）。 */
const EXCLUDE_FILES: Set<string> = new Set<string>([
  'redo_snapshot.json',
  'rejudge_progress.json',
  'probe.json',
  'llm_budget.json',
  'push_log.json',
  'search_history.json',
  'restore-journal.json',
  'backup-restore-pending',
  'backup-restore-done',
  'backup-restore-failed',
  // #238 本机私有密钥：永不进备份/导出（明文、加密都不带），避免随包或换机携带给其他用户。
  'local_secrets.json',
  'secrets.json',
  // 环境音标注模型 rawfile 落沙箱缓存（约 26MB，可重建；不进备份）
  'b8-env-model.int8.onnx',
  'b8-env-labels.csv',
]);

/** 按后缀排除：日志/临时/数据库 wal，以及所有音频媒体原件（体积与版权口径，音频不进备份）。 */
const EXCLUDE_SUFFIX: string[] = [
  '.log', '.tmp', '.download', '.part', '.wal', '.shm',
  '.wav', '.m4a', '.mp3', '.aac', '.pcm', '.opus', '.ogg',
];

/** 凭据类文件：明文包排除，加密包才纳入。 */
const SENSITIVE_FILES: Set<string> = new Set<string>([
  'push_email.json',
  'providers.json',
  // 本机私有凭据（永不进鸿蒙导出包）；显式恢复原版包且未勾选整文件覆盖时按下项合并，保护本机已有非空密钥。
  'local_secrets.json',
]);

/** 导出非密设置时必须剔除的键：备份口令不能和包放在一起（否则加密形同虚设）。 */
const SETTINGS_DROP_KEYS: Set<string> = new Set<string>([
  'backupPassphrase',
]);

export class BackupScope {
  /** 归一化为 `/` 分隔的相对路径（不去掉 `..`，交由 isSafeRelPath 判定拒绝）。 */
  static normalize(rel: string): string {
    return `${rel}`.split('\\').join('/');
  }

  /**
   * 只接受 filesDir 内的相对路径：非空、非绝对路径/盘符、无空字节、无 `..` 段、无空路径段。
   * 备份生成与恢复解压两侧都必须调用，防 zip-slip。
   */
  static isSafeRelPath(rel: string): boolean {
    if (rel === undefined || rel === null) {
      return false;
    }
    const raw: string = `${rel}`;
    if (raw === '') {
      return false;
    }
    if (raw.indexOf('\0') >= 0) {
      return false;
    }
    if (raw.startsWith('/') || raw.startsWith('\\')) {
      return false;
    }
    if (/^[A-Za-z]:[\\/]/.test(raw)) {
      return false;
    }
    const s: string = BackupScope.normalize(raw);
    const parts: string[] = s.split('/');
    for (let i = 0; i < parts.length; i++) {
      const p: string = parts[i];
      if (p === '' || p === '.' || p === '..') {
        // 空段（重复斜杠/结尾斜杠）、当前目录、父目录一律不接受为包内文件路径。
        return false;
      }
    }
    return true;
  }

  private static baseName(rel: string): string {
    const s: string = BackupScope.normalize(rel);
    const slash: number = s.lastIndexOf('/');
    return slash >= 0 ? s.substring(slash + 1) : s;
  }

  /** 目录或文件是否命中排除规则。目录按首段（含 tmp-* 临时恢复目录）判定。 */
  static isExcluded(rel: string): boolean {
    const s: string = BackupScope.normalize(rel);
    if (s === '') {
      return true;
    }
    const first: string = s.split('/')[0];
    // om<数字> 一律视为 NPU OM 模型桶缓存（om / om128 / 以后可能再加的 om256…），
    // 新增模型桶时不必再记得改这里：#262 教训是漏一个目录就让自动备份把主线程卡死。
    if (EXCLUDE_TOP_DIRS.has(first) || first.startsWith('tmp-') || /^om\d+$/.test(first)) {
      return true;
    }
    const base: string = BackupScope.baseName(s);
    if (EXCLUDE_FILES.has(base)) {
      return true;
    }
    const lower: string = base.toLowerCase();
    for (let i = 0; i < EXCLUDE_SUFFIX.length; i++) {
      if (lower.endsWith(EXCLUDE_SUFFIX[i])) {
        return true;
      }
    }
    return false;
  }

  static isSensitive(rel: string): boolean {
    return SENSITIVE_FILES.has(BackupScope.baseName(rel));
  }

  /**
   * 综合判定一个文件是否进包。
   * @param encrypted 本次产物是否为口令加密包（AppFlags.backupPassphrase 非空）。
   */
  static shouldCollect(rel: string, encrypted: boolean): boolean {
    if (!BackupScope.isSafeRelPath(rel)) {
      return false;
    }
    if (BackupScope.isExcluded(rel)) {
      return false;
    }
    if (!encrypted && BackupScope.isSensitive(rel)) {
      return false;
    }
    return true;
  }

  /**
   * 递归列出 filesDir 下所有应收集文件的相对路径（已过安全/排除/敏感门）。
   * 目录命中排除规则时整棵跳过（不会进入 segments/backups 等大目录）。
   */
  static listRelFiles(filesDir: string, encrypted: boolean): string[] {
    const out: string[] = [];
    BackupScope.walk(filesDir, '', encrypted, out);
    return out;
  }

  private static walk(absDir: string, relDir: string, encrypted: boolean, out: string[]): void {
    let names: string[] = [];
    try {
      names = fileIo.listFileSync(absDir);
    } catch (e) {
      // 目录不可读（权限/竞态删除）时跳过该子树，不影响其余文件备份。
      return;
    }
    for (let i = 0; i < names.length; i++) {
      const n: string = names[i];
      const abs: string = `${absDir}/${n}`;
      const rel: string = relDir === '' ? n : `${relDir}/${n}`;
      let isDir: boolean = false;
      try {
        isDir = fileIo.statSync(abs).isDirectory();
      } catch (e) {
        continue;
      }
      if (isDir) {
        if (BackupScope.isExcluded(rel)) {
          continue;
        }
        BackupScope.walk(abs, rel, encrypted, out);
      } else if (BackupScope.shouldCollect(rel, encrypted)) {
        out.push(rel);
      }
    }
  }

  /**
   * 导出非密设置为 settings.json 文本。
   * 只保留 string/number/boolean 基础类型；删除 backupPassphrase 等禁带键。
   * 整理水位（autoDigestLast* 等）此处保留为快照值，恢复应用时由恢复侧重置；
   * lastBackupAt 则由恢复侧按来源包 createdAt 回填（见 RestorePending.importSettings）。
   */
  static exportSettingsJson(ctx: common.Context): string {
    const prefs: preferences.Preferences =
      preferences.getPreferencesSync(ctx, { name: STORE_NAME });
    const all: Record<string, Object> = prefs.getAllSync() as Record<string, Object>;
    const out: Record<string, Object> = {};
    const keys: string[] = Object.keys(all);
    for (let i = 0; i < keys.length; i++) {
      const k: string = keys[i];
      if (SETTINGS_DROP_KEYS.has(k)) {
        continue;
      }
      const v: Object = all[k];
      const t: string = typeof v;
      if (t === 'string' || t === 'number' || t === 'boolean') {
        out[k] = v;
      }
    }
    const doc: SettingsExportDoc = {
      app: 'taosheng-harmony',
      kind: 'settings',
      scope: BACKUP_SCOPE_VERSION,
      exportedAt: Date.now(),
      prefs: out,
    };
    return JSON.stringify(doc);
  }

  /** 备份包 README 文案：明确范围、音频口径、凭据是否在内。 */
  static readmeText(encrypted: boolean, hasSecrets: boolean, incremental: boolean): string {
    const kind: string = incremental ? '增量' : '全量';
    let secretLine: string = '';
    if (encrypted && hasSecrets) {
      secretLine = '\n- 本包已用备份口令加密，并包含邮箱授权码、自定义模型配置等凭据；请妥善保管口令与包体。';
    } else if (!encrypted) {
      secretLine = '\n- 未设置备份口令（明文包）：邮箱授权码与自定义模型 Key 不包含在包内，恢复后需重新填写。';
    } else {
      secretLine = '\n- 本包已用备份口令加密。';
    }
    secretLine += '\n- 本机私有密钥（自建转写、豆包方舟、高德、坚果云）只存本机，不进任何备份与设置导出；换机或重装后需重新填写。';
    return `# 涛声鸿蒙${kind}备份\n\n` +
      '包含转写原文、每日整理、位置、待办、寻物、星标与标记、声纹人物元数据、睡眠与播放记录、' +
      '提示词、热词、推送订阅、保留策略与应用设置等用户数据。\n' +
      '音频/录音原件、备份包自身、临时恢复目录、运行日志与可重建水位不包含在内；' +
      'segments/index.jsonl 为音频段索引（音频本身不备份）。' +
      secretLine + '\n';
  }
}

interface SettingsExportDoc {
  app: string;
  kind: string;
  scope: string;
  exportedAt: number;
  prefs: Record<string, Object>;
}
