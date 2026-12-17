package app.resound.push

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import app.resound.diagnostics.FailureNotes

import app.resound.recordings.RecordingAudioPush
import app.resound.review.DailyReview

import android.content.Context
import android.content.SharedPreferences
import app.resound.digest.SecretStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal interface PushSecrets {
    fun read(ref: String): String
    fun write(ref: String, value: String)
    fun remove(ref: String)
}

/** 配置只含随机密钥引用；密文位于不进入备份的独立 preferences。 */
class AndroidPushChannels internal constructor(
    private val prefs: SharedPreferences,
    private val outbox: SharedPreferences,
    private val secrets: PushSecrets,
    private val transport: PushTransport,
    private val enqueue: (String) -> Unit,
    private val latestReview: suspend () -> DailyReview? = { null },
    stateDirectory: java.io.File = java.io.File(System.getProperty("java.io.tmpdir"), "push-${UUID.randomUUID()}"),
    private val enqueueSubscription: (Long, Long, Boolean) -> Unit = { _, _, _ -> },
    private val cancelSubscription: (Long) -> Unit = {},
    private val legacySleep: () -> Boolean = { false },
) : PushChannels {
    constructor(context: Context, latestReview: suspend () -> DailyReview? = { null }) : this(
        context.getSharedPreferences("push", Context.MODE_PRIVATE),
        context.getSharedPreferences("push-retries", Context.MODE_PRIVATE),
        object : PushSecrets {
            private val store = SecretStore(context, "push-secrets", "resound-push-aes-v1")
            override fun read(ref: String) = store.read(ref)
            override fun write(ref: String, value: String) = store.write(ref, value)
            override fun remove(ref: String) = store.remove(ref)
        }, PushTransport(
            localPrefs = context.getSharedPreferences("push", Context.MODE_PRIVATE),
            localFolder = { LocalFolderStorage(context, it.getValue("treeUri")) },
            nutstore = { url, account ->
                if (url.host == app.resound.backup.NutstoreRequests.HOST) app.resound.backup.NutstoreRequests.shared(context).account(account) else null
            },
        ), { PushRetryScheduler(context).enqueue(it) }, latestReview,
        java.io.File(context.filesDir, "push-state"),
        { id, at, continuation -> RecordPushScheduler(context).enqueue(id, at, continuation) },
        { RecordPushScheduler(context).cancel(it) },
        { if (app.resound.AppGraph.isNightReady) app.resound.AppGraph.night.settings.value.includeInPush
          else app.resound.platform.SharedJson.decodeFromString<app.resound.night.NightSettings>(
              context.getSharedPreferences("night", Context.MODE_PRIVATE).getString("settings", "{}") ?: "{}").includeInPush },
    )

    internal var audioPush: RecordingAudioPush? = null
    override fun audioStatus(id: Long): Flow<AudioPushStatus> = audioPush?.status(id)
        ?: flowOf(AudioPushStatus(0, 0, 0, null, null, null))
    // 核算要等声纹锁，云端整理期间可能被占几分钟，所以限时。
    override suspend fun audioOffPreview(id: Long): Int? {
        val audio = audioPush ?: return 0
        return withTimeoutOrNull(3_000) { withContext(Dispatchers.IO) { audio.offPreview(id) } }
    }
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override suspend fun detached(waitMillis: Long, block: suspend () -> Result<String>): Result<String>? {
        val job = background.async {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (caught: Exception) {
                FailureNotes.record("push/AndroidPushChannels.kt:detached", caught)
                Result.failure(if (caught is PushFailure) caught else PushFailure("没成功，请稍后重试"))
            }
        }
        return withTimeoutOrNull(waitMillis) { job.await() }
    }
    override val pendingRemoteDeletes: Flow<List<PendingRemoteDelete>> get() = audioPush?.pendingDeletes ?: flowOf(emptyList())
    override suspend fun dismissRemoteDelete(channelId: Long, path: String) { audioPush?.dismiss(channelId, path) }
    internal fun resolveAudio(id: Long) = resolve(id)
    internal fun recordAudio(channel: PushChannel, count: Int) {
        record(channel, PushMessage("上传录音 $count 段", "", null, null, System.currentTimeMillis()), Result.success(Unit), emptyList())
    }
    internal val privacyChanges = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    internal var phoneReminders: PhoneReminders? = null

    private val mutableChannels = MutableStateFlow(readChannels().map(::publicChannel))
    override val channels = mutableChannels.asStateFlow()
    private val mutableLogs = MutableStateFlow(readLogs())
    override fun logs(limit: Int): Flow<List<PushLog>> = mutableLogs.map { it.take(limit.coerceIn(0, 100)) }
    override fun fields(kind: PushKind) = PushFields.fields(kind)

    internal var linkedCredentials: () -> Map<String, String>? = { null }
    internal var linkedAccount: Flow<String?> = flowOf(null)
    internal val subscriptions = SubscriptionRuntime(prefs, stateDirectory, { id -> channels.value.find { it.id == id } }, ::resolve, transport, enqueueSubscription, { channel, title, result ->
        record(channel, PushMessage(title, "", PushTopic.DailyMemory, null, System.currentTimeMillis()), result, emptyList())
    })

    // ---------- 推送订阅 ----------
    override fun capabilities(kind: PushKind) = when (kind) {
        PushKind.PushPlus, PushKind.WeCom, PushKind.ServerChan, PushKind.Feishu, PushKind.DingTalk ->
            PushCapabilities(records = false, incremental = false, folder = false, formats = setOf(PushFormat.Text, PushFormat.Markdown))
        PushKind.Telegram, PushKind.Email -> PushCapabilities(records = true, incremental = true, folder = false, formats = setOf(PushFormat.Text, PushFormat.Markdown))
        PushKind.Notion, PushKind.Ima -> PushCapabilities(records = true, incremental = true, folder = false, formats = setOf(PushFormat.Markdown))
        PushKind.MarkdownFolder, PushKind.LocalFolder -> PushCapabilities(records = true, incremental = true, folder = true, formats = setOf(PushFormat.Markdown), audio = true)
        PushKind.Webhook -> PushCapabilities(records = true, incremental = true, folder = false, formats = PushFormat.entries.toSet())
    }
    override val linkedNutstoreAccount: Flow<String?> get() = linkedAccount
    override suspend fun saveWithSubscription(id: Long?, kind: PushKind, name: String, values: Map<String, String>,
                                              subscription: PushSubscription, format: PushFormat, useLinkedNutstore: Boolean): Result<Long> = withContext(Dispatchers.IO) {
        val previous = channels.value.find { it.id == id }?.subscription
        val updated = subscription.fromEditor(previous)
        val tightened = try { SubscriptionRules.tighten(updated, kind, capabilities(kind)) }
        catch (e: IllegalArgumentException) { return@withContext Result.failure(PushFailure(e.message ?: "订阅配置不正确")) }
        saveLocked(id, kind, name, values, Subscriptions.topics(tightened), format, tightened.lines != LinesMode.Off, tightened, useLinkedNutstore)
    }
    override suspend fun pushNow(id: Long): Result<String> {
        val s = channels.value.find { it.id == id }?.subscription ?: return subscriptions.run(id)
        // 录音排队要等录音上传和声纹的锁，不能挡住文字同步。
        if (s.audio != AudioPush.Off) audioPush?.let { audio -> background.launch {
            try { audio.refresh() }
            catch (e: CancellationException) { throw e }
            catch (caught: Exception) { FailureNotes.record("push/AndroidPushChannels.kt:audio-refresh", caught) }
        } }
        val summaries = if (s.legacyTiming) s.summaries else SubscriptionRules.hasSummaries(s)
        if (s.audio != AudioPush.Off && !summaries && !s.reminders && s.records.isEmpty() && s.lines == LinesMode.Off && !s.footprint && !s.screenTime && !s.sleep && !s.topics && !s.things)
            return Result.success("录音已加入推送队列，将按网络与充电设置执行")
        val other = summaries || s.reminders || s.records.isNotEmpty() || s.lines != LinesMode.Off || s.sleep || s.topics || s.things
        val extras = mutableListOf<Result<String>>()
        if (s.footprint) extras += pushFootprintNow(id)
        if (s.screenTime) extras += pushScreenTimeNow(id)
        fun describe(r: Result<String>, label: String) = r.getOrNull() ?: "$label：" + (r.exceptionOrNull()?.message ?: "推送失败")
        if (extras.isEmpty()) return subscriptions.run(id)
        if (!other) {
            if (extras.size == 1) return extras.single()
            return Result.success(buildList {
                var i = 0
                if (s.footprint) add(describe(extras[i++], "足迹"))
                if (s.screenTime) add(describe(extras[i], "屏幕时间"))
            }.joinToString("；"))
        }
        return subscriptions.run(id).map { base ->
            var i = 0
            buildString {
                append(base)
                if (s.footprint) append("；").append(describe(extras[i++], "足迹"))
                if (s.screenTime) append("；").append(describe(extras[i], "屏幕时间"))
            }
        }
    }
    override suspend fun rebuild(id: Long) = subscriptions.run(id, rebuild = true)
    override fun status(id: Long): Flow<PushChannelStatus> = subscriptions.status(id)

    override fun nextPush(channelId: Long): NextPush? {
        val channel = channels.value.find { it.id == channelId && it.enabled } ?: return null
        val now = System.currentTimeMillis()
        val candidates = listOfNotNull(
            subscriptions.nextPush(channel),
            nextFootprintAt(now, only = channelId)?.let { NextPush(it, setOf(PushContent.Footprint)) },
            nextScreenTimeAt(now, only = channelId)?.let { NextPush(it, setOf(PushContent.ScreenTime)) },
        )
        val at = candidates.minOfOrNull { it.at } ?: return null
        return NextPush(at, candidates.filter { it.at == at }.flatMapTo(mutableSetOf()) { it.contents })
    }

    override suspend fun preview(channelId: Long): PushPreview = withContext(Dispatchers.IO) {
        val channel = channels.value.find { it.id == channelId } ?: return@withContext PushPreview(error = "通道不存在")
        try {
            val base = subscriptions.preview(channel)
            val today = java.time.LocalDate.now()
            val extras = buildMap {
                if (channel.subscription.footprint) footprintMessage(today)?.let { put(PushContent.Footprint, it) }
                if (channel.subscription.screenTime) screenTimeMessage(today)?.let { put(PushContent.ScreenTime, it) }
            }
            base.copy(contents = base.contents + extras.keys, entries = base.entries + extras.values.map {
                PushPreviewEntry(it.title, it.rendered(channel.format).lineSequence().take(18).map { line -> line.take(300) }.toList())
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PushPreview(error = PushErrors.failure(e, emptyMap()).message)
        }
    }
    internal suspend fun recordsChanged(reminders: Boolean = true, contents: Set<PushContent> = SubscriptionPlan.timedContents.toSet()) {
        fun reschedule(snapshot: PushSnapshot?) {
            channels.value.forEach { channel ->
                if (contents.isNotEmpty()) subscriptions.changed(channel, contents = contents)
                if (snapshot != null && channel.enabled && channel.subscription.reminders)
                    subscriptions.reminderSchedule(channel, snapshot)
            }
        }
        // 提醒快照由手机提醒刷新时顺带给出，不再单独读一遍历史（卡 291）
        val local = phoneReminders
        if (reminders && local != null) local.refresh(onSnapshot = ::reschedule)
        else reschedule(null)
    }
    internal fun summariesChanged(contents: Set<PushContent>) {
        for (channel in channels.value.filterNot { it.subscription.legacyTiming }) {
            val requested = if (channel.kind in summaryDocumentKinds) contents else contents.intersect(setOf(PushContent.WeeklyReview))
            subscriptions.changed(channel, summary = true, contents = requested)
        }
    }
    internal suspend fun restoreSubscriptions() {
        for (channel in channels.value) {
            try { subscriptions.initializeMessageDocuments(channel.id) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { FailureNotes.record("push/message-documents-upgrade", e) }
            subscriptions.configure(channel, false)
        }
    }
    override fun topics(kind: PushKind): Set<PushTopic> =
        if (kind in setOf(PushKind.Webhook, PushKind.Email, PushKind.Notion, PushKind.Ima, PushKind.Telegram, PushKind.MarkdownFolder, PushKind.LocalFolder)) PushTopic.entries.toSet()
        else PushTopic.entries.toSet() - PushTopic.DailyMemory

    private fun array(key: String) = JSONArray(prefs.getString(key, "[]"))
    @Synchronized private fun readChannels(): List<JSONObject> = array("channels").let { a ->
        var changed = false
        val edit = prefs.edit()
        val upgradeAt = System.currentTimeMillis()
        val rows = List(a.length()) { a.getJSONObject(it) }.onEach { row ->
            val kind = PushKind.valueOf(row.getString("kind"))
            if (!row.has("subscription")) {
                val oldTopics = row.getJSONArray("topics").strings().map { PushTopic.valueOf(it) }.toSet()
                val subscription = Subscriptions.tighten(Subscriptions.migrate(oldTopics, row.optBoolean("memoryWithLines")), capabilities(kind))
                row.put("subscription", Subscriptions.json(subscription.copy(sleep = migratedSleep(kind)), includeLegacyContent = true)).put("topics", storedTopics(subscription))
                    .put("memoryWithLines", subscription.lines != LinesMode.Off).put("useLinkedNutstore", row.optBoolean("useLinkedNutstore"))
                changed = true
            }
            val saved = row.getJSONObject("subscription")
            val baseline = kind.sendsDocumentMessages && !row.optBoolean("messageDocuments")
            if (baseline || !saved.has("recordsTiming") || !saved.has("sleep")) {
                val subscription = Subscriptions.read(saved, kind, !saved.has("sleep") && migratedSleep(kind)).let {
                    if (baseline && it.legacyTiming)
                        it.copy(incremental = true, fullCheckAt = null, messageUpdate = MessageUpdate.OnlyChanges)
                    else it
                }
                row.put("subscription", Subscriptions.json(subscription, includeLegacyContent = true)).put("topics", storedTopics(subscription))
                changed = true
            }
            if (baseline) {
                row.put("messageDocuments", true)
                edit.putLong(messageBaselineKey(row.getLong("id")), upgradeAt)
            }
        }
        if (changed) check(edit.putString("channels", JSONArray(rows).toString()).commit())
        rows
    }
    private fun migratedSleep(kind: PushKind): Boolean = kind in summaryDocumentKinds && runCatching(legacySleep)
        .onFailure { FailureNotes.record("push/legacy-sleep-setting", it) }.getOrDefault(false)

    private fun readLogs(): List<PushLog> = array("logs").let { a -> List(a.length()) { i ->
        val row = a.getJSONObject(i)
        PushLog(row.getLong("id"), row.getLong("channelId"), row.getString("channelName"), row.getLong("at"),
            PushTopic.entries.find { it.name == row.optString("topic") }, row.getString("title"), row.getBoolean("ok"),
            if (row.isNull("error")) null else row.getString("error"))
    } }
    private fun publicChannel(row: JSONObject): PushChannel {
        val kind = PushKind.valueOf(row.getString("kind"))
        val refs = row.getJSONObject("secrets")
        val summary = if (row.optBoolean("useLinkedNutstore")) "使用备份恢复中所选的云端存储" else fields(kind).filter { it.secret }.joinToString(" · ") { field ->
            val present = runCatching { secrets.read(refs.optString(field.key)).isNotBlank() }.onFailure {
                FailureNotes.record("push/AndroidPushChannels.kt:133", it)
            }.getOrDefault(false)
            "${field.label} ${if (present) "已设置" else "未填写"}"
        }
        val subscription = Subscriptions.read(row.getJSONObject("subscription"), kind)
        return PushChannel(row.getLong("id"), kind, row.getString("name"), row.getBoolean("enabled"),
            Subscriptions.topics(subscription),
            PushFormat.valueOf(row.getString("format")), summary, row.optBoolean("memoryWithLines", false),
            subscription, row.optBoolean("useLinkedNutstore"),
            plainValues = fields(kind).filter { !it.secret }.associate { it.key to row.getJSONObject("values").optString(it.key) }.filterValues { it.isNotEmpty() })
    }
    // 旧版用 valueOf 读 topics。新增主题从订阅字段恢复，避免旧版读取配置失败。
    private fun storedTopics(s: PushSubscription) = JSONArray((Subscriptions.topics(s) - PushTopic.WeeklyReview).map { it.name })
    private fun values(row: JSONObject): Map<String, String> {
        val kind = PushKind.valueOf(row.getString("kind"))
        val own = fields(kind).associate { field -> field.key to if (field.secret) {
            val ref = row.getJSONObject("secrets").optString(field.key)
            if (ref.isEmpty()) "" else runCatching { secrets.read(ref) }.onFailure {
                FailureNotes.record("push/AndroidPushChannels.kt:146", it)
            }.getOrDefault("")
        } else row.getJSONObject("values").optString(field.key) }
        return if (kind == PushKind.MarkdownFolder && row.optBoolean("useLinkedNutstore")) own +
            (linkedCredentials() ?: throw PushFailure("先在备份恢复里连接云端存储，或改为单独配置")) else own
    }
    private fun persist(rows: List<JSONObject>) {
        check(prefs.edit().putString("channels", JSONArray(rows).toString()).commit())
        mutableChannels.value = rows.map(::publicChannel)
    }

    override suspend fun save(id: Long?, kind: PushKind, name: String, values: Map<String, String>, topics: Set<PushTopic>, format: PushFormat,
                              memoryWithLines: Boolean): Result<Long> =
        withContext(Dispatchers.IO) { saveLocked(id, kind, name, values, topics, format, memoryWithLines) }

    @Synchronized private fun saveLocked(id: Long?, kind: PushKind, name: String, input: Map<String, String>, topics: Set<PushTopic>, format: PushFormat,
        memoryWithLines: Boolean, subscription: PushSubscription? = null, linked: Boolean = false): Result<Long> {
        val gate = id?.let { subscriptions.lockIfIdle(it) ?: return Result.failure(PushFailure("正在同步，请完成后再修改")) }
        val createdRefs = mutableListOf<String>()
        var stored = false
        return try {
            val rows = readChannels()
            val old = rows.find { it.getLong("id") == id }
            if (id != null && old == null) throw PushFailure("通道不存在，请重新打开")
            if (name.isBlank()) throw PushFailure("请填写通道名称")
            val previous = old?.takeIf { it.getString("kind") == kind.name && !it.optBoolean("useLinkedNutstore") }?.let(::values).orEmpty()
            val merged = fields(kind).associate { field -> field.key to
                (input[field.key]?.trim().orEmpty().let { if (field.secret && it.isEmpty()) previous[field.key].orEmpty() else it }) }
            val actualLinked = linked && kind == PushKind.MarkdownFolder
            val effective = if (actualLinked) merged + (linkedCredentials() ?: throw PushFailure("先在备份恢复里连接云端存储，或改为单独配置")) else merged
            val configured = effective.toMutableMap()
            if (kind == PushKind.MarkdownFolder) {
                if (configured["folder"].isNullOrBlank()) configured["folder"] = "Resound-Memory"
                if (configured["url"].isNullOrBlank()) configured["url"] = "https://dav.jianguoyun.com/dav/"
                val conflict = rows.firstOrNull { other ->
                    other.getLong("id") != id && other.getString("kind") == kind.name && runCatching {
                        val v = values(other)
                        folderIdentity(v) == folderIdentity(configured)
                    }.onFailure {
                        FailureNotes.record("push/AndroidPushChannels.kt:180", it)
                    }.getOrDefault(false)
                }
                if (conflict != null) throw PushFailure("这个文件夹已经给“${conflict.getString("name")}”通道用了，换个名字")
            }
            if (kind == PushKind.LocalFolder && rows.any { it.getLong("id") != id && it.getString("kind") == kind.name &&
                    values(it)["treeUri"] == configured["treeUri"] }) throw PushFailure("这个文件夹已经给其他通道用了，请重新选择")
            PushFields.validate(kind, configured)
            val chosen = subscription ?: Subscriptions.tighten(Subscriptions.migrate(topics, memoryWithLines)
                .copy(incremental = kind.sendsDocumentMessages), capabilities(kind))
            val channelId = id ?: maxOf(System.currentTimeMillis(), (rows.maxOfOrNull { it.getLong("id") } ?: 0) + 1)
            val refs = JSONObject()
            val plain = JSONObject()
            fields(kind).forEach { field ->
                val value = if (actualLinked && field.key in setOf("account", "password", "url")) "" else configured.getValue(field.key)
                if (field.secret && value.isNotEmpty()) {
                    val ref = UUID.randomUUID().toString()
                    createdRefs += ref
                    secrets.write(ref, value)
                    refs.put(field.key, ref)
                } else if (!field.secret) plain.put(field.key, value)
            }
            val row = JSONObject().put("id", channelId).put("kind", kind.name)
                .put("name", redact(name.trim(), sensitiveValues(merged))).put("enabled", old?.getBoolean("enabled") ?: true)
                .put("topics", storedTopics(chosen)).put("memoryWithLines", chosen.lines != LinesMode.Off)
                .put("subscription", Subscriptions.json(chosen, includeLegacyContent = true)).put("useLinkedNutstore", actualLinked)
                .put("format", (if (format in capabilities(kind).formats) format else capabilities(kind).formats.first()).name).put("values", plain).put("secrets", refs)
            if (kind.sendsDocumentMessages) row.put("messageDocuments", true)
            persist(rows.filterNot { it.getLong("id") == channelId } + row)
            stored = true
            old?.let(::removeSecrets)
            if (old != null) {
                val oldKind = PushKind.valueOf(old.getString("kind"))
                if (oldKind == PushKind.Ima && (kind != PushKind.Ima || previous["folder"] != configured["folder"] ||
                    previous["clientId"] != configured["clientId"])) transport.forgetImaNotebook(channelId)
                // 同账号换笔记本只影响今后的新建，保留已发笔记的编号和记录指纹。
                val destinationChanged = if (oldKind == PushKind.Ima && kind == PushKind.Ima) {
                    previous["clientId"] != configured["clientId"]
                } else oldKind != kind || canonical(old.getJSONObject("values")) != canonical(plain) ||
                    old.optBoolean("useLinkedNutstore") != actualLinked
                if (destinationChanged) subscriptions.reset(channelId)
            }
            cancelSubscription(channelId)
            subscriptions.configure(publicChannel(row), true)
            Result.success(channelId)
        } catch (e: Exception) {
            if (!stored) createdRefs.forEach { runCatching { secrets.remove(it) }.onFailure {
                FailureNotes.record("push/AndroidPushChannels.kt:215", it)
            } }
            Result.failure(if (e is PushFailure) e else PushFailure("通道保存失败，请重试"))
        } finally {
            gate?.unlock()
        }
    }

    private fun removeSecrets(row: JSONObject) {
        val refs = row.getJSONObject("secrets")
        refs.keys().forEach { key -> runCatching { secrets.remove(refs.getString(key)) }.onFailure {
            FailureNotes.record("push/AndroidPushChannels.kt:222", it)
        } }
    }
    @Synchronized override fun setEnabled(id: Long, enabled: Boolean) {
        try {
            persist(readChannels().onEach { if (it.getLong("id") == id) it.put("enabled", enabled) })
            if (enabled) channels.value.find { it.id == id }?.let { subscriptions.configure(it, true) } else cancelSubscription(id)
        }
        catch (caught: Exception) {
            FailureNotes.record("push/AndroidPushChannels.kt:229", caught)
            throw PushFailure("通道设置保存失败，请重试") }
    }
    @Synchronized override fun delete(id: Long) {
        val gate = subscriptions.lockIfIdle(id) ?: throw PushFailure("正在同步，请完成后再删除通道")
        try {
            val rows = readChannels()
            persist(rows.filterNot { it.getLong("id") == id })
            cancelSubscription(id)
            subscriptions.forget(id)
            transport.forgetImaNotebook(id)
            transport.forgetProgress(id)
            rows.find { it.getLong("id") == id }?.let(::removeSecrets)
            outbox.all.filterValues { value -> runCatching { JSONObject(value as String).getLong("channelId") == id }.onFailure {
                FailureNotes.record("push/AndroidPushChannels.kt:239", it)
            }.getOrDefault(false) }
                .keys.forEach { outbox.edit().remove(it).commit() }
        } catch (caught: Exception) {
            FailureNotes.record("push/AndroidPushChannels.kt:241", caught)
            throw if (caught is PushFailure) caught else PushFailure("通道删除失败，请重试")
        } finally {
            gate.unlock()
        }
    }

    override suspend fun test(id: Long): Result<String> {
        val channel = channels.value.find { it.id == id } ?: return Result.failure(PushFailure("通道不存在，请重新打开"))
        if (channel.kind == PushKind.LocalFolder) {
            try { withContext(Dispatchers.IO) { transport.checkLocalFolder(checkNotNull(resolve(id)).second) } }
            catch (e: CancellationException) { throw e }
            catch (caught: Exception) {
                FailureNotes.record("push/AndroidPushChannels.kt:check-folder", caught)
                return Result.failure(if (caught is PushFailure) caught else PushFailure("文件夹不可用，请重新选择")) }
            detached(0) { pushNow(id) }
            return Result.success("文件夹可以写入，正在后台同步")
        }
        if (channel.kind == PushKind.MarkdownFolder) return pushNow(id)
        if (channel.subscription.records.isNotEmpty() || channel.subscription.lines != LinesMode.Off) return pushNow(id)
        val review = try { latestReview() }
        catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("push/AndroidPushChannels.kt:250", caught)
            return Result.failure(PushFailure("回顾读取失败，请稍后重试")) }
        val message = if (review != null) PushMessage("测试 · ${review.pushTitle()}", review.pushBody(PushFormat.Text),
            PushTopic.DailyReview, "resound://review?open=review&date=${review.date}", System.currentTimeMillis(), review)
        else PushMessage("测试推送", "如果你看到这条，说明通道可用", null, null, System.currentTimeMillis())
        return deliver(id, message, testing = true).map {
            if (review != null) "已发送 ${review.pushDate()}的回顾" else "测试消息已提交，请查看接收端"
        }
    }

    override suspend fun agentPrompt(id: Long): String? = withContext(Dispatchers.IO) {
        val row = readChannels().firstOrNull { it.getLong("id") == id && it.getString("kind") == PushKind.MarkdownFolder.name } ?: return@withContext null
        val v = try { values(row) }
        catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("push/AndroidPushChannels.kt:agentPrompt", caught)
            return@withContext null }
        AgentPrompt.text(v["url"].orEmpty(), v["account"].orEmpty(), v["password"].orEmpty(),
            v["folder"]?.takeIf { it.isNotBlank() } ?: "Resound-Memory", s3 = v["cloudKind"] == "S3")
    }

    internal suspend fun dispatchDailyMemory(date: java.time.LocalDate) {
        // 回顾生成入口不再隐式推全量记录，整理结果严格服从各通道触发器。
        channels.value.filter { it.enabled && it.subscription.dailyReview && it.kind in summaryDocumentKinds &&
            (!it.subscription.legacyTiming || it.kind != PushKind.Webhook) }
            .forEach { subscriptions.changed(it, summary = true, contents = setOf(PushContent.DailyReview)) }
    }

    internal suspend fun dispatch(message: PushMessage) = supervisorScope {
        val summary = message.topic in setOf(PushTopic.DailyReview, PushTopic.WeeklyReview, PushTopic.SkillCard)
        val reminder = message.topic == PushTopic.TodoReminder
        val content = when (message.topic) {
            PushTopic.DailyReview -> PushContent.DailyReview
            PushTopic.WeeklyReview -> PushContent.WeeklyReview
            PushTopic.SkillCard -> PushContent.SkillCards
            else -> null
        }
        channels.value.filter { it.enabled && ((summary && message.topic in it.topics) || (reminder && it.subscription.reminders)) }.map { channel -> launch {
            try {
                if (summary && channel.kind in summaryDocumentKinds && (!channel.subscription.legacyTiming || channel.kind != PushKind.Webhook))
                    subscriptions.changed(channel, summary = true, contents = setOf(checkNotNull(content)))
                else deliver(channel.id, message)
            } catch (e: CancellationException) { throw e }
            catch (caught: Exception) {
                FailureNotes.record("push/AndroidPushChannels.kt:273", caught)
                /* 单通道失败不阻断其他通道。 */ }
        } }.joinAll()
    }

    // ---------- 每日足迹 ----------

    /** 生成某天的足迹推送；当天没有定位点返回 null。由应用装配时接上足迹数据。 */
    internal var footprintMessage: suspend (java.time.LocalDate) -> PushMessage? = { null }

    /** 现在给这个通道推一次今天的足迹（不记“今天已推”，到点还会照常推）。 */
    internal suspend fun pushFootprintNow(id: Long): Result<String> {
        val today = java.time.LocalDate.now()
        val message = try { footprintMessage(today) } catch (e: CancellationException) { throw e } catch (caught: Exception) {
            FailureNotes.record("push/AndroidPushChannels.kt:285", caught)
            return Result.failure(PushFailure("足迹读取失败，请稍后重试")) }
            ?: return Result.success("今天还没有足迹")
        return deliver(id, message).map { "已推今日足迹" }
    }

    /**
     * 到点的通道推当天足迹，每个通道每天一次；返回下一次该检查的时刻（没有通道订阅足迹时为 null）。
     * 推送失败交给原有重试队列，这里照样记“已推”，避免重复刷屏。
     */
    private val footprintMutex = Mutex()
    internal suspend fun dispatchFootprint(
        now: Long = System.currentTimeMillis(), zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): Long? = footprintMutex.withLock {
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val day = today.toString()
        var generated: Result<PushMessage?>? = null
        for (channel in channels.value.filter { it.enabled && it.subscription.footprint }) {
            val id = channel.id
            val due = today.atStartOfDay(zone).plusMinutes(channel.subscription.footprintAt.toLong()).toInstant().toEpochMilli()
            val sameDay = prefs.getString("footprint-attempt-day-$id", null) == day
            val retryAt = if (sameDay) prefs.getLong("footprint-retry-at-$id", 0) else 0
            if (now < maxOf(due, retryAt) || prefs.getString("footprint-sent-$id", null) == day) continue
            val current = generated ?: (try {
                Result.success(footprintMessage(today))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }).also { generated = it }
            val ready = current.getOrNull()
            if (ready == null) {
                val generationError = current.exceptionOrNull()
                val failure = FootprintRetry.failed(
                    prefs.getString("footprint-attempt-day-$id", null), day,
                    prefs.getInt("footprint-attempts-$id", 0), now,
                )
                val reason = if (generationError == null) "无可用足迹消息" else "足迹生成异常"
                val outcome = if (failure.handled) "三次失败，今天已处理" else "未记已发，稍后再试"
                FailureNotes.record(
                    "足迹通道=$id 日期=$day 生成次数=${failure.attempts} 原因=$reason $outcome",
                    generationError ?: IllegalStateException("footprint unavailable"),
                )
                val edit = prefs.edit().putString("footprint-attempt-day-$id", day)
                    .putInt("footprint-attempts-$id", failure.attempts)
                    .putLong("footprint-retry-at-$id", failure.retryAt ?: 0)
                if (failure.handled) edit.putString("footprint-sent-$id", day)
                check(edit.commit())
                continue
            }
            // 生成成功后的发送仍交给现有发件箱；失败不重复生成、不开第二套发送重试。
            try { deliver(id, ready) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { FailureNotes.record("push/footprint-delivery", e) }
            check(prefs.edit().putString("footprint-sent-$id", day)
                .remove("footprint-attempt-day-$id").remove("footprint-attempts-$id").remove("footprint-retry-at-$id").commit())
        }
        nextFootprintAt(now, zone)
    }

    internal fun nextFootprintAt(now: Long = System.currentTimeMillis(), zone: java.time.ZoneId = java.time.ZoneId.systemDefault(), only: Long? = null): Long? {
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val date = today.toString()
        return channels.value.asSequence().filter { it.enabled && it.subscription.footprint && (only == null || it.id == only) }.minOfOrNull { ch ->
            val sent = prefs.getString("footprint-sent-${ch.id}", null) == date
            val scheduledDate = if (sent) today.plusDays(1) else today
            val retryAt = if (!sent && prefs.getString("footprint-attempt-day-${ch.id}", null) == date)
                prefs.getLong("footprint-retry-at-${ch.id}", 0) else 0
            val dueAt = scheduledDate.atStartOfDay(zone).plusMinutes(ch.subscription.footprintAt.toLong()).toInstant().toEpochMilli()
            maxOf(now, retryAt, dueAt)
        }
    }

    // ---------- 每日屏幕时间 ----------

    /** 生成某天的屏幕时间推送；总开关关或 reader 为空时返回 null。由应用装配时接上读取入口。 */
    internal var screenTimeMessage: suspend (java.time.LocalDate) -> PushMessage? = { null }

    /** 现在给这个通道推一次今天的屏幕时间（不记“今天已推”，到点还会照常推）。 */
    internal suspend fun pushScreenTimeNow(id: Long): Result<String> {
        val today = java.time.LocalDate.now()
        val message = try { screenTimeMessage(today) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            FailureNotes.record("push/screen-time-now", e)
            return Result.failure(PushFailure("屏幕时间读取失败，请稍后重试"))
        }
            ?: return Result.success("今天没有屏幕时间")
        return deliver(id, message).map { "已推今日屏幕时间" }
    }

    /**
     * 到点的通道推当天屏幕时间，每个通道每天一次；返回下一次该检查的时刻（没有通道订阅时为 null）。
     * 总开关关（消息为 null）时不发也不写已发标记；下一次排到明天，避免空转，
     * 并在诊断里记一条跳过原因（采集关闭不是错误，但静默跳过会让人以为推送坏了）。
     */
    internal suspend fun dispatchScreenTime(now: Long = System.currentTimeMillis(), zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Long? {
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        var message: PushMessage? = null; var built = false
        for (channel in channels.value.filter { it.enabled && it.subscription.screenTime }) {
            val due = today.atStartOfDay(zone).plusMinutes(channel.subscription.screenTimeAt.toLong()).toInstant().toEpochMilli()
            if (now < due || prefs.getString("screen-time-sent-${channel.id}", null) == today.toString()) continue
            if (!built) {
                message = try { screenTimeMessage(today) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    FailureNotes.record("push/screen-time-generate", e)
                    throw e
                }
                built = true
            }
            if (message == null) continue
            try { deliver(channel.id, message) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                FailureNotes.record("push/screen-time-delivery", e)
            }
            prefs.edit().putString("screen-time-sent-${channel.id}", today.toString()).apply()
        }
        if (built && message == null) {
            FailureNotes.record("push/screen-time-skip", IllegalStateException("screen time unavailable, daily push skipped"))
            val tomorrow = today.plusDays(1)
            return channels.value.filter { it.enabled && it.subscription.screenTime }.minOfOrNull { ch ->
                tomorrow.atStartOfDay(zone).plusMinutes(ch.subscription.screenTimeAt.toLong()).toInstant().toEpochMilli()
            }
        }
        return nextScreenTimeAt(now, zone)
    }

    internal fun nextScreenTimeAt(now: Long = System.currentTimeMillis(), zone: java.time.ZoneId = java.time.ZoneId.systemDefault(), only: Long? = null): Long? {
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return channels.value.filter { it.enabled && it.subscription.screenTime && (only == null || it.id == only) }.map { ch ->
            val sent = prefs.getString("screen-time-sent-${ch.id}", null) == today.toString()
            val day = if (sent) today.plusDays(1) else today
            maxOf(now, day.atStartOfDay(zone).plusMinutes(ch.subscription.screenTimeAt.toLong()).toInstant().toEpochMilli())
        }.minOrNull()
    }

    @Synchronized private fun resolve(id: Long): Pair<PushChannel, Map<String, String>>? =
        readChannels().find { it.getLong("id") == id }?.let { row ->
            val channel = publicChannel(row)
            val resolved = values(row)
            if (channel.kind == PushKind.MarkdownFolder) {
                val conflict = readChannels().firstOrNull { other ->
                    other.getLong("id") != id && other.getString("kind") == PushKind.MarkdownFolder.name && runCatching {
                        val v = values(other)
                        folderIdentity(v) == folderIdentity(resolved)
                    }.onFailure {
                        FailureNotes.record("push/AndroidPushChannels.kt:322", it)
                    }.getOrDefault(false)
                }
                if (conflict != null) throw PushFailure("这个文件夹已经给“${conflict.getString("name")}”通道用了，换个名字")
            }
            if (channel.kind == PushKind.LocalFolder && readChannels().any { other ->
                    other.getLong("id") != id && other.getString("kind") == PushKind.LocalFolder.name && values(other)["treeUri"] == resolved["treeUri"] })
                throw PushFailure("这个文件夹已经给其他通道用了，请重新选择")
            channel to resolved
        }

    private data class Attempt(val result: Result<Unit>, val snapshot: PushMessage)
    private suspend fun attempt(id: Long, message: PushMessage, testing: Boolean): Attempt? = PushTrace.run { trace ->
        val (channel, values) = resolve(id) ?: return@run null
        if (!testing && (!channel.enabled || message.topic !in channel.topics)) return@run null
        var snapshot = message
        val result = try {
            val date = message.memoryDate ?: message.memory?.takeIf {
                it.optString("type") == "daily_memory" || message.topic == PushTopic.DailyMemory && it.has("date") && it.has("markdown")
            }?.getString("date")
            if (date != null) {
                val day = java.time.LocalDate.parse(date)
                if (!subscriptions.retryDocument(channel.id, day)) return@run Attempt(Result.success(Unit), message)
                snapshot = message.copy(memory = null, memoryDate = date, body = "$date 的记忆文档")
                Result.success(Unit)
            } else if (!testing && channel.kind.sendsDocumentMessages &&
                message.topic in setOf(PushTopic.DailyReview, PushTopic.SkillCard)) {
                subscriptions.sendSummary(id, message)
            } else transport.send(channel, values, snapshot)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(PushErrors.failure(e, values)) }
        PushDiagnostics.record(prefs, channel, message.topic, result, trace)
        record(channel, snapshot, result, sensitiveValues(values), trace)
        Attempt(result, snapshot)
    }

    private suspend fun deliver(id: Long, message: PushMessage, testing: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val attempt = attempt(id, message, testing) ?: return@withContext Result.failure(PushFailure("通道不存在或已停用"))
            val result = attempt.result
            if (result.isFailure) {
                val job = UUID.randomUUID().toString()
                val payload = JSONObject().put("channelId", id).put("testing", testing).put("message", message.json())
                check(outbox.edit().putString(job, payload.toString()).commit())
                try { enqueue(job) } catch (caught: Exception) {
                    FailureNotes.record("push/AndroidPushChannels.kt:358", caught)

                    outbox.edit().remove(job).commit()
                    val failure = Result.failure<Unit>(PushFailure("推送失败，重试任务未能保存，请手动重试"))
                    resolve(id)?.let { (channel, values) -> record(channel, message, failure, sensitiveValues(values)) }
                    return@withContext failure
                }
            }
            result
        } catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("push/AndroidPushChannels.kt:367", caught)
            Result.failure(PushFailure("推送记录保存失败，请稍后重试")) }
    }

    /** 首次失败后最多额外尝试 3 次；不递归创建新任务，删除/停用后的普通推送停止。 */
    internal suspend fun retry(job: String, attemptCount: Int): Boolean = withContext(Dispatchers.IO) {
        if (attemptCount >= 3) {
            outbox.edit().remove(job).commit()
            return@withContext false
        }
        val payload = outbox.getString(job, null) ?: return@withContext false
        try {
            val parsed = try {
                val row = JSONObject(payload)
                Triple(row, PushMessage.from(row.getJSONObject("message")), row.getBoolean("testing")).also { row.getLong("channelId") }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                outbox.edit().remove(job).commit()
                return@withContext false
            }
            val (row, message, testing) = parsed
            val outgoing = if (message.topic == PushTopic.ScreenTime) {
                val rawDate = message.screenTime?.takeUnless { it.isNull("date") }?.optString("date").orEmpty()
                val date = if (rawDate.isNotEmpty()) java.time.LocalDate.parse(rawDate)
                    else java.time.Instant.ofEpochMilli(message.at).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                screenTimeMessage(date) ?: run {
                    FailureNotes.record("push/screen-time-stale-dropped", IllegalStateException("screen time pending dropped after recheck"))
                    outbox.edit().remove(job).commit()
                    return@withContext false
                }
            } else message
            val attempt = attempt(row.getLong("channelId"), outgoing, testing)
            val again = attempt?.result?.isFailure == true && attemptCount < 2
            if (!again) outbox.edit().remove(job).commit()
            again
        } catch (e: CancellationException) { throw e }
        catch (caught: Exception) {
            FailureNotes.record("push/AndroidPushChannels.kt:393", caught)

            if (attemptCount >= 2) outbox.edit().remove(job).commit()
            attemptCount < 2
        }
    }

    @Synchronized private fun record(channel: PushChannel, message: PushMessage, result: Result<Unit>, sensitive: Collection<String>,
        trace: PushTrace? = null) {
        val logs = array("logs")
        val now = System.currentTimeMillis()
        val id = maxOf(now, if (logs.length() > 0) logs.getJSONObject(0).getLong("id") + 1 else 0)
        val title = redact(message.title, sensitive)
        val entry = JSONObject().put("id", id).put("channelId", channel.id).put("channelName", redact(channel.name, sensitive))
            .put("at", now).put("topic", message.topic?.name ?: JSONObject.NULL).put("title", trace?.withDeliveryNotices(title) ?: title)
            .put("ok", result.isSuccess).put("error", result.exceptionOrNull()?.message ?: JSONObject.NULL)
        val ring = JSONArray().put(entry)
        repeat(minOf(logs.length(), 99)) { ring.put(logs.getJSONObject(it)) }
        check(prefs.edit().putString("logs", ring.toString()).commit())
        mutableLogs.value = readLogs()
        if (!message.title.startsWith("上传录音 ") && !message.title.startsWith("同步文件夹 · ") && !message.title.startsWith("推送订阅 · ")) subscriptions.messageResult(channel.id,
            result.map { PushTrace.current()?.success(message.title) ?: message.title })
    }

    private fun sensitiveValues(values: Map<String, String>): Collection<String> = values.values +
        runCatching { PushFields.headers(values["headers"].orEmpty()).values.toList() }.onFailure {
            FailureNotes.record("push/AndroidPushChannels.kt:415", it)
        }.getOrDefault(emptyList())

    private fun redact(text: String, sensitive: Collection<String>): String {
        var safe = text
        sensitive.filter { it.isNotBlank() }.sortedByDescending { it.length }.forEach { safe = safe.replace(it, "[已隐藏]") }
        return safe.replace(Regex("https?://\\S+"), "[地址已隐藏]")
    }
}
