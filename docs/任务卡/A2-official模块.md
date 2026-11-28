# 卡 A2：official 模块（设备身份、请求签名、服务发现、钱包与目录）

## 背景

先读 `AGENTS.md`、`docs/方案/官方额度方案.md`，以及约定文件 `shared/src/commonMain/kotlin/app/resound/official/OfficialServiceContract.kt`（Claude 写的，签名不要改；确需改在交付说明里提）。界面已经做好（`ui/official/CreditsPage.kt`），它通过 `AppGraph.official`、`AppGraph.officialSettings` 拿实现。本卡把这两个装配起来。

服务端在私有仓库，规则以下面写的为准。

## 要做

### 1. `:shared` 里的平台无关部分（遵守“为以后 iOS 复用”十条）

- **签名内容**：纯函数，生成待签字符串（UTF-8，`\n` 分隔）：`方法\n路径（含查询串）\n毫秒时间戳\n随机数\n请求体 SHA-256 小写十六进制`。哈希通过接口传入。写字节级测试向量；服务端卡 S3 会给出同一规则的向量，Claude 合并时对照。
- **协议解析**（kotlinx.serialization）：钱包、扣点回执 `taoecho_credit_charge`（字段见下）、目录、流水、每日用量、处理方名单、订单、错误体（`{"error":{"code":"...","serverTime":...}}`）→ 约定里的数据类与 `OfficialError.fromWire`。
- **钱包快照合并**：只接受 `revision` 更大的快照（防并发回包乱序）。
- **时钟校准**：收到 `CLOCK_SKEW` 时按 `serverTime` 记下偏移，之后的签名时间加上偏移，同一请求只重发一次。
- **服务发现解析**：JSON 字段 `api`（接口根地址）、`minVersionCode`、`switches`（`digest`/`ask`/`asr`/`purchase` 布尔）、`notices`；签名校验通过才采用，否则用上一份缓存。

扣点回执字段（与 iOS 一致）：`requestId`、`chargedMillicredits`、`sources.trial / subscription / creditPack`、`entitlements.trialTokensRemaining / subscriptionTokensRemaining / paidTokensRemaining / allowanceUnit / revision / processorsRevision`。普通 JSON 在根对象，SSE 在 `[DONE]` 前单独一帧。

### 2. 安卓实现（app）

- **设备密钥**：Android Keystore 生成 ECDSA P-256（`PURPOSE_SIGN`、SHA-256、不可导出），带服务端挑战码做 Key Attestation（`setAttestationChallenge`），取证书链。StrongBox 可用就用，不可用退回 TEE；证明失败也要能注册（服务端会降级，只是不发体验点数）。别名固定，重装后密钥会丢——这是预期，靠恢复码找回。
- **ANDROID_ID 哈希**：`SHA-256(固定应用盐 + ANDROID_ID)`，只上传哈希。
- **签名拦截**：对官方接口的每个请求加 `X-TS-Device`、`X-TS-Time`、`X-TS-Nonce`（16 字节 Base64url）、`X-TS-Signature`（DER ECDSA，Base64），以及 `X-TaoEcho-Processors-Revision`（本机已同意的版本，没有就不带）。走现有的网络接口（`androidNetwork` / Ktor），不新建一套 HTTP 客户端。
- **服务发现**：沿用 `notice/RemoteNotices.kt` 的签名文件机制（同一把 ECDSA P-256 公钥、同样的 `.sig` 校验）。配置文件名 `official-service.json`，托管地址列表放常量（先填官网和魔搭两处，Claude 之后补阿里云 OSS）；按顺序拉，校验通过即用并缓存。
  - **本地联调**：debug 包可用 Gradle 属性 `-PofficialApi=http://10.0.2.2:3000` 直接指定接口根地址、跳过服务发现；release 包不允许。
- **`OfficialService` 实现**：按方案里的接口表实现全部方法（`/v1/catalog`、`/v1/challenges`、`/v1/devices/register`、`/v1/wallet`、`/v1/usage/daily`、`/v1/trial/claim`、`/v1/recovery/create`、`/v1/recovery/restore`、`/v1/redeem`、`/v1/orders`、`/v1/orders/{id}`、`/v1/processors`）。第一次需要签名的调用时自动注册设备。`available` = 服务发现可用 ∧ 最近一次请求不是网络错误或功能关闭。
  - `estimateDailyAsrCredits()`：用本机最近 7 天的人声时长（数据库里已有的录音片段时长）算日均分钟，除以目录里 `minutesPerCredit[Asr]`，向上取整。
- **`OfficialSettings` 实现**：照现有设置类的存储方式（和 `AndroidTranscribeSettings` 等一致），默认：兜底关、云端转写关、每日上限不限、未同意处理方。
- **装配**：在 `ResoundApp` / `AppGraph` 里给 `AppGraph.official`、`AppGraph.officialSettings` 赋值（字段已存在）。A1 合并后 `AppGraph.channelPayments` 改读 `AppChannel`（如果 A1 已在 main，就顺手接上）。

### 3. 不要做

- 不接入服务商列表、故障切换（A3），不做云端转写来源（A4），不接微信 / 支付宝 SDK（A5）。
- 不改 `ui/` 和 `MainActivity.kt`。
- 不存任何密钥明文；日志里不写签名、恢复码、兑换码。

## 测试（适度，5～15 个）

- 待签字符串的字节向量（1～2 个）。
- 回执解析：JSON 根对象一条、SSE 末帧一条。
- 钱包快照按 revision 合并（乱序到达不回退）。
- CLOCK_SKEW：按 serverTime 校准后重发一次，再失败不无限重试。
- 服务发现：签名错误时不采用新文件、继续用缓存。
- 用 MockWebServer（或现有测试里的假服务器）跑一遍“注册 → 领体验点 → 查钱包”。

跑 `python3 tools/check_shared.py`、`./gradlew :shared:check`、`zsh tools/check_ios.sh`、`:app:compileDebugKotlin` 和本卡新增测试。

## 交付与提交

交付说明 `docs/任务卡/A2-交付说明.md`：做了什么、签名向量、本地联调怎么配、真机要验的点（证明在小米 14 Pro 上的等级）、遗留问题。分支 `codex/a2-official`，提交信息“卡 A2：……”，带 `Co-Authored-By: Codex <noreply@openai.com>`，不推送。
