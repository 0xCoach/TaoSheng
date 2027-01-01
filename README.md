<div align="center">

<a href="https://testflight.apple.com/join/q9xMS3Mg"><img src="docs/media/testflight-zh.png" alt="在 TestFlight 加入涛声 iPhone 版测试" height="56"></a>

**涛声 iPhone 版开放测试**，需要 iOS 26 或更高版本

<sub>受 iOS 系统权限限制，iPhone 版的功能无法与安卓版完全一致；<br>但也有自己的特色，比如快捷指令、灵动岛、锁屏卡片和控制中心。</sub>

<img src="docs/media/cover.jpg" alt="涛声 TaoSheng" width="720">

# 涛声 TaoSheng

**替你听，替你记，替你想。**

一部安卓手机就够：全天收音 → 自动转写 → 认出谁在说 → AI 整理成待办、约定和记忆。<br>
不用买硬件，不用注册账号，数据只在你自己手机里。

🌐 官网：[www.taosheng.app](https://www.taosheng.app)，感谢 [@feitian124](https://github.com/feitian124) 帮忙制作，后续如考虑国际化或可能调整。

[![License: FSL-1.1-MIT](https://img.shields.io/badge/License-FSL--1.1--MIT-orange.svg)](LICENSE.md)
![Platform](https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)
![On-device](https://img.shields.io/badge/声纹%20%2F%20人声检测-本机运行-F07B2E)
[![Stars](https://img.shields.io/github/stars/0xCoach/TaoSheng?style=social)](https://github.com/0xCoach/TaoSheng/stargazers)

[![下载 APK](https://img.shields.io/badge/下载安装包-v0.10.2-F07B2E?style=for-the-badge&logo=android&logoColor=white)](https://github.com/0xCoach/TaoSheng/releases/download/v0.10.2/TaoSheng-v0.10.2-arm64.apk)

**安卓 0.10.2 · 改进收音恢复和文档同步**<br>环境音图标按声音出现的时间关联事件。文件夹保留历史每日文档，ima 长文支持分篇续传。[查看更新说明](https://github.com/0xCoach/TaoSheng/releases/tag/v0.10.2)

简体中文 | [English](README_EN.md)

</div>

---

## 🎬 一分半看懂涛声

<div align="center">

<a href="docs/media/taosheng-film.mp4"><img src="docs/media/preview.gif" alt="涛声宣传片预览" width="720"></a>

👉 **[点这里看完整宣传片（1 分 45 秒，带配乐）](docs/media/taosheng-film.mp4)**

</div>

## 💡 为什么做涛声

每天你说了几千句话，还记得几句？

- 开会时答应的事，转头就忘；
- 朋友随口说的电话号码、约好的时间，过两天想不起来；
- 灵感说过好几次，从来没记下来。

市面上的方案要么得买录音硬件（Omi、各种 AI 吊坠、录音卡片），要么把你的声音全部传到别人的服务器上。

**涛声的思路很简单：手机本来就随身，麦克风本来就在。** 让它安安静静地在后台听，有人说话才录；隔一阵子统一转成文字，认出是谁说的，再交给大模型整理成一件件事。你需要时，打字问一句就能找回来，答案附着原话出处。

## 🧵 你和 AI 录音吊坠，只差一根绳子

<div align="center">
<img src="docs/media/string-pendant.jpg" alt="录音吊坠 ≈ 拴上绳子的蓝牙耳机" width="720">
</div>

市面上的 AI 录音卡、录音吊坠，拆开来看就是**一个蓝牙麦克风 + 一块电池**。

涛声能把手机麦克风或者任何蓝牙收音设备当作音源。所以拿根绳子把蓝牙耳机挂在脖子上，你就有了一个 AI 录音吊坠：硬件钱省了，数据也还在你自己手机里。

<sub>蓝牙耳机走的是通话通道，音质比手机麦克风略差，安静环境够用；耳机没电或断开时，涛声会自动切回手机麦克风。</sub>

---

## ✨ 核心亮点

### 🎙️ 24 小时全场景记录（从白天说话到夜里梦话）

**📱 不用买硬件，全音源与通话全收**

- 手机麦克风开箱即用；领夹麦、蓝牙耳机、大疆 Mic 插拔自动切换
- 放视频时自动让出蓝牙麦、不抢声音，改用手机麦接着录
- 兼容 Omi、ADeus ESP32-C3、安克／飞书录音豆 D3200 等专用设备（试用）
- 自动收录手机通话录音，认出对方和时间；不读通讯录，号码不发给任何模型

**🗣️ 离线转写 + 本机声纹认人**

- 正式安装包内置 SenseVoice。支持六款骁龙的 QNN 加速，部分麒麟设备可自动试用 HiAI，不兼容时回退 CPU。
- 在小米 14 Pro 上，用同一批 87 段短句对照，预热后从提交录音到返回文字的耗时中位数从 769 毫秒降至 584 毫秒。[查看测试方法和结果](docs/任务卡/QNN短句-交付说明.md)
- 也支持豆包云端（普通 API，或火山方舟 Agent Plan 套餐的专属 Key）、阿里百炼千问（自带说话人区分）和自定义 OpenAI 兼容接口，可逐句看时间和说话人、点一下回听
- 识别错的原话长按就能直接改，标“已修正”，需要时一键重新整理
- 本机声纹自动区分“我”和熟人，长按原话选一次“是谁说的”就能学会
- 支持热词纠错和声纹样本管理

**🌙 夜间睡眠：自动记睡眠、鼾声与梦话**

- 手机放床头，睡着自动开始；早上解锁、拔线或关闹钟自动结束，支持午睡、夜班和白天补觉
- 整夜声音地图标出鼾声、咳嗽和梦话；梦话直接转成文字，点一下回听，滑动纠偏越用越准
- 双指或双击放大到 5 秒一格，长按看几点几分、有多响，一键跳到当晚最响的那一下
- 鼾声中断可以回听，人工确认是不是
- 睡前打标签对比效果；按 7 / 30 / 90 天生成带图表的“给医生的一页”PDF（仅供参考，不是医疗检查）

**🔊 环境声音：知道当时周围在发生什么**

- 本机识别音乐、键盘声、雨、宠物、流水、家电、脚步、闹钟、附近车流 9 类环境，声音不出手机
- 还会记下婴儿哭声、敲门、狗叫、警笛这些特别的声音，只记录、不打扰
- 纯音乐、纯环境声的片段自动跳过不转写，省时也省钱；疑似电视剧、电影的外放单独标出
- 事件卡片和回顾里显示当时的环境；整理时也可以参考地点和环境音（默认关闭）

**🧭 足迹 + 屏幕时间 + 外放，拼出“一天的线索”**

- 自动记录每天去过哪里（足迹）、用了哪些 App（屏幕时间色带）
- 手机外放听的、看的节目标为“外放”，不会当成你说的话
- 每天凌晨把去过哪、和谁说了话、用了什么、睡得怎样，定稿成“一天的线索”，写在推送文档开头，换时区也不乱

### 🧠 AI 整理、待办与随时反查

**✅ 自动摘待办 + 日历视图 + 闹钟级强提醒**

- 原话里答应的事自动变成待办，说一句“发了”就自动完成
- 通知栏、长按桌面图标或小组件，随口说一句就能加待办
- 待办有周 / 月日历视图，过期的一键改到今天
- 一键加到手机日历；可设锁屏整屏的闹钟式强提醒

**🔍 AI 问问 + 全局搜索，每条答案附原话**

- 直接问“上周在公司答应老王什么了”“充电宝借给谁了”“下午在刷什么”
- 睡眠、足迹、屏幕使用、电量、人物、通话录音也能问；问“这周都做了什么”会给出清单和统计
- 可按人物、地点和时间反查，每条答案都能点回出处；资料不够时自动补查
- 放大镜跨所有日期搜原话、事件、待办、寻物、专题和回顾
- 反复提到的灵感自动合并计数

**📌 专题录音、随时打点与自动回顾**

- 会议、培训、通话·访谈、口播稿一键开始；支持预约、暂停和事后补选
- 边开边整理：每 10 分钟一块，录完就整理，会后很快出纪要；哪块变了只重做那一块，认不出参会人也能出纪要
- 轻点首页星星标记此刻，长按查看今日标记。回放时可以标记播放位置，长按原话也能标记。若要把整件事列为重点，在时间线上左滑事件即可。
- 每天 / 每周自动生成回顾和任务卡

### 🔒 隐私优先，后台够稳够省电

**🛡️ 数据 100% 留在你手里**

- 不用注册账号，没有官方服务器；密钥存在系统安全区
- 定位、屏幕时间、睡眠录音和通话号码只存在本机
- 原录音默认 3 天后自动删（可设 1～365 天，标星的保留）；睡眠录音没确认的 7 天删、确认过的 90 天删
- “删除最近 N 分钟”“这段别记”一键彻底抹掉，屏幕时间一起清理

**🔋 只录人声，实测耗电约 0.5%/小时**

- Silero VAD 本机人声检测，安静时不录
- 前台服务守护，按设定间隔（15～720 分钟）自查整理
- 提供华为、荣耀、鸿蒙（含卓易通）专属保活引导
- 本地转写被系统打断后自动接着转，长录音不用从头来

**🔀 模型自由 + 主备自动容灾**

- 内置 DeepSeek、豆包、通义、Kimi、智谱等十多家服务商，可查余额、低额提醒
- 支持自定义请求头（内置 OpenCode Go）和局域网自建模型，全链路可以完全本地运行
- 配置多个模型时，主模型断网、宕机或欠费，自动无缝切到备用
- 慢模型、思考模型也能整理完：边生成边接收、显示已收到多少字，太久没动静自动把一批切小，并按模型记住每批多大合适

### 🤖 为极客和 AI Agent 而生

**🔗 智能体链接：一段提示词，让你的智能体读懂你的记忆**

- 在“官方服务”里复制提示词发给智能体，连接状态以页面提示为准
- 记录在手机上加密后发出，官方只负责转送，看不到内容，也不保存
- 时间范围、原话、位置、睡眠、屏幕时间都能自己选，随时断开

**📤 一键“复制给智能体” + 10 种通道增量推送**

- “一天的线索”、原话和整理结果（Markdown + JSON）可增量推送到 10 种通道
- 按你设的间隔合并推送，没有变化时不连云端
- 在同步文件夹点一下“复制给智能体”，粘贴给 Claude Code、Codex 等，它就能只读你的个人记忆库
- 删掉网盘应用密码，随时收回权限
- 录音可长期保留：推到网盘或手机文件夹（SD 卡、U 盘），没推上去的到期也不删，每天附一份逐字稿；推出去的文件由你自己管理

**🧩 技能随你定义 & 加密增量备份**

- 会议速记、收工打卡、每周回顾、情绪日记开箱即用；写一份 JSON + 提示词就能自建技能
- 备份到坚果云、WebDAV（Nextcloud、群晖等）或 S3 兼容存储（阿里云、腾讯云、R2 等）
- 口令加密，保留 3 / 7 / 30 天版本
- 换手机时，连设置和密钥一键恢复

<details>
<summary><b>📦 展开查看全部实用细节与效率体验（聊天语音、外部导入、回放导出、小组件等）</b></summary>

**📥 多来源录入与精细控制**

- **记录聊天中的语音输入（可选）**：用输入法语音输入时，同时记下聊天上下文，分得清哪句是你、哪句是对方；截图只在内存里识字，识完就丢
- **外部录音自动导入**：从其他 App“分享到涛声”，或监听指定文件夹（原文件不动、不重复，可选只收新的 / 近 7 天 / 近 30 天 / 全部）
- **导入按类型出纪要**：按会议、培训、通话·访谈、普通四类自动转写并出纪要；转写失败会写清原因、可以重试，删除导入只删涛声里的副本和结果
- **外放与停录**：外放的声音默认照常转写整理并标明出处，可改为只转写或不记，也能按 App 单独设置（比如短视频不记）；可设夜间等自动停录时段

**⏯️ 回放、时间轴与导出**

- **歌词式回放**：支持倍速和逐句点听
- **多格式导出**：多段录音合成一个 M4A，连同原话和字幕导出（先试听再保存）；也可单独导出 TXT / Markdown 的摘要和待办
- **时间轴**：拖动回看，左滑标 ★ 重点，右滑删除，可批量编辑
- **一键复制**：日报周报支持全文、按模块多选或自由选字复制，保留格式和勾选状态

**⚡ 快捷交互与顺滑体验**

- **三分钟开箱向导**：先说明再要权限，后台自动准备本机模型；一键去 DeepSeek 拿密钥并自动识别剪贴板，现场说一句就能看到效果
- **桌面小组件“涛声快捷”**：直接看聆听和专题状态，一键加待办、开专题、暂停 / 恢复；专题进行中可以直接标记
- **设置搜索**：搜“耗电”“不录”直达对应选项，附体检入口
- **视觉细节**：纯黑夜间模式，适配大字体
- **App 内更新**：差异包更新，国内走魔搭镜像；新版本先在后台下载、备份好再提醒，点一下就装；离线更新日志随时回看

</details>

### 📸 界面一览

<table>
<tr>
<td width="50%"><img src="docs/media/capture.jpg" alt="全天收音"></td>
<td width="50%"><img src="docs/media/people.jpg" alt="认出谁在说"></td>
</tr>
<tr>
<td><b>🎙 全天在听，锁屏也不停</b><br>后台常驻 + 守护进程，被系统杀掉会自动拉起；只在有人说话时录，安静时不录，省电。</td>
<td><b>🧑‍🤝‍🧑 认得出谁在说</b><br>本机声纹认出“我”，也认得熟人；长按原话选“是谁说的”，指定一次就记住这个人的声音。</td>
</tr>
<tr>
<td><img src="docs/media/organize.jpg" alt="AI 整理"></td>
<td><img src="docs/media/ask.jpg" alt="问问"></td>
</tr>
<tr>
<td><b>🧠 AI 整理成一件件事</b><br>说过的话自动变成事件、待办、约定、决定和灵感，按时间排好，关键信息一眼看到。</td>
<td><b>💬 直接问，答案附原话</b><br>“上周我答应老王什么了？”——大模型带查询工具去翻你的记忆，每个结论都能点回原话。</td>
</tr>
<tr>
<td><img src="docs/media/skills.jpg" alt="技能卡片"></td>
<td><img src="docs/media/agent.jpg" alt="推给你的 Agent"></td>
</tr>
<tr>
<td><b>🃏 技能卡片，按你的方式整理</b><br>会议速记、收工打卡、每周回顾、情绪日记……每个技能就是一份提示词，可以自己写。</td>
<td><b>🤖 推给你的 Agent</b><br>每天的记忆打包成 Markdown + JSON 推出去，只推新增 / 修改 / 删除，方便你自己的 AI 再加工。</td>
</tr>
<tr>
<td><img src="docs/media/review.jpg" alt="每日回顾"></td>
<td><img src="docs/media/backup.jpg" alt="自动备份"></td>
</tr>
<tr>
<td><b>🌙 每天自动回顾</b><br>晚上 22:00 生成当天回顾：一句话总结、要紧的事、待办、值得留意、灵感和心力；周日再出一份周回顾。</td>
<td><b>☁️ 每天自动备份</b><br>增量备份到本机 + 坚果云 / WebDAV / S3，保留 3 / 7 / 30 天版本；换手机一键全部恢复，连设置和密钥都在。</td>
</tr>
</table>

### 📤 支持的推送通道

PushPlus · 企业即时通信机器人 · Server 酱 · 飞书 · 钉钉 · Telegram · 邮件 · Notion · 同步文件夹（坚果云 / WebDAV / S3，可接 Obsidian） · 自定义 Webhook

可推：每日回顾、待办提醒、新整理的事、技能卡片、每日记忆文档（含原话）；格式可选纯文本 / Markdown / JSON。

---

## 🚀 快速开始

### 准备

| 需要 | 说明 |
| --- | --- |
| 安卓手机 | Android 10 及以上，arm64 架构。开发和实测机型：小米 14 Pro（澎湃 OS 3） |
| 转写服务 | 三选一：[豆包语音](https://www.volcengine.com/product/voice-tech) API Key（或火山方舟 Agent Plan 专属 API Key）；直接用**本地转写**（首次使用时在手机上下载模型）；或自定义转写服务 |
| 大模型 | 任意 OpenAI 兼容接口的 API Key，默认 [DeepSeek](https://platform.deepseek.com/) |
| 可选 | 坚果云、WebDAV 或 S3 存储（备份）、任一推送通道 |

### 下载安装（推荐）

| 版本 | 发布日期 | 下载 | 说明 |
| --- | --- | --- | --- |
| **v0.10.2**（最新） | 2027-01-01 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.10.2/TaoSheng-v0.10.2-arm64.apk) · [魔搭国内下载](https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/TaoSheng-v0.10.2-arm64.apk) | 改进录音恢复、环境音标记和文件夹同步，ima 超长文档支持分篇续传。[详细更新日志](CHANGELOG.md#0102--2027-01-01) |
| **v0.10.1** | 2026-12-30 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.10.1/TaoSheng-v0.10.1-arm64.apk) · [魔搭国内下载](https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/TaoSheng-v0.10.1-arm64.apk) | 优化本机转写功耗和说话人区分，新增环境音图标与疑似媒体提示。[详细更新日志](CHANGELOG.md#0101--2026-12-30) |
| **v0.10.0** | 2026-12-29 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.10.0/TaoSheng-v0.10.0-arm64.apk) · [魔搭国内下载](https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/TaoSheng-v0.10.0-arm64.apk) | 本机转写性能升级。短句加速、长录音按需调度，降低内存占用，改善后台录音恢复。[详细更新日志](CHANGELOG.md#0100--2026-12-29) |
| **v0.9.7** | 2026-12-27 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.9.7/TaoSheng-v0.9.7-arm64.apk) · [魔搭国内下载](https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/TaoSheng-v0.9.7-arm64.apk) | 即时通信工具和智能体链接都可在「设置 → 官方服务」中管理，配对后可一键开启。[详细更新日志](CHANGELOG.md#097--2026-12-27) |
| **v0.9.6** | 2026-12-27 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.9.6/TaoSheng-v0.9.6-arm64.apk) · [魔搭国内下载](https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/TaoSheng-v0.9.6-arm64.apk) | 新增即时通信工具链接，降低持续转写时闪退的风险。可直接覆盖安装。[详细更新日志](CHANGELOG.md#096--2026-12-27) |
| **v0.9.5** | 2026-12-27 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.9.5/TaoSheng-v0.9.5-arm64.apk) · [魔搭国内下载](https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/TaoSheng-v0.9.5-arm64.apk) | 云端连不上时可自动用本机转写，声云 CB08 和 QS668 试用实时收音，改善录音豆重连、每日回顾时间和熄屏统计，支持补传日记。可直接覆盖安装。[详细更新日志](CHANGELOG.md#095--2026-12-27) |
| **v0.9.4** | 2026-12-26 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.9.4/TaoSheng-v0.9.4-arm64.apk) · [魔搭国内下载](https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/TaoSheng-v0.9.4-arm64.apk) | 新增“存储空间”：看各类数据占多少、存在哪里，清理缓存和不用的模型；两个人的话被认成一个人时可以逐句改开；重做默认选现在用的模型；声云录音卡丢了数据会自动重取。可直接覆盖安装。[详细更新日志](CHANGELOG.md#094--2026-12-26) |
| **v0.9.3** | 2026-12-24 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.9.3/TaoSheng-v0.9.3-arm64.apk) · [魔搭国内下载](https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/TaoSheng-v0.9.3-arm64.apk) | 录音时间不准时自动对时；点数用完会说明并给出继续使用的办法，到账后自动接着整理；重做默认用平时的模型，失败写明原因；试用支持 DayoTag、声云（SoniCloud）录音卡和 QS668。可直接覆盖安装。[详细更新日志](CHANGELOG.md#093--2026-12-24) |
| **v0.9.2** | 2026-12-24 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.9.2/TaoSheng-v0.9.2-arm64.apk) · [魔搭国内下载](https://modelscope.cn/models/OpenRecode/TaoSheng-releases/resolve/master/TaoSheng-v0.9.2-arm64.apk) | 网络通话时完全放开麦克风，挂断后自动接着录，减少对手机自带通话录音的影响；录音设备连不上会说明原因；密钥和密码可以显示出来核对；补充 OPPO、vivo 后台设置步骤。可直接覆盖安装。 [详细更新日志](CHANGELOG.md#092--2026-12-24) |
| **v0.9.1** | 2026-12-23 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.9.1/TaoSheng-v0.9.1-arm64.apk) | 手机网络连不上涛声服务时自动换路重试，并说明是不是网络拦截；恢复备份显示进度；修复停止导入后其余录音卡住；思考太长被截断时自动再试。可直接覆盖安装。[详细更新日志](CHANGELOG.md#091--2026-12-23) |
| **v0.9.0** | 2026-12-23 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.9.0/TaoSheng-v0.9.0-arm64.apk) | 新增“智能体链接”：一键复制提示词，让你的智能体读懂你的记忆，记录在手机上加密后发出；推送的录音可每 2 小时拼成一个并附逐字稿；暂停可自定义到几点恢复；整理失败直接说明原因；减少内存占用。可直接覆盖安装。[详细更新日志](CHANGELOG.md#090--2026-12-23) |
| **v0.8.14** | 2026-12-21 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.14/TaoSheng-v0.8.14-arm64.apk) | 鸿蒙手机在卓易通里导入录音，可以直接选录音文件，并说明去哪里找到手机里的录音；不再自动打开空文件夹。可直接覆盖安装。[详细更新日志](CHANGELOG.md#0814--2026-12-21) |
| **v0.8.13** | 2026-12-20 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.13/TaoSheng-v0.8.13-arm64.apk) | 新增应用内问题反馈，可附截图，回复直接显示在涛声里；修复导入录音误报“原文件不在了”，失败原因分开说明；官方服务页更简洁，兑换码可一键粘贴。可直接覆盖安装。[详细更新日志](CHANGELOG.md#0813--2026-12-20) |
| **v0.8.12** | 2026-12-18 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.12/TaoSheng-v0.8.12-arm64.apk) | 修复部分新款手机开着环境声音时后台内存持续上涨、被系统关闭（#103）；邮件和 Telegram 选“只发改了什么”时只发改动，不再重发整天（#114）；导入录音读对文件名里带毫秒和时区的时间，读不到时按导入时间算并写明（#115）。可直接覆盖安装。[详细更新日志](CHANGELOG.md#0812--2026-12-18) |
| **v0.8.11** | 2026-12-17 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.11/TaoSheng-v0.8.11-arm64.apk) | 找导入的老录音更方便：只选时间段也能列出记录，导入日期带年份并提示放到了哪天；整理中断后自己接着做；额度明细每天每类一行；停录和夜间睡眠撞上时当场提醒；自定义转写测试连接不再误报（#113）。可直接覆盖安装。 [详细更新日志](CHANGELOG.md#0811--2026-12-17) |
| **v0.8.10** | 2026-12-17 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.10/TaoSheng-v0.8.10-arm64.apk) | 导入的录音整理成一件事，不再和手机录音混在一起，可改开始时间；推送多等一会儿、断了接着写，减少失败和重复；修复兑换成功后页面点不动、午休结束后通知不更新；回顾写不出来会说明原因，看前几天也能直接整理。可直接覆盖安装。[详细更新日志](CHANGELOG.md#0810--2026-12-17) |
| **v0.8.9** | 2026-12-17 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.9/TaoSheng-v0.8.9-arm64.apk) | 专题先看重点再看章节笔记，可点回原话；首页更紧凑，专题收进“正在聆听”；声纹有进度，听几句就能认准你；零碎内容合并整理、更省点数；删除不再卡住；修复外放添加的 App 消失、改成只手动推后仍自动推送。可直接覆盖安装。[详细更新日志](CHANGELOG.md#089--2026-12-17) |
| **v0.8.8** | 2026-12-15 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.8/TaoSheng-v0.8.8-arm64.apk) | 恢复码加密记在手机里、随备份保存，换手机或重装后能转回官方服务额度；修复整理反复停在同一批，模型没有回应时自动换备用；大量历史内容推送到手机文件夹时不再占满内存。可直接覆盖安装。[详细更新日志](CHANGELOG.md#088--2026-12-15) |
| **v0.8.7** | 2026-12-13 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.7/TaoSheng-v0.8.7-arm64.apk) | 锁屏云端实时转写不再逐段唤醒后台，更省电、不易被清理，单次转写最多等 5 分钟；开启环境声音时内存占用更少；修复 ima 笔记超过一页时推送失败、文件夹分批推送漏排新内容；自动技能存卡失败后不再误判没有新内容。可直接覆盖安装。[详细更新日志](CHANGELOG.md#087--2026-12-13) |
| **v0.8.6** | 2026-12-11 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.6/TaoSheng-v0.8.6-arm64.apk) | 首页能直接看还没整理的原话，可播放、导出；待办可以一次加进手机日历；会议纪要只在真开会时出；技能和整理少做重复请求，更省额度。可直接覆盖安装。[详细更新日志](CHANGELOG.md#086--2026-12-11) |
| **v0.8.5** | 2026-12-10 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.5/TaoSheng-v0.8.5-arm64.apk) | 外放时也照常录音，首页提醒可以按 App 关；推送状态逐条保存更稳，修复 ima 报格式错误（P2-FF21）；睡眠记录更省空间；录音包可附上睡眠声音。可直接覆盖安装。[详细更新日志](CHANGELOG.md#085--2026-12-10) |
| **v0.8.4** | 2026-12-10 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.4/TaoSheng-v0.8.4-arm64.apk) | 修复“录音管理 → 录音包”一直提示没有录音、无法导出。可直接覆盖安装。[详细更新日志](CHANGELOG.md#084--2026-12-10) |
| **v0.8.3** | 2026-12-09 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.3/TaoSheng-v0.8.3-arm64.apk) | 锁屏耗电大幅降低；推送设置重做，每样内容自己定什么时候推，新增睡眠、专题、物品，ima 可写进指定笔记本；坚果云备份按额度自动续传；外放声音有独立设置页、可给任意 App 单独设置；修复部分小米手机录音偶尔退出。可直接覆盖安装。[详细更新日志](CHANGELOG.md#083--2026-12-09) |
| **v0.8.2** | 2026-12-06 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.2/TaoSheng-v0.8.2-arm64.apk) | 专题整理更稳更快、纪要按半小时分段更精简；事件里不再出现“说话人1”这类编号；本机外放的声音可以选择不录；环境声音标签更准；修复安卓 15/16 上应用内更新被“更新前备份”拦住。可直接覆盖安装。[详细更新日志](CHANGELOG.md#082--2026-12-06) |
| **v0.8.1** | 2026-12-05 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.1/TaoSheng-v0.8.1-arm64.apk) | 修复整理一直卡在“本地数据暂时无法保存”；灵感、关键信息、决定、知识提得更全，认不出是谁说的也进待确认，待办只记自己要做的事，不再自动生成备忘；坚果云备份减少请求、限流后自动续传。数据库小升级，不能直接降级。[详细更新日志](CHANGELOG.md#081--2026-12-05) |
| **v0.8.0** | 2026-12-04 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.8.0/TaoSheng-v0.8.0-arm64.apk) | 大版本更新。**问问全面重做**：睡眠、电量、足迹、屏幕使用、人物、通话等都能问，能给完整清单和统计，资料不够会自动补查，出处更可靠；**整理**更贴近原话、不再切碎，保存失败能自动恢复；**认人**更容易认出你，不再拖住转写；**推送**只发新增和有变化的日子，可只推昨天；历史再长也不变慢，备份只处理改动的日子；适配系统大字体。数据库升级，不能直接降级。[详细更新日志](CHANGELOG.md#080--2026-12-04) |
| **v0.7.3** | 2026-12-02 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.7.3/TaoSheng-v0.7.3-arm64.apk) | 我的整理规则：在官方规则上补充自己的口径；记忆里每一类内容都能删，支持多选和右滑。[详细更新日志](CHANGELOG.md#073--2026-12-02) |
| **v0.7.2** | 2026-12-01 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.7.2/TaoSheng-v0.7.2-arm64.apk) | 整理结果都能改：人名、待办、技能卡都能自己改，重复待办可合并；整理不再越切越碎；技能可设推送时段，新增课堂笔记。[详细更新日志](CHANGELOG.md#072--2026-12-01) |
| **v0.7.1** | 2026-12-01 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.7.1/TaoSheng-v0.7.1-arm64.apk) | 待办更准：“整理前先思考”改回默认打开，官方整理也先思考；新增待办去重。[详细更新日志](CHANGELOG.md#071--2026-12-01) |
| **v0.7.0** | 2026-11-30 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.7.0/TaoSheng-v0.7.0-arm64.apk) | 官方服务上线：不用自己申请密钥，也能用整理、问问和云端转写，云端转写仍默认关闭；“整理前先思考”默认关；问问回答可复制；卡片原话引用可点；推送新增腾讯 ima；停录时段不再定位更省电。数据库小升级，不能直接降级。[详细更新日志](CHANGELOG.md#070--2026-11-30) |
| **v0.6.0** | 2026-11-27 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.6.0/TaoSheng-v0.6.0-arm64.apk) | 原话页新增小时刻度和录音菜单，记忆页可直接跳到同一天的原话。继续兼容已有录音与设置。 [详细更新日志](CHANGELOG.md#060--2026-11-27) |
| **v0.5.9** | 2026-11-26 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.9/TaoSheng-v0.5.9-arm64.apk) | 豆包整段没听出字时，可选用「自定义」转写服务（如千问）再转一次，默认关闭。不改数据库。[详细更新日志](CHANGELOG.md#059--2026-11-26) |

<details>
<summary><b>📜 展开查看历史版本（v0.5.8 ～ v0.2.0）</b></summary>

| 版本 | 发布日期 | 下载 | 说明 |
| --- | --- | --- | --- |
| **v0.5.8** | 2026-11-24 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.8/TaoSheng-v0.5.8-arm64.apk) | 开始专题不再误报“没开始成功”；没起名字的专题显示整理出的标题；主模型卡住不出字时专题和整理自动换备用模型；本机识别零碎短行并成一行，NPU 模型没下完先用 CPU 转写；问题记录加专题进度。不改数据库。[详细更新日志](CHANGELOG.md#058--2026-11-24) |
| **v0.5.7** | 2026-11-23 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.7/TaoSheng-v0.5.7-arm64.apk) | 默认自动备份到 Download/TaoSheng、默认本机识别；本机识别按停顿切段，更快更省电；NPU 按芯片自动适配；“整理前先思考”默认打开；半夜看手机再睡不再算起床。不改数据库。[详细更新日志](CHANGELOG.md#057--2026-11-23) |
| **v0.5.6** | 2026-11-22 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.6/TaoSheng-v0.5.6-arm64.apk) | 录音能自动用蓝牙麦克风；夜里任意一段录音都能导出；睡前外放不再被当成梦话。不改数据库。[详细更新日志](CHANGELOG.md#056--2026-11-22) |
| **v0.5.5** | 2026-11-21 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.5/TaoSheng-v0.5.5-arm64.apk) | 不开环境音识别也能识别鼾声、模型没下好时先存后认；半夜重启后同一夜接着记；重做后点了“好”24 小时内仍能撤销。不改数据库。[详细更新日志](CHANGELOG.md#055--2026-11-21) |
| **v0.5.4** | 2026-11-21 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.4/TaoSheng-v0.5.4-arm64.apk) | 原话可以手改；专题边开边整理、长会议很快出纪要；录音可长期保留（推到网盘或手机文件夹）；新增千问转写；慢模型、思考模型也能整理完；更省电。数据库升级，不能直接降级。[详细更新日志](CHANGELOG.md#054--2026-11-21) |
| **v0.5.3** | 2026-11-19 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.3/TaoSheng-v0.5.3-arm64.apk) | 睡眠声音图可放大细看、留最响 3 段、鼾声中断可回听确认；新版本后台准备好再提醒、点一下就装；豆包可用火山方舟 Agent Plan；坚果云推送按间隔合并、备份提速；问题记录瘦身。不改数据库。[详细更新日志](CHANGELOG.md#053--2026-11-19) |
| **v0.5.2** | 2026-11-18 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.2/TaoSheng-v0.5.2-arm64.apk) | 本机备份偶尔误报“授权已失效”的修复；夜间睡眠数据进备份；坚果云被限流时自动等待重试；夜里整理好就把“昨晚”写进当天推送文档。不改数据库。[详细更新日志](CHANGELOG.md#052--2026-11-18) |
| **v0.5.1** | 2026-11-18 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.1/TaoSheng-v0.5.1-arm64.apk) | 夜间睡眠（自动起止、鼾声 / 咳嗽 / 梦话、午睡与自定义时段、给医生的一页）；通话录音自动导入；一天的线索；外放默认也转写整理、可按 App 设置；会议纪要认不出人也能出；白天耗电大幅下降；小米升级安装确认修复。数据库升级，不能直接降级。[详细更新日志](CHANGELOG.md#051--2026-11-18) |
| **v0.5.0** | 2026-11-17 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.5.0/TaoSheng-v0.5.0-arm64.apk) | 屏幕时间（录音卡用时、节奏图手机色带、事件“当时在用”、按日 / 按周详情）；外放内容不再当成你说的；随时打点；蓝牙麦放视频自动让出；自定义转写逐句时间与说话人；App 内更新日志与首页通知。数据库升级，不能直接降级。[详细更新日志](CHANGELOG.md#050--2026-11-17) |
| **v0.4.2** | 2026-11-16 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.4.2/TaoSheng-v0.4.2-arm64.apk) | 待办按日历看（周条、过期一键改到今天、待确认虚线、一周后合并）；一键加到手机日历；自定义转写慢速网络不再上传超时。[详细更新日志](CHANGELOG.md#042--2026-11-16) |
| **v0.4.1** | 2026-11-16 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.4.1/TaoSheng-v0.4.1-arm64.apk) | 本地转写被打断后接着转，改善鸿蒙长录音；搜索扩展到待办、记忆、寻物、专题、回顾、问问；同步文件夹“复制给智能体”；语音助手唤醒说明；原话页回到顶部。[详细更新日志](CHANGELOG.md#041--2026-11-16) |
| **v0.4.0** | 2026-11-16 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.4.0/TaoSheng-v0.4.0-arm64.apk) | 录音时按间隔自查整理，改善鸿蒙等手机后台不按时；首页搜索原话与事件、新版本弹窗；切换服务商立即生效；设置备份补齐；许可证改为 FSL-1.1-MIT。[详细更新日志](CHANGELOG.md#040--2026-11-16) |
| **v0.3.1** | 2026-11-14 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.3.1/TaoSheng-v0.3.1-arm64.apk) | 到点整理迟到补漏、重启恢复与失败重试；修复 D3200 关灯收音及补传生命周期；更新下载稳定性修复。鸿蒙真机待验收。[详细更新日志](CHANGELOG.md#031--2026-11-14) |
| **v0.3.0** | 2026-11-13 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.3.0/TaoSheng-v0.3.0-arm64.apk) | 首页与夜间模式焕新；语音待办与桌面小组件；专题记录管理、长会议分段续做；设置搜索与体检；减少后台开销。升级前备份，旧声云适配已移除。[详细更新日志](CHANGELOG.md#030--2026-11-13) |
| **v0.2.22** | 2026-11-11 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.22/TaoSheng-v0.2.22-arm64.apk) | 新增专题录音（会议、培训、通话、口播稿，结束后合成一件事出纪要，可暂停、预约、事后补）；问问换模型也能用（Gemini 兼容、程序先查兜底）；整理被拒收不再卡住。数据库升级，不能直接降级。[详细更新日志](CHANGELOG.md#0222--2026-11-11) |
| **v0.2.21** | 2026-11-10 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.21/TaoSheng-v0.2.21-arm64.apk) | 新增足迹，并和声音、环境音联动（事件显示当时在哪、问问按地点问）；专用录音设备接入（试用）；开箱向导三分钟上手；锁屏本地转写更省电；更新前备份提前；问题记录含大模型诊断。数据库升级，不能直接降级。[详细更新日志](CHANGELOG.md#0221--2026-11-10) |
| **v0.2.20** | 2026-11-10 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.20/TaoSheng-v0.2.20-arm64.apk) | 修复麦克风“假运行”丢录音；蓝牙录音让出话筒给输入法；备份可选 WebDAV、S3；导出可只要文字、可选 Markdown；文件夹自动导入；推送换行；自定义请求头与 OpenCode Go。[详细更新日志](CHANGELOG.md#0220--2026-11-10) |
| **v0.2.19** | 2026-11-08 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.19/TaoSheng-v0.2.19-arm64.apk) | 整理不再切碎；新增“整理前先思考”开关；多选合并几件事；重新整理显示分批进度，修复整天重新整理闪退。[详细更新日志](CHANGELOG.md#0219--2026-11-08) |
| **v0.2.18** | 2026-11-08 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.18/TaoSheng-v0.2.18-arm64.apk) | 声纹样本管理：每个人的样本能回放、删除，样本声音可一键清除；自定义转写可填写完整请求地址。[详细更新日志](CHANGELOG.md#0218--2026-11-08) |
| **v0.2.17** | 2026-11-07 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.17/TaoSheng-v0.2.17-arm64.apk) | 主模型出问题自动换备用模型；修复内容多的日子生成回顾失败（按模型容量完整发送）；修复加密备份恢复没有口令框；兼容鸿蒙等系统的本机备份文件夹授权。[详细更新日志](CHANGELOG.md#0217--2026-11-07) |
| **v0.2.16** | 2026-11-03 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.16/TaoSheng-v0.2.16-arm64.apk) | 修复七天统计长事务导致的删除延迟；轻量快照与媒体匹配优化；删除阶段提示及防重复操作。手机性能测试与实际删除复测通过。[详细更新日志](CHANGELOG.md#0216--2026-11-03) |
| **v0.2.15** | 2026-11-02 | [GitHub 安装包](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.15/TaoSheng-v0.2.15-arm64.apk) | 寻物与整理共用请求；日报周报改版；全文/模块/自由选字复制；问问追问出处修复；轻声收音与播放修复；本地识别语言选择；删除、备份稳定性改进。[详细更新日志](CHANGELOG.md#0215--2026-11-02) |
| **v0.2.14** | 2026-10-30 | [TaoSheng-v0.2.14-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.14/TaoSheng-v0.2.14-arm64.apk)（约 98 MB） | 转写提速（豆包更快、流量大降）；课堂模式与区分说话人开关；导入录音分会议/培训/通话·访谈/普通并自动出纪要；多服务商一键切换与余额提醒；待办能看原话、听原声；环境音更易识别；问问正确显示格式等 |
| **v0.2.13** | 2026-10-29 | [TaoSheng-v0.2.13-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.13/TaoSheng-v0.2.13-arm64.apk)（约 97 MB） | 录音导出（多段合成 M4A + 原话 + 字幕，先试听再保存，后台合成）；全新播放器（歌词式字幕、上一段/下一段、倍速）；今日节奏重做；时间线筛选与多选批量操作；本机转写认热词；停录时段；局域网自建模型；修复推送误报等 |
| **v0.2.12** | 2026-10-28 | [TaoSheng-v0.2.12-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.12/TaoSheng-v0.2.12-arm64.apk)（约 96 MB） | 手动/语音添加待办；像闹钟一样的强提醒（持续响铃、锁屏整屏提醒、音量键稍后/电源键停止，附设置检查清单）；整理可按时间点；模型检测逐项显示原因（如“模型不支持工具调用”） |
| **v0.2.11** | 2026-10-28 | [TaoSheng-v0.2.11-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.11/TaoSheng-v0.2.11-arm64.apk)（约 91 MB） | App 内检查更新，优先下载几 MB 的差异包，装前自动备份；语音输入每段都带上下文（快速连发、小红书等），与录音不再重复；设置新增“关于涛声” |
| **v0.2.9** | 2026-10-27 | [TaoSheng-v0.2.9-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.9/TaoSheng-v0.2.9-arm64.apk)（约 91 MB） | 后台录音 CPU 占用约降三分之二；本地转写可随说随转，转写与整理分开设置；只在系统静音时才让出麦克风并提示可能占用的应用；技能卡推送带完整内容；首次使用上手清单与一键准备本地模型；适配大字体、小屏与折叠屏；去掉 ML Kit 使用统计上报 |
| **v0.2.8** | 2026-10-27 | [TaoSheng-v0.2.8-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.8/TaoSheng-v0.2.8-arm64.apk)（约 91 MB） | 本地模型优先从魔搭国内源下载，支持断点续传、备用源切换及完整性校验；已有模型无需重下 |
| **v0.2.7** | 2026-10-27 | [TaoSheng-v0.2.7-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.7/TaoSheng-v0.2.7-arm64.apk)（约 91 MB） | 升级 ONNX Runtime 1.25.1，修复部分 Oryon 机型开始聆听时的 SIGILL 闪退 |
| **v0.2.6** | 2026-10-26 | [TaoSheng-v0.2.6-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.6/TaoSheng-v0.2.6-arm64.apk)（约 88 MB） | 首页逐步显示整理进度；长对话也能及时整理；整理时机可调；声纹标注不再全量重配；NPU 只检查一次；模型下载可重试 |
| **v0.2.1** | 2026-10-26 | [TaoSheng-v0.2.1-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.1/TaoSheng-v0.2.1-arm64.apk)（约 88 MB） | 修复外放误判；新增“外放声音时不转写”开关 |
| **v0.2.0** | 2026-10-26 | [TaoSheng-v0.2.0-arm64.apk](https://github.com/0xCoach/TaoSheng/releases/download/v0.2.0/TaoSheng-v0.2.0-arm64.apk)（约 88 MB） | 首个公开版（早期验证版） |
</details>

- 只支持 64 位安卓手机（arm64-v8a，近几年的手机基本都是），Android 10 及以上。
- 手机上直接打开下载的 apk 安装；提示“未知来源”时按提示允许即可。
- 历史版本和更新说明见 [Releases](https://github.com/0xCoach/TaoSheng/releases)。
- 最新版文件校验（SHA-256）见 [正式版附件 SHA256SUMS](https://github.com/0xCoach/TaoSheng/releases/latest/download/SHA256SUMS)。
- 正式签名证书指纹（SHA-256）：`7c11f9afc2cdfc8ba334a7bba69b005aecc609d81fcd12d01bcec2752f496b07`。只认这个签名的安装包，别处下载的改装版可能被动过手脚。

### 第一次使用（约 3 分钟）

第一次打开涛声会有开箱向导，跟着点就行：

1. **打开必要权限**。系统询问前会说明麦克风、通知和电池白名单的用途。正式安装包内置本机转写模型，首次使用时在手机上准备即可。
2. **配置整理模型**：点“去 DeepSeek 获取密钥”，在网页里创建密钥并复制，回到涛声会自动识别并测试；也可以“以后再说”，或之后在 设置 →「整理模型」换成别家 / 自定义接口。
3. **说句话试试**：模型装好后说一句话，当场看到转写和整理出的事件、待办。
4. **其他设置（可选）**：向导最后会问要不要现在设置后台保活、备份、推送、足迹。小米 / 澎湃 OS 建议打开自启动、电池设为无限制；华为、荣耀、鸿蒙建议在“应用启动管理”里把涛声改成手动、三项全开（在卓易通里使用的，要对卓易通本身设置），“设置 → 录音管理”里有逐项引导。
5. **（可选）录入声纹**：设置 →「人物声纹」→ 我，照着屏幕朗读三段短文，涛声就能认出哪句是你说的。

换手机的老用户：在向导第一页点“换手机了？从备份恢复”。

> **录音时喊“小爱同学”没反应？** 不少手机（如小米、魅族）在有 App 录音时，系统会暂停唤醒词监听，这是手机硬件的限制。涛声录音期间，请改用**长按电源键**唤醒语音助手。

### 日常怎么用

| 页面 | 做什么 |
| --- | --- |
| **今天** | 收音状态、今日节奏、待确认的待办、按时间排的事；拖时间轴回看；点放大镜搜原话和事件 |
| **问问** | 打字提问，“这周我答应了哪些事？”“老王的电话是多少？”，答案附原话 |
| **记忆** | 按天的日记、关键信息、重点 ★、灵感，以及技能卡片 |
| **待办** | 待确认 / 进行中 / 已完成；左滑标重点，右滑删除 |
| **设置** | 分四组：**记录**（录音管理〔含原声保留天数、录音包导出、文件夹自动导入、保活引导〕、外接设备、语音转写、人物声纹）· **整理**（整理模型、整理技能、推送通道）· **线索**（环境声音、屏幕时间、位置足迹、夜间睡眠）· **通用**（备份恢复、版本更新、高级诊断、关于涛声）；遇到问题在“高级诊断”导出问题记录 |

---

## 📡 硬件接入与协议适配

手机之外，也可以把录音豆、录音卡或开源吊坠作为涛声的声音来源，继续使用同一套转写、整理、待办与记忆功能。

- **已有设备**：普通蓝牙耳机、有线或 USB 麦克风走系统音频输入；专用设备按协议通过说明卡或驱动插件接入。当前提供 Omi、ADeus ESP32-C3 说明卡，以及安克／飞书录音豆 D3200、DayoTag、声云录音卡和 QS668 试用驱动。各设备的实时收音、离线补传和控制能力不同。
- **声云 CB08 / QS668** 从 0.9.3 起支持离线录音同步。当前源码另提供实时收音试用，尚待真机验证。配对后在「录音输入」选择「优先用」即可启用。卡上也会保存录音。实时收音期间自动同步会等待，需要先取回历史录音时可在设备页点「立即同步」，暂用手机麦克风。
- **录音豆 D3200**：驱动包含实时收音、离线补传、录音控制及录音豆 / 充电盒电量、存储查询。贡献者已在 realme Android、固件 04.92／盒 1.2.2 上验收 0.3.1 的修复，官方正式构建尚未再次真机验收，其他固件也需单独验证。
- **统一的硬件适配规范**：涛声提供设备说明卡和驱动插件的适配规范。厂商与开发者按规范接入后，可复用现有的设备管理、转写、整理和记忆能力，减少重复开发。设备专属逻辑集中在对应适配模块中，减少对核心代码的改动，方便后续维护和扩展。欢迎提供协议资料、SDK、设备及固件信息、测试样机参与适配。

[设备能力与接入指南](docs/硬件接入与协议适配.md) · [硬件适配规范](docs/taoecho/README.md) · [插件提交与真机验收要求](docs/taoecho/插件提交清单.md) · [在 GitHub 发起接入讨论](https://github.com/0xCoach/TaoSheng/issues/new)

---

## 🏗 技术架构与开发指南

```mermaid
flowchart LR
    A[手机麦克风 / 外接麦<br>导入录音 / 语音输入] --> B[人声检测<br>Silero VAD · 本机]
    B --> C[人声片段<br>Opus 存本机]
    C --> D[转写<br>豆包 / 本地 SenseVoice / 自定义]
    D --> E[认人<br>CAM++ 声纹 · 本机]
    E --> F[大模型整理<br>事件 · 待办 · 记忆]
    F --> G[今天 / 问问 / 记忆 / 待办]
    F --> H[每日回顾 · 技能卡片]
    H --> I[推送 10 种通道<br>给你的 Agent]
    F --> J[增量备份<br>本机 + 云端]
```

| 部分 | 技术 |
| --- | --- |
| 界面 | Kotlin · Jetpack Compose · 浅色暖橙主题 + 夜间模式 |
| 存储 | Room（SQLite + FTS4 全文检索）· 本机向量检索 |
| 共用代码 | Kotlin 多平台（KMP）：业务规则、数据库、网络（Ktor）放在 `shared`，为以后的 iOS 版本复用 |
| 后台 | 前台服务（录音时自查到期并执行转写、整理）+ WorkManager 与闹钟兜底 + 守护 · 无障碍服务（语音输入，可选） |
| 本机模型 | Silero VAD · CAM++ 声纹 · SenseVoice（sherpa-onnx + 高通 QNN NPU）· pyannote 分段 |
| 云端 | 豆包语音流式识别 2.0（普通 API / 火山方舟 Agent Plan）· 自定义转写服务 · DeepSeek 等十多家服务商 / 任意 OpenAI 兼容接口 |

```text
shared/   跨平台共用（Kotlin 多平台）：数据库与查询、网络、整理与问问规则、调度规则
devices/  专用录音设备：设备说明卡、驱动插件与协议
app/src/main/java/app/resound/
├── capture/     收音服务、人声切段、守护、语音输入
├── audio/       音频来源（手机麦 / 外接麦）、编码
├── transcribe/  云端 / 本地 / 自定义转写、热词、转写与整理调度
├── voiceprint/  声纹提取、认人与样本管理
├── digest/      大模型整理成事件和记忆
├── ask/         “问问”：大模型 + 查询工具 + 原话出处
├── review/      每日 / 每周回顾
├── skills/      技能卡片框架
├── topic/       专题录音与纪要
├── push/        十种推送通道
├── backup/      增量备份与恢复（本机 + 坚果云 / WebDAV / S3）
├── privacy/     删除与隐私开关
└── ui/          全部界面
```

### 自己写一个技能

技能放在 `app/src/main/assets/skills/<名字>/`，由两个文件组成：

- `skill.json`：名字、什么时候跑（每天定点 / 每次整理后）、取哪段时间谁说的话、卡片有哪些栏目（文字、要点、清单、标签、原话……）
- `prompt.md`：交给大模型的提示词

参考自带的 [`meeting`](app/src/main/assets/skills/meeting)（会议速记）照着改即可。

### 从源码编译

提交前请完成本地检查；推送到 main 或提交 PR 后，GitHub Actions 会自动检查共用边界、安卓编译与单测，并在共用代码或构建配置变化时检查 iOS 编译。

```bash
git clone https://github.com/0xCoach/TaoSheng.git
cd TaoSheng

# 需要 JDK 21 和 Android SDK Platform 36；JAVA_HOME 指向本机 JDK 21
echo "sdk.dir=/path/to/android-sdk" > local.properties

./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Windows PowerShell：

```powershell
$env:JAVA_HOME = 'C:\Users\你的用户名\.jdks\你的JDK21目录'
.\gradlew.bat assembleDebug
```

用 Android Studio 打开项目时，将 Gradle JDK 设为 **JDK 21**，并安装 Android SDK Platform 36。SDK 路径保存在被 Git 忽略的 `local.properties`；不要把本机 JDK 路径写进共享的 `gradle.properties`。

> 也可以直接用 Android Studio 打开项目，点运行。
>
> **部分 Oryon 机型的闪退修复**：从 v0.2.7 起升级官方 `onnxruntime-android:1.25.1`，修复旧版在部分仅支持 SME1 的设备上错误派发 SME2 算子导致的 `SIGILL`。不再使用二进制补丁。基于相同依赖的测试版已获 OPPO Find N6 和小米 pandora（25098PN5AC）用户复测通过；其他机型仍欢迎反馈。

---

## 关于开发

涛声由作者主导产品规划、功能设计和整体架构，开发过程中使用 AI 工具辅助代码实现。

两百多张任务卡和每一张的交付说明都公开在 [`docs/任务卡/`](docs/任务卡)，包括踩过的坑（比如安卓正则比电脑严格导致的启动崩溃、坚果云请求太多会 503）。想看 AI 协作开发是怎么一步步推进的，可以从那里读起。

## 🗺 路线图

**已完成：**

- [x] 全天收音、人声检测、后台保活
- [x] 云端 / 本地转写、热词
- [x] 本机声纹认人、多人分段
- [x] AI 整理、问问、每日 / 每周回顾、技能卡片
- [x] 十种推送通道、增量备份与恢复（坚果云 / WebDAV / S3）
- [x] 语音输入记录（含聊天界面截屏识字）
- [x] 足迹，以及声音、位置、环境音联动
- [x] 专用录音设备接入（说明卡 + 文件插件，试用）
- [x] 开箱向导，三分钟上手
- [x] 上线官网 [www.taosheng.app](https://www.taosheng.app)
- [x] 鸿蒙等手机的后台按时整理、首页搜索与新版本提示
- [x] 核心代码迁入跨平台共用模块，为 iOS 版本打基础
- [x] 本地转写断点续转、全部内容搜索、复制给智能体读记忆
- [x] 待办日历视图，一键加到手机日历
- [x] 屏幕时间与外放归属、随时打点、蓝牙麦让出
- [x] 夜间睡眠与午睡、通话录音导入、一天的线索
- [x] 睡眠声音细看与鼾声中断回听、豆包 Agent Plan、更新准备好再提醒
- [x] 原话手改、专题边开边整理、录音长期保留、千问转写、大模型调用自适应

**下一步：**

- [ ] 持续优化录音、转写和 AI 整理体验
- [ ] 完善新手引导和使用文档
- [ ] 探索开箱即用的 AI 服务
- [ ] 逐步适配 ESP32 等录音设备，探索开放接入协议
- [x] iPhone 版开放 TestFlight 测试
- [ ] 推进 Google Play 上架

*具体进度和支持范围以实际开发和测试结果为准。*

## ⚠️ 使用须知

- 涛声是**个人记忆工具**。录音和保存他人对话在很多国家和地区受法律约束，请遵守当地法律，并在需要时告知身边的人。
- 涛声刻意保留了常驻通知和系统麦克风指示灯，**不会也不应被改造成隐蔽录音工具**。
- 当前是早期验证版，主要在小米 14 Pro 上实测；其他品牌的后台保活策略差异很大（鸿蒙卓易通等环境的后台限制尤其严格），欢迎提 Issue 反馈你的机型表现，附上“高级诊断”里导出的问题记录更好定位。
- 云端转写和大模型按服务商价格计费，费用由你自己的账号承担；用本地转写可以省掉转写费用。

## 🙏 致谢

### 社区贡献者

- [@feitian124](https://github.com/feitian124)：感谢帮忙制作涛声官网，并在 [PR #27](https://github.com/0xCoach/TaoSheng/pull/27) 中为 README 加上 Star 历史曲线。
- [@ethansunqing](https://github.com/ethansunqing)：在 [PR #1](https://github.com/0xCoach/TaoSheng/pull/1) 中报告并定位 OPPO Find N6 的 SIGILL 闪退，提供初始二进制补丁方案，并完成 ONNX Runtime 1.25.1 升级后的真机复测；在 [#44](https://github.com/0xCoach/TaoSheng/issues/44) 中提出录音 / 回放一键打点，促成 0.5.0 的“打点”。
- [@brookDeng](https://github.com/brookDeng)：补充小米 pandora（25098PN5AC）的独立故障分析，以及升级测试版后的覆盖安装、数据保留和前后台聆听复测。
- [@aadnapp](https://github.com/aadnapp)：在 [PR #7](https://github.com/0xCoach/TaoSheng/pull/7) 中提供 Android 9 兼容适配方案、手动让出麦克风的实现及真机测试反馈，为项目评估旧系统支持提供了参考。
- [@JunWeiUp](https://github.com/JunWeiUp)：在 [PR #9](https://github.com/0xCoach/TaoSheng/pull/9) 中贡献本机声纹样本管理（样本回放、删除、样本声音清理与占用统计、备份排除），此前在 [PR #8](https://github.com/0xCoach/TaoSheng/pull/8) 提出了自建异步语音服务的对接方案；在 [PR #19](https://github.com/0xCoach/TaoSheng/pull/19) 中贡献**足迹**：全天定位记录、地名与“家”的识别、一天时间轴、手动改地点和每日足迹推送，并在真机上长期使用验证。
- [@SoukNow](https://github.com/SoukNow)：在 [PR #10](https://github.com/0xCoach/TaoSheng/pull/10) 中贡献自定义转写的完整请求地址写法，在 [PR #11](https://github.com/0xCoach/TaoSheng/pull/11) 中贡献多选合并几件事。
- [@sheacoding](https://github.com/sheacoding)：在 [PR #14](https://github.com/0xCoach/TaoSheng/pull/14)～[#16](https://github.com/0xCoach/TaoSheng/pull/16) 中完整探索了声云录音卡的接入（实时收音、蓝牙文件导入、Wi-Fi 快传），促成了涛声通用的专用录音设备接入结构；并在 [PR #13](https://github.com/0xCoach/TaoSheng/pull/13) 中移除机器专属 JDK 路径、补齐 Windows 构建入口。
- [@a327173196](https://github.com/a327173196)：在 [#20](https://github.com/0xCoach/TaoSheng/issues/20)、[#21](https://github.com/0xCoach/TaoSheng/issues/21)、[#25](https://github.com/0xCoach/TaoSheng/issues/25)、[#35](https://github.com/0xCoach/TaoSheng/issues/35) 中细致排查鸿蒙兼容层的本机备份、后台转写问题，提出问题记录补充大模型诊断，并用宿主日志实测定位了后台任务被系统压延，促成 0.4.0 的后台按时整理；在 [#48](https://github.com/0xCoach/TaoSheng/issues/48) 中提出并附真实返回样例，促成自定义转写支持逐句时间与说话人。
- [@xhp1211](https://github.com/xhp1211)：在 [PR #39](https://github.com/0xCoach/TaoSheng/pull/39) 中修复 D3200 关灯收音与补传生命周期，并完成真实回放和真机验收；在 [PR #42](https://github.com/0xCoach/TaoSheng/pull/42) 中完善 D3200 归档、Wi-Fi 快传与隐私删除。
- [@zj1123581321](https://github.com/zj1123581321)：在 [#41](https://github.com/0xCoach/TaoSheng/issues/41) 中提出屏幕时间与外放来源的完整方案，并在 [PR #47](https://github.com/0xCoach/TaoSheng/pull/47)、[PR #50](https://github.com/0xCoach/TaoSheng/pull/50) 中贡献设备播放检测与外放归属（外放内容不再被整理成本人经历）、屏幕时间采集、每日推送与问问查 App 使用，隐私删除覆盖完整，还在小米 14 上实测修正了锁屏判断。
- [@coaskyridi](https://github.com/coaskyridi)：在 [#46](https://github.com/0xCoach/TaoSheng/issues/46) 中反馈慢速链路下长音频分段转写频繁超时，促成 0.4.2 放宽自定义转写的上传与等待时限。
- [@nickcheng](https://github.com/nickcheng)：在 [PR #49](https://github.com/0xCoach/TaoSheng/pull/49) 中修复 OpenAI gpt-6 系列模型检测被拒。
- [@eightHundreds](https://github.com/eightHundreds)：在 [#52](https://github.com/0xCoach/TaoSheng/issues/52) 中提出豆包语音识别接入火山方舟 Agent Plan，并给出官方接口差异，促成 0.5.3 的“接入方式”。
- [@4965898](https://github.com/4965898)：在 [#55](https://github.com/0xCoach/TaoSheng/issues/55) 中提出修改转写内容，促成 0.5.4 的原话手改，并帮忙测出闪退。
- [@ethansunqing](https://github.com/ethansunqing)：在 [#60](https://github.com/0xCoach/TaoSheng/issues/60) 中报告长会议一直“整理中”，促成 0.5.4 的专题边开边整理。
- [@Robs87](https://github.com/Robs87)：在 [#58](https://github.com/0xCoach/TaoSheng/issues/58) 中报告一直未整理，促成 0.5.4 的大模型调用自适应。
- [@dinorah3a-code](https://github.com/dinorah3a-code)：在 [#59](https://github.com/0xCoach/TaoSheng/issues/59) 中详细排查魅族夜里记录不生效，促成 0.5.4 的修复。
- [@Frank528](https://github.com/Frank528)：在 [#56](https://github.com/0xCoach/TaoSheng/issues/56) 中指出密钥“已保存”状态容易误会，促成 0.5.4 的密钥三种状态；在 [#103](https://github.com/0xCoach/TaoSheng/issues/103) 中在同一进程上对照开关环境声音的内存，定位到环境音分析的内存问题。
- [@4965898](https://github.com/4965898)：在 [#34](https://github.com/0xCoach/TaoSheng/issues/34) 中提出首页关键词搜索，并反馈切换服务商需重启才生效的问题。
- [@BulbLi](https://github.com/BulbLi)：在 [#18](https://github.com/0xCoach/TaoSheng/issues/18) 中提出接入 OpenCode Go 与自定义请求头。
- [@r266-tech](https://github.com/r266-tech)：长期积极维护涛声社区，主动跟进其他用户的反馈，在 [#70](https://github.com/0xCoach/TaoSheng/issues/70)、[#82](https://github.com/0xCoach/TaoSheng/issues/82)、[#84](https://github.com/0xCoach/TaoSheng/issues/84)、[#85](https://github.com/0xCoach/TaoSheng/issues/85)、[#96](https://github.com/0xCoach/TaoSheng/issues/96) 等议题里帮忙复现、排查和答疑，在 [#103](https://github.com/0xCoach/TaoSheng/issues/103) 中用实验指出缩短分窗会让人声被误判而漏转；自己也提了大量带复现、原因分析和改法的议题（[#91](https://github.com/0xCoach/TaoSheng/issues/91)、[#95](https://github.com/0xCoach/TaoSheng/issues/95)、[#102](https://github.com/0xCoach/TaoSheng/issues/102)、[#104](https://github.com/0xCoach/TaoSheng/issues/104)、[#105](https://github.com/0xCoach/TaoSheng/issues/105)、[#106](https://github.com/0xCoach/TaoSheng/issues/106) 等），促成 0.8.7 的多项修复；在 [PR #71](https://github.com/0xCoach/TaoSheng/pull/71)、[PR #75](https://github.com/0xCoach/TaoSheng/pull/75) 中完善豆包、千问没出字时的处理，在 [PR #89](https://github.com/0xCoach/TaoSheng/pull/89)、[PR #90](https://github.com/0xCoach/TaoSheng/pull/90) 中贡献文件夹推送 5 分钟间隔和锁屏实时转写，在 [PR #94](https://github.com/0xCoach/TaoSheng/pull/94) 中修掉 CI 不稳定的单测。
- [@vc1235-ui](https://github.com/vc1235-ui)：在 [PR #76](https://github.com/0xCoach/TaoSheng/pull/76) 中贡献腾讯 ima 推送通道，在 [PR #77](https://github.com/0xCoach/TaoSheng/pull/77)、[PR #78](https://github.com/0xCoach/TaoSheng/pull/78) 中贡献原话多选指定说话人、卡片原话引用点击跳转，在 [PR #98](https://github.com/0xCoach/TaoSheng/pull/98)、[PR #101](https://github.com/0xCoach/TaoSheng/pull/101) 中修复 ima 推送的超长状态和笔记分页问题，并走查了 [PR #79](https://github.com/0xCoach/TaoSheng/pull/79) 的定位休眠。

### 开源项目与组件

- [Omi](https://github.com/BasedHardware/omi)——开源 AI 可穿戴设备，给了涛声最初的灵感
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)（Apache-2.0）——本地转写、分段与声纹的运行框架
- [Silero VAD](https://github.com/snakers4/silero-vad)（MIT）——人声检测
- [CAM++ / 3D-Speaker](https://github.com/modelscope/3D-Speaker)（Apache-2.0）——声纹模型
- [SenseVoice](https://github.com/FunAudioLLM/SenseVoice)——本地语音识别模型（正式安装包内置，遵循其原始许可）
- [pyannote segmentation](https://github.com/pyannote/pyannote-audio)（MIT）——多人分段

第三方组件的详细来源与许可见 [`docs/third-party/`](docs/third-party)。其中高通 QNN 运行库取自 sherpa-onnx 官方发布包，遵循高通原始许可。

## 📄 许可

源码公开，按 [FSL-1.1-MIT](LICENSE.md) 提供 © 2026 0xCoach

- 可以自用、学习、研究、修改，也可以在公司内部使用；不得用于与涛声竞争的商业产品或服务。
- 每个版本发布满两年后自动转为 [MIT](https://opensource.org/license/mit) 许可。
- **v0.3.1 及之前**的版本按 MIT 许可发布，继续适用 MIT；此前按 MIT 合入的贡献见 [NOTICE.md](NOTICE.md)。
- 想参与贡献请先看 [CONTRIBUTING.md](CONTRIBUTING.md)，代码贡献须签署 [CLA 2.0](CLA.md)。

<div align="center">

如果涛声对你有用，点个 ⭐ 让更多人看到。

</div>

## ⭐ Star 历史

<div align="center">

<a href="https://star-history.com/#0xCoach/TaoSheng&amp;Date">
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=0xCoach/TaoSheng&amp;type=Date&amp;theme=dark">
  <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=0xCoach/TaoSheng&amp;type=Date">
  <img alt="Star 增长曲线" src="https://api.star-history.com/svg?repos=0xCoach/TaoSheng&amp;type=Date" width="720">
</picture>
</a>

</div>
