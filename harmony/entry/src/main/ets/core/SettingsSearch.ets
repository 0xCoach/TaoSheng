/**
 * #201 设置内搜索（对齐原版 settingsearch/SettingsSearchContract + DefaultSettingsSearch）。
 *
 * 纯索引 + 纯评分，不碰任何设置值；点击导航由 SettingsPage 执行。
 * 与原版差异：原版每个页内选项带 anchor 做页内滚动高亮，鸿蒙二级页是单文件条件渲染、
 * 暂无统一锚点滚动，本版只落到“所属页/真实子页”，anchor 定位留待后续（见遗留清单）。
 *
 * 铁律：每条索引的 page 必须是 SettingsPage 真实存在的二级页键，route 必须是真实页面，
 * 不允许索引打不开的功能（原版有而鸿蒙未迁移的 ScreenTime/Skills/Credits/Update 等一律不建）。
 */

export interface SettingsEntry {
  /** 设置项名称（页名或页内具体项名）。 */
  title: string;
  /** 副标题：所属一级分组/页面，如“推送通道”。 */
  group: string;
  /** SettingsPage 内部二级页键（this.page）；走 router 的条目为 ''。 */
  page: string;
  /** router 子页 url（如 pages/QuietPage）；内部页为 ''。 */
  route: string;
  /** router params.goTab；无此参数为 -1。 */
  tab: number;
  /** 口语/同义词，空格分隔的词在构造时拆成数组。 */
  keywords: string[];
}

interface ScoredEntry {
  score: number;
  index: number;
  entry: SettingsEntry;
}

/** 内部二级页条目。words 为空格分隔的搜索词。 */
function inPage(title: string, group: string, page: string, words: string): SettingsEntry {
  return { title, group, page, route: '', tab: -1, keywords: words.split(' ') };
}

/** router 独立子页条目。 */
function toRoute(title: string, group: string, route: string, words: string, tab: number = -1): SettingsEntry {
  return { title, group, page: '', route, tab, keywords: words.split(' ') };
}

/**
 * 索引顺序即“页面行在前、页内常用项随后”，同分时保留该顺序（对齐原版 SettingsIndex）。
 * 新增条目前先确认 SettingsPage 里确有对应控件/入口。
 */
export const SETTINGS_ENTRIES: SettingsEntry[] = [
  // ---------------- 记录 ----------------
  inPage('录音管理', '记录', 'capture', '录音 麦克风 收音 录音设置 启动即录 暂停 停录 档位 线程'),
  inPage('启动即录', '录音管理', 'capture', '自动开始 打开就录 自启 开机录音'),
  inPage('快捷暂停时长', '录音管理', 'capture', '暂停多久 半小时 30分钟 到点恢复 自动恢复'),
  inPage('停录时段', '录音管理', 'capture', '免打扰 勿扰 安静时段 不录 睡觉 午休 定时停录 到点恢复 停录规则'),
  inPage('录音存放', '录音管理', 'capture', '保留天数 清理 原声 存储 占用 自动清理 数据与存储'),
  inPage('原声保留时长', '录音管理', 'capture', '原声 保留几天 重点一直保留 清除 清理 占用 录音存放'),
  inPage('录音包', '录音管理', 'capture', '导出 压缩包 录音包 原声 打包 audio export'),
  inPage('后台设置', '录音管理', 'capture', '麦克风权限 通知权限 后台常驻 最近任务锁定 省电 自启'),
  inPage('打点“记一下”', '录音管理', 'capture', '打点 标记 记一下 往前包含 往后包含 范围 前两分钟 后一分钟'),
  inPage('性能档位与线程', '录音管理', 'capture', '档位 线程 cpu 性能 内存 arena 省电 鸿蒙补充'),
  inPage('外放声音与回放倍速', '外放声音', 'playback', '扬声器 外放 媒体声 刷视频 照常记录 倍速 播放速度 声调'),
  inPage('环境声音', '记录', 'env', '环境音 背景声 影视声 音乐 电视 敲门 狗叫 婴儿哭声 警笛 雨声 键盘声 不转写 不整理'),
  inPage('语音转写', '记录', 'transcript', '转写 识别 听写 文字 asr 豆包 自建 sensevoice 模型 热词 说话人'),
  inPage('转写服务来源', '语音转写', 'transcript', '豆包 自建 自定义 云端 wss 通道 切换 转写方式'),
  inPage('云端转写密钥', '语音转写', 'transcript', 'apikey api key 密钥 服务地址 endpoint 模型 豆包 火山方舟 ark 本机密钥 私有'),
  inPage('转写热词与同音纠正', '语音转写', 'transcript', '热词 纠错 错字 同音 人名 术语 近音'),
  toRoute('转写标注', '记录', 'pages/LabelPage', '标注 逐句 听一句 标一句 说话人 校对 原文'),
  toRoute('会话记录', '记录', 'pages/Sessions', '会话 场次 录音 整理 回看 历史'),
  toRoute('人物声纹', '记录', 'pages/VoiceprintPage', '声纹 说话人 认人 是谁 名字 多人 重新认一遍 样本'),

  // ---------------- 整理 ----------------
  inPage('整理模型', '整理', 'model', '大模型 整理模型 服务商 密钥 定时整理 思考 间隔'),
  toRoute('模型服务商与密钥', '整理模型', 'pages/ProviderPage', 'apikey 密钥 接口 服务商 deepseek minimax 换模型 baseurl'),
  inPage('整理时机', '整理模型', 'model', '停录自动整理 定时整理 间隔 每天时间点 多久整理 停多久 说完了 最长等多久'),
  inPage('整理前先思考', '整理模型', 'model', '深度思考 reasoning 推理 思考开关'),
  inPage('我的整理规则', '整理技能', 'rules', '整理指令 整理规则 提取规则 我的规则 整理要求 提示词 prompt'),
  inPage('整理技能', '整理', 'skills', '技能 会议速记 收工打卡 每周回顾 情绪日记 课堂笔记 技能卡'),
  toRoute('指令历史版本', '整理指令', 'pages/PromptPage', 'prompt 版本 历史 提示词管理'),
  inPage('待办提醒', '整理', 'todo', '待办 提醒 开始前 提前 头一晚 强提醒 通知 到期'),
  inPage('每日回顾', '整理', 'review', '回顾 日记 总结 每天生成 晚间总结'),
  inPage('推送通道', '整理', 'push', '推送 通知 坚果云 邮件 渠道 推送时间 自动推送 每日文档'),
  inPage('邮件推送与授权码', '推送通道', 'push', '邮件 邮箱 授权码 密码 smtp 163 qq 发信 测试发送 收件 端口'),
  inPage('坚果云凭据与应用密码', '推送通道', 'backup', '坚果云 webdav 账号 应用密码 凭据 密钥 本机密钥 私有'),
  inPage('每日足迹推送', '推送通道', 'push', '足迹 位置推送 footprint 坚果云目录'),
  inPage('最近推送记录', '推送通道', 'push', '推送记录 发送历史 失败 重推'),

  // ---------------- 线索 ----------------
  inPage('位置足迹', '线索', 'location', '位置 定位 gps 轨迹 行踪 权限 地名 情境 地图 常去地点 家 公司 停留'),
  // #265 合并同类项：不再从设置搜索跳独立 LocationPage（三级页），统一落设置内二级页 location。
  inPage('位置地图', '位置足迹', 'location', '地图 轨迹 常去地点 家 公司 停留'),
  inPage('整理时带上“当时在”', '位置足迹', 'location', '情境 地点 在用 上下文 交给模型'),
  inPage('位置地名查询', '位置足迹', 'location', '地名 高德 坐标 翻译 逆地理 经纬度 离线'),
  inPage('高德地名查询密钥', '位置足迹', 'location', '高德 amap web key 密钥 apikey 本机密钥 私有'),
  inPage('夜间睡眠', '线索', 'night', '睡眠 睡觉 起床 入睡 鼾声 梦话 咳嗽 夜间 作息'),
  inPage('允许自动入睡时段', '夜间睡眠', 'night', '夜间时间段 几点开始 几点结束 熬夜 早睡 作息窗口'),
  inPage('鼾声中断提醒', '夜间睡眠', 'night', '鼾声 中断 呼吸 就医 提醒'),
  inPage('夜间并行记录', '夜间睡眠', 'night', '并行 夜间转写 日常常驻 实验开关'),
  inPage('睡眠监测', '夜间睡眠', 'night', '开始 停止 手动 睡眠 监测 自动待命 状态'),
  inPage('夜里记录', '夜间睡眠', 'night', '自动睡眠 熄屏 静置 自动开始 开关'),
  inPage('夜里记录与整晚完整识别', '夜间睡眠', 'night', '夜里记录 整晚 完整识别 充电 电量 30%'),
  inPage('午睡与睡前电量提醒', '夜间睡眠', 'night', '午睡 同屋有人 电量 低电量 记梦 个人判断 周报 推送里的夜里'),
  toRoute('睡眠报告', '夜间睡眠', 'pages/SleepPage', '周报 趋势 声音地图 给医生 睡眠历史 整夜'),

  // ---------------- 通用 / 帮助与关于 ----------------
  inPage('外观', '通用', 'home', '主题 深色 浅色 自动 跟随系统 夜间 日间 暗色 模式'),
  inPage('备份恢复', '通用', 'backup', '备份 恢复 存储 备份与存储 自动备份 备份时间 保留份数 云端'),
  inPage('坚果云 / WebDAV', '备份恢复', 'backup', '坚果云 webdav 云端 同步目录 网盘 账号 应用密码'),
  toRoute('数据与存储（备份历史/加密/恢复）', '备份恢复', 'pages/DataPage', '备份历史 加密 口令 恢复 还原 换机 导入 导出 zip'),
  inPage('高级诊断', '帮助与关于', 'advanced', '隐私 诊断 隐私与诊断 删除 这段别记 重建归档 维护 每日统计 守护记录 导出问题记录'),
  inPage('整理要求', '高级诊断', 'advanced', '提示词 整理指令 模型 整理要求'),
  inPage('每日统计', '高级诊断', 'advanced', '人声时长 录音片段 服务在跑 被关掉 已恢复 漏录 耗电'),
  inPage('守护记录', '高级诊断', 'advanced', '守护 被杀 恢复 心跳 缺口 运行记录'),
  inPage('导出问题记录', '高级诊断', 'advanced', '诊断 日志 导出 反馈 闪退 问题记录'),
  inPage('看出谁占了麦克风', '高级诊断', 'advanced', '麦克风 占用 可选设置'),
  inPage('重建待办归档', '高级诊断', 'advanced', '归档 重建 待办汇总 重新汇总'),
  inPage('删除最近录音（这段别记）', '高级诊断', 'advanced', '删除 销毁 隐私 这段别记 最近几分钟 原话'),
  toRoute('关于涛声', '帮助与关于', 'pages/AboutPage', '关于 版本 更新 变更日志 帮助'),
];

/** 去空白并转小写；中文不受大小写影响（对齐 DefaultSettingsSearch.normalize）。 */
export function normalizeQuery(text: string): string {
  return text.replace(/\s+/g, '').toLowerCase();
}

/**
 * 按相关度排序，最多 limit 条；空查询 / 非正 limit 返回空数组。
 * 分值越小越靠前：标题精确 0 < 标题前缀 1 < 标题包含 2 < 关键词精确 3 < 关键词包含 4。
 */
export function searchSettings(query: string, limit: number = 20): SettingsEntry[] {
  const needle: string = normalizeQuery(query);
  if (needle === '' || limit <= 0) {
    return [];
  }
  const scored: ScoredEntry[] = [];
  for (let i = 0; i < SETTINGS_ENTRIES.length; i++) {
    const e: SettingsEntry = SETTINGS_ENTRIES[i];
    const title: string = normalizeQuery(e.title);
    let score: number = -1;
    if (title === needle) {
      score = 0;
    } else if (title.startsWith(needle)) {
      score = 1;
    } else if (title.indexOf(needle) >= 0) {
      score = 2;
    } else {
      for (let k = 0; k < e.keywords.length; k++) {
        const kw: string = normalizeQuery(e.keywords[k]);
        if (kw === needle) {
          score = 3;
          break;
        }
        if (kw.indexOf(needle) >= 0) {
          score = 4;
          break;
        }
      }
    }
    if (score >= 0) {
      scored.push({ score: score, index: i, entry: e });
    }
  }
  scored.sort((a: ScoredEntry, b: ScoredEntry): number => {
    if (a.score !== b.score) {
      return a.score - b.score;
    }
    return a.index - b.index;
  });
  const out: SettingsEntry[] = [];
  const n: number = Math.min(limit, scored.length);
  for (let i = 0; i < n; i++) {
    out.push(scored[i].entry);
  }
  return out;
}
