/** 跨模块运行标志（Ability 与页面同一 ArkTS 运行时）。 */
export class Runtime {
  /**
   * 是否接受通过 Want 参数传入的内部自测钩子（--ps selftest / origflow / origclean / crashprobe 等）。
   * 公开发布默认关闭：EntryAbility 对第三方可见，若默认开启，其他应用可借调试参数触发数据替换或崩溃。
   * 只有本地开发 / 自动化验收时才在构建前临时改为 true，提交前必须还原。
   */
  static allowDebugHooks: boolean = false;
  /** 设备自测：启动参数 --ps selftest 1 时置 true，页面据此自动跑回环自测。 */
  static selftest: boolean = false;
  /** 当前会话档位（type14/15），设置页写入，AsrWorker 初始化读取；默认 15=SenseVoice（NPU 优先）。 */
  static tier: number = 15;
  /** 推理线程数。 */
  static numThreads: number = 1;
  /** 是否关闭 ORT CPU arena / mem pattern（默认 true，见 decision.md）。 */
  static arenaOff: boolean = true;
  /** 调试钩子：--ps tier N 强制切档并落盘（0=不强制）。 */
  static tierForce: number = 0;
  /** 调试钩子：--ps page sessions 直接加载会话页（空=主壳首页）。 */
  static startPage: string = '';
  /** 主壳初始页签（#194 方案 B）：0 今天 / 1 问问 / 2 记忆 / 3 待办 / 4 设置；MainShell 消费后归零。 */
  static shellTab: number = 0;
  /** 自测连播次数（默认 2，--ps loop N 覆盖）。 */
  static selftestLoop: number = 2;
  /** 调试钩子：--ps autostart 1 启动即开录（真机过夜测试用）。 */
  static autoStartForce: boolean = false;
  /** 云端 ASR 模式：true 时 worker 只跑 VAD，不加载本地识别模型（MVP 默认）。 */
  static vadOnly: boolean = true;
  /** 调试钩子：--ps keepscreen 1 时页面常亮（仅调试，正式版关闭）。 */
  static keepScreenOn: boolean = false;
  /** 调试钩子：--ps digest 1 启动后自动整理并推送当天内容。 */
  static digestOnce: boolean = false;
  /** 调试钩子：--ps backup 1 启动后自动备份并上传。 */
  static backupOnce: boolean = false;
  /** --ps daily 1：启动后立刻把「每日三件事」（备份/回顾/推送）跑一遍，用于真机验收。 */
  static dailyOnce: boolean = false;
  /** 调试钩子：--ps vptest 1 启动后扫当天人声段，打声纹 top1/top2 分数。 */
  static vpTest: boolean = false;
  /** 调试钩子：--ps vpday YYYY-MM-DD 指定 vptest 扫描日期（空=今天）。 */
  static vpTestDay: string = '';
  /** 调试钩子：--ps vpfile <绝对路径> 只对一个 WAV 跑声纹 top1/top2。 */
  static vpFile: string = '';
  /** 调试钩子：--ps vprepair 1 修正当天被误判成“老婆”的低置信度转写。 */
  static vpRepair: boolean = false;
  /** 调试钩子：--ps vprebuild 老婆 用当天人工标注重建该人的声纹模板库。 */
  static vpRebuildName: string = '';
  /** 调试钩子：--ps vprebuildday YYYY-MM-DD 重建所用日期（空=今天）。 */
  static vpRebuildDay: string = '';
  /** 调试钩子：--ps diartest 1 启动后扫当天人声段，打说话人分段与分组认人结果。 */
  static diarTest: boolean = false;
  /** 调试钩子：--ps diarfile <绝对路径> 用该 WAV 跑一遍云端转写+本机分段归属（不落盘）。 */
  static diarFile: string = '';
  /** 是否把整段 PCM 落成 audio.wav（默认关，只存人声段；--ps fullaudio 1 打开）。 */
  static fullAudio: boolean = false;
  /** 交付自检：--ps pipetest 1 时把内置中文样音灌进同一条 VAD/分段/上传链路。 */
  static pipeTest: boolean = false;
  /** 位置自检：--ps loctest 1 时用合成定位点验证停留与整理情境行。 */
  static locTest: boolean = false;
  /** 夜间自检：--ps sleepswitch 1 开录 8 秒后绕过时间/熄屏门直接走一次并行开启，验证同一路 PCM 可被睡眠消费。 */
  static sleepSwitchTest: boolean = false;
  /** 内存泄漏回归：--ps sleeptest <秒> 启动后开启夜间监测跑指定秒数（落盘前丢弃该测试场），验证 audio tagging 流无泄漏。 */
  static sleepTestSec: number = 0;
  /** 自检钩子：--ps remreset 1 把本应用的系统代理提醒全部撤掉后再重排（用于清理配额）。 */
  static remReset: boolean = false;
  /** 自检钩子：--ps caltest 1 写日程、2 撤销日程，验证写/撤日历链路。 */
  static calTestMode: string = '';
  /** 自检钩子：--ps probenow <ms> 把到点引擎的"现在"换成指定时间戳。 */
  static probeNow: number = 0;
  /** 探针注入时刻，用来做过期。 */
  static probeAt: number = 0;
  /** 自检钩子：--ps crashprobe 1 进首页 4 秒后抛一次未捕获异常，验证崩溃落盘与首页提示条（正常启动不受影响）。 */
  static crashProbe: boolean = false;
  /** 自检钩子：--ps origtest <zip绝对路径> --ps origpass <口令> 只做原版备份→鸿蒙数据转换并把报告写到 export/origtest_report.json，不改现网数据。 */
  static origTestPath: string = '';
  static origTestPass: string = '';
  /** 真机端到端自检钩子：--ps origflow <url|路径> --ps origpass <口令> [--ps origreplace 1]。 */
  static origFlowPath: string = '';
  static origFlowPass: string = '';
  static origFlowReplace: boolean = false;
  static origFlowInspectOnly: boolean = false;
  static origClean: boolean = false;
  /** 桌面小组件点「加待办」拉起 App 时带的落页标记（memory = 待办页并展开新增）；页面消费后清空。 */
  static widgetPage: string = '';
  /**
   * 桌面卡片主按钮（暂停/恢复/开始/记一下）点下去带的动作名。
   * 为什么走 router 而不是 message：message 要靠 App 页面的 tick 去消费命令文件，
   * 而 App 退到后台几十秒后页面 timer 会被系统冻结，命令一直没人取，卡面就永远不变
   * （2026-12-17 用户现场：点了暂停图标停在 ▶）。router 会真的把 App 拉起来执行。
   */
  static widgetAct: string = '';
  /** 事件详情点“问问”带入的问题；AskView 激活时消费一次并自动发送（对齐原版 ask.askAbout）。 */
  static askPrefill: string = '';
  /** #247 转写队列控制回调（Record 持有内存 pending 队列，设置页通过它触发同一条真实链路）。 */
  static asrHook: ((action: string) => void) | null = null;
  /** #247 手动「现在转写 / 重试」一次性跳过定时与 WiFi 门控。 */
  static asrForceRunOnce: boolean = false;
  /** #247 设置页/首页读取的转写运行态镜像（由 Record 在 pumpUploads 中维护）。 */
  static asrRunning: boolean = false;
  static asrStatusText: string = '';
  static asrLastErr: string = '';
  static asrRunDone: number = 0;
  static asrRunTotal: number = 0;
  /** recent successful cloud transcription timestamp; 0 = unknown. */
  static asrLastDoneAt: number = 0;
  /** #247 专题页联动：设置页点「开始培训专题 ›」时置为 Training，专题页取走并打开开始弹层。 */
  static topicStartKind: string = '';
  /** #248 长时任务被系统挂起后重建失败；Record 看门狗据此清掉本地 longTaskOn 并重试。 */
  static bgTaskLost: boolean = false;
  /** #250 调试钩子：--ps localtest <solo_clean|dialogue|noisy|b5-a1|pipe> 跑随包样音的本地离线识别并写 local_test_result.json。 */
  static localTest: string = '';
  /** #250 调试钩子：--ps localtier 14|15 只覆盖本次本地测试档位，不改设置。 */
  static localTier: number = 0;
  /** #250 调试钩子：--ps locallang auto|zh|yue|en|ja|ko 只覆盖本次本地测试语言，不改设置。 */
  static localLang: string = '';
  /** #256 调试钩子：--ps npuflags f16,extreme,par 覆盖本次 NPU 加载选项（f16=允许FP16推理；extreme=性能模式；par=并行加载 7 段 OM），空=默认。 */
  static npuFlags: string = '';
}


