# 官方问问冒烟

在电脑上用备份副本运行安卓问问与整理。需要 Python 3.11+、JDK 21、Node.js 24，以及本机服务端工作树已安装的依赖。Gradle 默认跳过实网用例。

## 准备题集

用 `python3 tools/ask-smoke/snapshot.py ~/Developer/taosheng-testdata` 选择时间戳最新的恢复点。脚本核对各对象的 SHA-256，按当前 Room 结构建立查询库，仅解包所需表和开关。运行时使用副本，按 App 的 SQL 重建全文索引，不读取音频、备份密钥和输入法关联窗口。

下文的 `private/` 指私有工作目录，默认为 `~/Developer/taosheng-testdata/ask-smoke/`，可用 `TS_ASK_SMOKE_ROOT` 指向另一份私有副本。在该目录的 `questions.json` 填写 `ask`、`digest` 两个数组。问问题含唯一的 `id`、`question`、`expect`。需要连续对话时，`after` 指向前面一题，运行器载入该会话的真实历史与出处。整理题填 `id`、同一片段的 `lineIds` 和期望标签。选定片段长度应在联调草稿的批次上限以内。

| 期望字段 | 用途 |
| --- | --- |
| `outcome` | 检查引擎回报，例如 `ok`、`empty` 或 `no_lookup` |
| `date` | 有记录的题必填，按快照时区核对引用日期 |
| `kind`、`ids` | 可选，限定来源类型、可接受的记录编号 |
| `any` | 可选，回答至少包含其中一个要点 |
| `followUp`、`noQueries` | 检查计划对追问的识别、通用问题的实际查询次数 |

相对时间以备份时刻为准，时区取 `private/snapshot.json`（当前备份采用北京时间）。屏幕时间沿用备份开关、采集进度和缺口，使用小米桌面排除项，回放时没有新增设备采集。语义模型取测试环境的可用状态。

## 实网运行

在确认真实片段可以发送到指定上游的环境中，从仓库根目录执行以下命令。

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
python3 tools/ask-smoke/run.py --strategy plan
python3 tools/ask-smoke/run.py --strategy prefetch --skip-digest
```

冻结评估题时，将题集和对应的 SHA-256 分别保存在 `private/holdout.json`、`private/holdout.sha256`。加 `--holdout` 会验证指纹，仅运行问问题，并在首题前记录运行目录，防止对同一份留出题重复调用同一策略。

两种策略使用同一问问题集。`--skip-digest` 复测时沿用前一轮的整理证据。每次运行创建独立临时服务库、签名密钥、设备和策略版本，在回环地址发布至全量。联调采用服务端 development 身份，向北京百炼工作空间的 `qwen-flash` 发请求。密钥由本机钥匙串提供，仅服务子进程持有。临时服务库和密钥随服务结束清理。

计划组默认用内置模板与参数。可在 `private/candidate.json` 提供 `prompts` 和 `params` 两个对象复测候选修改。实网用例只在 `TS_ASK_SMOKE_RUN` 指定本次目录时执行。运行器采用 App 的 `StrategyCache`、`StrategyProvider`、`AskEngineCore`、Room 工具、屏幕时间查询与 `StrategyOutcomes`。整理使用卡 246 的 `FeatureStrategy` 以及 App 的原话编号和解析器。

## 核对与草稿

每轮私有目录保留这次的题集、草稿、`observations.jsonl`、`stats.json`、`checks.json` 和初判报告。原始观察逐题含计划、每次工具返回条数、模型原始回复、最终回答、引用编号与摘录，以及回报的模块、版本、组和标签。核对时先比较服务端接收与丢弃数，再比较 CLI 样本和失败数，最后按临时库的聚合行核对每个标签。100% 放量时，新版 CLI 用 `strategy stats <模块> --all` 取累计。

人工对照回答和引用，检查事实、日期、否定表述和追问承接。各轮的 `review.json` 每项含 `id`、布尔 `passed`、具体意见 `note`，可用 `category` 统计失败类型。

```sh
python3 tools/ask-smoke/finalize.py <最终plan目录> --prefetch-run <预查目录> \
  --digest-run <整理所在plan目录> --baseline-plan <首轮plan目录>
```

脚本对照题目和期望，合并复核报告到 `private/results.md`，在另一个临时库校验并存入草稿。输出的 `private/ask-draft.json` 使用最终实测版问问策略，附上模型和是否通过的结果。

## 冻结题四组对比

卡 249 使用单独的 `private/holdout-249.json` 和 `private/holdout-249.sha256`。从仓库根目录逐组运行，每条命令结束后再启动下一组，避免共用 Gradle 测试输出目录。

```sh
python3 tools/ask-smoke/run.py --compare-249 --strategy prefetch
python3 tools/ask-smoke/run.py --compare-249 --strategy plan
python3 tools/ask-smoke/run.py --compare-249 --strategy tools
python3 tools/ask-smoke/run.py --compare-249 --strategy deepseek
```

前三组从本机官方服务取得签名策略，使用内置提示词，工具组的预算为三次。官方服务的策略白名单和聊天代理都需要支持工具。工具组先发送一条合成消息检查代理能否接受工具定义。自带密钥组通过 App 的 `LlmClient.streamChat` 直连 DeepSeek，沿用现有工具预算，也先做合成消息连通性检查。一次性标记在首道真实问题前创建。

`observations.jsonl` 的 `metrics` 记录逐题模型请求、模型实际执行的工具、输入输出 token、首次可见回答和最终完成的毫秒数。程序预查次数另见 `queries`。首字耗时包含检索与规划，未显示文字记为 null。官方用量按请求编号与本机临时服务库关联，缺少账本依据记为 null。自带密钥组使用上游返回的 usage，本地分类见 `localOutcome`，官方回报为 null。程序初判核对所有工具轮次与已刷新历史中的出处，语义仍需逐题人工核对。

## 卡 250 模型对比

`--group-250 A|E|F|G` 从同一份 `private/holdout-250.json` 及同名 SHA-256 文件读取问问题，四组依次运行。A 为 flash 预查，E 为 plus 预查，F 为 plus 工具（三次预算），G 为 plus 计划。每组用内置提示词和独立的一次性标记，合成连通性检查在创建标记前执行。

运行前在 `private/service-250.json` 准备本机临时库使用的正式点数业务配置，在 `private/model-plus-250.json` 放置服务端可校验的 plus 模型条目。问问采用北京百炼单模型路由，关闭思考。每组保留实际生效配置，并在逐题观察的 `bills` 中按请求编号保留计量记录和结算依据。合成请求不计入逐题统计。

```sh
python3 tools/ask-smoke/run.py --group-250 A
python3 tools/ask-smoke/run.py --group-250 E
python3 tools/ask-smoke/run.py --group-250 F
python3 tools/ask-smoke/run.py --group-250 G
```

## 按来源核对问问结果

每道问问题可附 `"sources": ["sleep", "footprints"]`，使用目录里的稳定 id。一题涉及多个来源时，每组各记一次。未标注的旧题按实际查询归类，无查询计入 `no_lookup`。每次核验在运行目录生成 `source-stats.json`，列出各组题数、通过数及失败题号。

纯离线排查在私有目录的独立运行子目录中放入 `snapshot.db`、`snapshot.json`、`questions.json` 和内容为 `{"localEvidence":true}` 的 `run.json`。设置 `TS_ASK_SMOKE_ROOT` 指向私有目录，`TS_ASK_SMOKE_RUN` 指向子目录名，运行 `./gradlew --offline :app:testDebugUnitTest --tests '*AskSmoke247Test'`。程序在临时数据库副本上重建索引，输出该题预查资料的出处到 `local-evidence.json`。用 `followUpTo` 指定已知上下文的上题 id，`replay:false` 可将上题仅作为上下文。此模式不创建模型客户端，适合核对检索和出处；问答质量另用冻结留出题验收。

## 离线导出全部来源

在仓库根目录使用 JDK 21 执行以下命令。参数指向仓库外的私有快照，同目录需要配套的 `snapshot.json`。

```sh
python3 tools/ask-smoke/export_sources.py /私有目录/snapshot.db --days 14
```

工具只在临时副本上迁移并恢复索引，直接调用安卓数据源目录。以快照时区和备份日为准，导出各来源状态、最近 N 天逐日统计和日摘要、同一范围按自然周（周一至周日）裁剪的统计，以及最近七天的明细。每个窗口的 `from`、`to` 记录导出日期，`result` 是程序发给模型的查询外壳，包含状态、已知总数、展示条数和资料。输出路径打印在最后一行，每次在快照目录新增一份私有 JSON。此入口使用 Gradle 离线模式，无需题集、服务或模型密钥。

事件来源的每个统计窗口含重点条数 `starredCount`，按事件发生区间统计。`events.starredDetails` 使用 `starred_only` 和工具返回的 `nextCursor` 分页读取整个快照的可见重点，保留事件主键及标记时间。需要按标记发生的日期查明细时，给事件查询传 `time_basis: "marked"`。计划中未识别或值无效的筛选名写入逐题观察的 `droppedFilters`。

## 档案覆盖和固定响应回放

`--profile <文件>` 读取一个 JSON 对象，仅覆盖列出的档案字段。可给同一份题集分别传入不同的文件。逐题的 `flow` 保存生效档案、每轮查询和状态、丢弃字段、补查轮数、格式失败、首字和完成毫秒数及模型请求次数。来源分组仍写入 `source-stats.json`。

本机离线回放使用已有的 `snapshot.db`、`snapshot.json` 和 `questions.json`。问问题的 `replies` 数组按请求顺序提供固定响应。文本帧用 `content`，原生工具帧用 `calls` 数组，每项包含 `name` 和对象形式的 `arguments`。题集的 `expect` 沿用现有核对规则。运行器在输入目录新建子目录，复制输入并输出观察与核对结果。

```sh
python3 tools/ask-smoke/run.py --offline-replay /私有目录/合成回放 --profile /私有目录/档案.json
```

## 按私有分组表运行

在仓库外设置 `TS_ASK_SMOKE_ROOT` 为本次共用的私有运行目录。分组表包含 `inputs`（快照目录）、`holdout`（相对题集路径）、`sha256`、`snapshotSha256`、`serviceConfig`（本机服务的私有配置路径），以及以组名为键的 `groups`。每组填写 `strategy`、`profile`，经过本机服务的组另填 `model`。生效档案逐题保存在 `flow.profile`。

```sh
python3 tools/ask-smoke/run.py --matrix /私有目录/matrix.json --case-group G1 --probe
python3 tools/ask-smoke/run.py --matrix /私有目录/matrix.json --case-group G1 --holdout
```

先逐组用空数据库和合成问题检查传输，再在同一私有目录逐组运行冻结题。每组使用独立快照副本，在第一道冻结题前独占创建一次性标记。分组模式输出逐题原始观察与传输统计，题目专用的判分规则和报告在私有目录维护。
