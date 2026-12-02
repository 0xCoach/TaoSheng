# 整理模型对照

工具在电脑上运行 Android 的 DigestRunner 和寻物共用请求路径。普通 Gradle 构建不会加载此处的测试源。所需环境为 JDK 21、Android SDK、Gradle 离线依赖、Python 3.11+、Node 24，以及已安装依赖的本机服务端 main。真实原话、结果、账本、费率和复核页均留在本目录已忽略的 private/。

## 准备与冻结

`prepare.py` 从指定未加密备份选择最新恢复点，校验日卷摘要。按历史整理保存时刻恢复候选批次，再用 App 的分段、官方字符与行数上限处理。抽样使用固定哈希顺序，优先留出历史寻物来源，再覆盖多人会议、独白、碎片、待办密度与工作日、周末。历史提取结果只用于分层。样本包含回放所需的原话、时间与说话人，输入法关联窗口排除在外。

```sh
python3 tools/digest-smoke/prepare.py
python3 tools/digest-smoke/service.py freeze
python3 tools/digest-smoke/service.py fixture
```

冻结后通过 samples.sha256 核验整份样本。fixture 用合成回复跑完整个 Kotlin 路径，每批生成首个请求的输入指纹。提示词含运行当日日期，正式回放应在同一北京时间日期核对指纹。

## 合成预检与实测

服务端从卡 250 保存的业务配置和候选模型条目建立临时账本。A、B 使用相同的整理思考设置，C 移除 digest 思考用途。出站观察器只接受本机配置指定的百炼北京 HTTPS 工作空间、当前组模型与对应布尔开关，检查上游状态、思考内容是否出现和合成 JSON 答案。组内实测串行，每批单独建 Room 库，以相同输入开始。寻物批次启用 DigestThingExtraction；日历使用回放当日，跨批历史待办、已知物品和情境资料为空。仅使用整理和共享寻物提示词，事件使用 App 的机械合并。

```sh
python3 tools/digest-smoke/service.py A --live
python3 tools/digest-smoke/service.py B --live
python3 tools/digest-smoke/service.py C --live
```

去掉 `--live` 只发合成消息。服务从钥匙串取凭据，回放客户端只访问回环地址。组锁避免并发执行同一组，发送前写入批次标记；已有标记与结果的批次会跳过，状态未知的中断批次须先核对凭据。App 自身的格式、截断拆批仍计入原批次。每次实测在独立 attempt 目录保存服务端观察和账本，首条合成请求不计入样本。

## 统计与复核

```sh
python3 tools/digest-smoke/compare.py
python3 tools/digest-smoke/history.py
node tools/digest-smoke/private/meter.mjs
python3 tools/digest-smoke/review.py
```

compare.py 对齐已落库事件的时间段。按时间顺序一对一选择总交并比最大的配对。时间一致度为配对交并比之和的两倍除以两侧事件总数；未配对事件贡献零。标题是在对应事件上的归一化字符序列相似度；参与人用集合交并比，仅统计至少一侧有人名的配对。待办文本相似度达到 0.6 才建立候选边，最大一对一匹配后计算 F1。三组共同成功批次的条目数量另行统计。格式指标区分原回复是否为严格 JSON、是否触发额外请求，以及最终是否整理成功。

本次结算脚本 private/meter.mjs 从本机 private/rates.json 读取有查询日期和来源的公开分档费率，按服务端账本请求编号逐条核验输入、输出、缓存、扣点，思考子项取上游 usage。private/cost-251.md 给出逐批开销。打开 private/review-251.html，可在本机对照带时间和行号的原话，检查三组的事件、待办和寻物条目。候选顺序逐批打乱。判读只填行号和理由，将导出文件保存在 private/。
