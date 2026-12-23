package app.resound.backup

import app.resound.diagnostics.FailureNotes

import app.resound.prompts.LocalPromptTemplates
import app.resound.skills.SkillFiles

import android.content.Context
import androidx.room.deferredTransaction
import androidx.room.useReaderConnection
import app.resound.data.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 无本机基准。以目的端状态清单为准，所有临时明文只存在私有暂存目录。 */
internal object DayVolumes {
    private const val FORMAT = 37
    private const val WEEK = 7L * 86400000
    data class State(val manifest: JSONObject, val directory: File, val bytes: Long) {
        val encrypted get() = manifest.getBoolean("encrypted")
        val days get() = manifest.getJSONArray("days")
        fun summary() = BackupSummary(days.length(), bytes + entries(days).sumOf { it.getLong("size") } +
            entries(manifest.getJSONArray("features")).distinctBy { it.getString("path") }.sumOf { it.getLong("size") },
            manifest.getLong("at"), manifest.getLong("uploadedPayloadBytes") + bytes, true, encrypted,
            entries(days).minOfOrNull { it.getString("date") })
    }
    private fun entries(array: JSONArray) = (0 until array.length()).map { array.getJSONObject(it) }
    private fun stateName(encrypted: Boolean) = "resound-state.zip" + if (encrypted) ".enc" else ""
    fun zip(root: File, target: File, checkActive: ()->Unit = {}) {
        ZipOutputStream(target.outputStream().buffered()).use { output ->
            root.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(root).path }.forEach { file ->
                output.putNextEntry(ZipEntry(file.relativeTo(root).invariantSeparatorsPath).apply { time = 0 })
                file.inputStream().use { input -> copyChecked(input,output,checkActive) }; output.closeEntry()
            }
        }
    }
    fun copyChecked(input: java.io.InputStream, output: java.io.OutputStream, checkActive: ()->Unit) {
        val buffer=ByteArray(65536)
        while(true) {
            checkActive()
            val n=input.read(buffer)
            if(n<0)return
            output.write(buffer,0,n)
        }
    }
    fun unzip(source: File, target: File, allowed: (String) -> Boolean) {
        check(target.mkdirs())
        val seen = mutableSetOf<String>(); var total = 0L
        ZipInputStream(source.inputStream().buffered()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                require(!entry.isDirectory && seen.add(entry.name) && allowed(entry.name))
                val file = File(target, entry.name)
                require(file.canonicalPath.startsWith(target.canonicalPath + File.separator))
                file.parentFile!!.mkdirs()
                file.outputStream().use { out ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val n = input.read(buffer); if (n < 0) break
                        total += n; require(total <= 2L * 1024 * 1024 * 1024)
                        out.write(buffer, 0, n)
                    }
                }
            }
        }
    }
    private fun plaintext(file: File, work: File, stored: String?, supplied: String?): File =
        if (!BackupEncryption.isEncrypted(file)) file else File(work, "plain-${UUID.randomUUID()}").also {
            BackupEncryption.decrypt(file, it, stored, supplied)
        }
    fun readState(store: VolumeStore, work: File, stored: String?, supplied: String? = null): State? {
        val states = mutableListOf<State>(); var failure: Exception? = null
        for (encrypted in listOf(true, false)) {
            val file = File(work, "state-${UUID.randomUUID()}")
            if (!store.read(stateName(encrypted), file)) continue
            try {
                val dir = File(work, "state-content-${UUID.randomUUID()}")
                unzip(plaintext(file, work, stored, supplied), dir) { it in setOf("manifest.json", "rows.jsonl", "settings.json", "secrets.json") || BackupArchive
                    .allowed(it) && (it.startsWith(BackupArchive.SKILLS) || it.startsWith(BackupArchive.PROMPTS)) }
                val manifest = JSONObject(File(dir, "manifest.json").readText())
                require(manifest.getInt("format") == FORMAT && manifest.getBoolean("encrypted") == encrypted)
                val declared = entries(manifest.getJSONArray("files"))
                require(declared.map { it.getString("path") }.toSet() + "manifest.json" == dir.walkTopDown().filter { it.isFile }.map { it.relativeTo(dir).invariantSeparatorsPath }.toSet())
                declared.forEach { verifyFile(File(dir, it.getString("path")), it) }
                BackupSettings.validate(JSONObject(File(dir, "settings.json").readText()), BackupSettings.secrets(File(dir, "secrets.json").readText()))
                states += State(manifest, dir, file.length())
            } catch (e: Exception) { failure = e }
        }
        // 任一存在的状态不可读时不悄悄回退到可能更旧、缺记录的状态。
        failure?.let { throw it }
        return states.maxByOrNull { it.manifest.getLong("at") }
    }
    private fun verifyFile(file: File, item: JSONObject) {
        require(file.isFile && file.length() == item.getLong("size") && BackupArchive.sha(file) == item.getString("sha256"))
    }
    private fun referencedRecoveries(paths: Collection<String>, objects: List<JSONObject>): Set<String> {
        if (paths.isEmpty()) return emptySet()
        val hashes = paths.asSequence().filter { "/.previous-" in it }
            .map { it.substringAfter("/.previous-").substringBefore('.') }.toSet()
        if (hashes.isEmpty()) return emptySet()
        return objects.asSequence().filter { it.getString("sha256") in hashes }
            .map { previousPath(it.getString("path"),it.getString("sha256")) }.toSet()
    }
    private fun fileInfo(file: File, path: String) = JSONObject().put("path", path).put("size", file.length()).put("sha256", BackupArchive.sha(file))
    private fun fileAssets(context: Context, target: File) {
        for ((prefix, lock) in listOf(BackupArchive.SKILLS to SkillFiles.fileLock,
            BackupArchive.PROMPTS to LocalPromptTemplates.fileLock)) synchronized(lock) {
            val root = File(context.applicationInfo.dataDir, prefix)
            root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath.removeSuffix(".bak") }
                .filter { BackupArchive.allowed(prefix + it) }.toSet().forEach { path ->
                    val file = File(target, prefix + path).apply { parentFile!!.mkdirs() }
                    android.util.AtomicFile(File(root, path)).openRead().use { input -> file.outputStream().use { input.copyTo(it) } }
                }
        }
    }
    fun sync(context: Context, database: CaptureDatabase, store: VolumeStore, work: File, passphrase: String?,
        at: Long = System.currentTimeMillis(), rememberTarget: Boolean = true, checkActive: ()->Unit = {},
        repair: Set<String> = emptySet()): BackupSummary {
        work.mkdirs()
        val old = try { readState(store, work, passphrase) } catch (e: BackupFailure) {
            // 改口令后无法解开旧状态：重新生成全部本机日分卷；不依赖本机缓存。
            if (e.human in setOf("口令不对", "这份备份加了密，请输入口令")) null else throw e
        }
        old?.manifest?.optJSONArray("pendingDeletes")?.takeIf { it.length()>0 }?.let { pending ->
            val objects = entries(old.days) + entries(old.manifest.getJSONArray("features"))
            val live = objects.map { it.getString("path") }.toSet() + stateName(old.encrypted)
            val pendingPaths = (0 until pending.length()).map(pending::getString)
            val recoveries = referencedRecoveries(pendingPaths,objects)
            repeat(pending.length()) {
                val path = pending.getString(it); require(path !in live)
                // 同一个内容指纹可能仍被当前清单引用；其恢复副本不能在提交下一清单前删除。
                if (path !in recoveries) store.delete(path)
            }
        }
        val encrypted = passphrase != null
        val target = old?.manifest?.optString("target")?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        val token = UUID.randomUUID().toString()
        // 日卷版本只反映读取 values 所需的最低结构。52 版的四个字段都在行外，53 版只换索引。
        val version = if (CaptureDatabase.VERSION in 47..53) 46 else CaptureDatabase.VERSION
        val compatible = old?.takeIf { it.encrypted == encrypted && it.manifest.getInt("schema") <= CaptureDatabase.VERSION }
        val featureRoot = File(context.applicationInfo.dataDir, BackupArchive.FEATURES)
        val sealed = app.resound.voiceprint.FeatureChanges.drain(featureRoot) { names ->
            runBlocking { DayVolumeJournal.seal(database, names) }
        }
        val (window, rows, stateVersion) = runBlocking {
            database.useReaderConnection { connection ->
                connection.deferredTransaction {
                    val changes = DayVolumeJournal.window(this, target, compatible?.manifest?.optString("checkpoint").orEmpty(), sealed)
                    val days = old?.let { entries(it.days) }.orEmpty().filter { it.getString("path") in repair }
                        .map { it.getString("date") }
                    val window = changes.copy(dates = changes.dates?.plus(days),
                        featureNames = changes.featureNames.takeUnless { repair.any { path -> path.startsWith("features/") } })
                    // 日期卷仍兼容 46。状态卷含新表时，旧版不能插入，清单必须声明 51。
                    val hasOthers = usePrepared("SELECT 1 FROM voiceprint_others LIMIT 1") { it.step() }
                    val files = DayVolumeRows.write(File(work, "rows"), window.dates, window.stateChanged, checkActive) { sql, args, read ->
                        usePrepared(sql) { it.bindArguments(args); read(it) }
                    }
                    Triple(window, files, if (hasOthers) maxOf(51, version) else version)
                }
            }
        }
        val suffix = if (encrypted) ".enc" else ""
        val stateDir = File(work, "new-state").apply { mkdirs() }
        (rows["state"] ?: File(requireNotNull(compatible).directory, "rows.jsonl")).copyTo(File(stateDir, "rows.jsonl"))
        BackupSettings.capture(context, stateDir)
        fileAssets(context, stateDir)
        val oldDays = old?.let { entries(it.days).associateBy { d -> d.getString("date") } }.orEmpty()
        val days = JSONArray(); val features = JSONArray()
        var uploaded = 0L
        val previous = mutableSetOf<String>()
        fun publish(path: String, source: File, prior: JSONObject? = null) {
            // 覆盖前保存按旧文件指纹寻址的副本。再次重试不能覆盖已有的旧清单副本。
            val hash = if (prior?.getString("path") == path) prior.getString("sha256") else {
                val before = File(work, "before-${UUID.randomUUID()}")
                if (store.read(path, before)) BackupArchive.sha(before) else null
            }
            if (hash != null && store.exists(path)) {
                val history = previousPath(path, hash)
                if (!store.exists(history)) store.copy(path, history)
                previous += history
            }
            store.put(path, source); uploaded += source.length()
        }
        window.dates?.let { changed -> oldDays.filterKeys { it !in changed }.toSortedMap().values.forEach(days::put) }
        rows.filterKeys { it != "state" }.forEach { (date, file) ->
            checkActive()
            val fingerprint = BackupArchive.sha(file)
            val path = "days/resound-day-$date.zip$suffix"
            val prior = oldDays[date]
            if (prior != null && old!!.encrypted == encrypted && prior.getString("fingerprint") == fingerprint &&
                prior.getInt("schema") <= CaptureDatabase.VERSION && store.exists(path)) {
                // 通常只发 HEAD；只有上次中断留下恢复副本时，才回读核对同名内容。
                if (!store.exists(previousPath(path, prior.getString("sha256")))) { days.put(prior.put("schema", minOf(prior.getInt("schema"), version))); return@forEach }
                val existing = File(work, "check-$date")
                check(store.read(path, existing))
                if (BackupArchive.sha(existing) == prior.getString("sha256")) { days.put(prior.put("schema", minOf(prior.getInt("schema"), version))); return@forEach }
            }
            val dir = File(work, "day-$date").apply { mkdirs() }; file.copyTo(File(dir, "rows.jsonl"))
            val zip = File(work, "$date.zip"); zip(dir, zip, checkActive)
            val archive = BackupEncryption.prepare(zip, passphrase,checkActive)
            publish(path, archive, prior)
            days.put(fileInfo(archive, path).put("date", date).put("fingerprint", fingerprint).put("schema", version))
        }
        // 声纹特征文件按“生成那天”打成每天一个包：坚果云对请求次数有限制，几百个小文件逐个传会被限流（503）
        val oldFeatures = old?.let { entries(it.manifest.getJSONArray("features")).associateBy { f -> f.optString("date") } }.orEmpty()
        val touched = window.featureNames
        val groups = sortedMapOf<String, MutableList<File>>()
        fun add(file: File) {
            if (file.isFile && BackupArchive.allowed(BackupArchive.FEATURES + file.name))
                groups.getOrPut(DayVolumeRows.day(file.lastModified())) { mutableListOf() }.add(file)
        }
        if (touched == null) {
            if (featureRoot.exists()) checkNotNull(featureRoot.listFiles()).forEach(::add)
        } else {
            touched.forEach { name -> require(BackupArchive.allowed(BackupArchive.FEATURES + name)); add(File(featureRoot, name)) }
            for ((date, prior) in oldFeatures) {
                if (touched.isEmpty()) { features.put(prior); continue }
                val listing = entries(prior.getJSONArray("files"))
                if (date !in groups && listing.none { it.getString("name") in touched }) {
                    features.put(prior)
                } else for (item in listing) {
                    val name = item.getString("name")
                    require(BackupArchive.allowed(BackupArchive.FEATURES + name))
                    if (name !in touched) {
                        groups.getOrPut(date) { mutableListOf() }.add(File(featureRoot, name))
                    }
                }
            }
        }
        groups.forEach { (date, files) ->
                val dir = File(work, "features-$date").apply { mkdirs() }
                val listing = JSONArray()
                val known = oldFeatures[date]?.let { entries(it.getJSONArray("files")).associateBy { item -> item.getString("name") } }.orEmpty()
                val list = files.sortedBy { it.name }.map { file ->
                    val staged = File(dir, file.name)
                    val (modified, previousHash) = app.resound.voiceprint.FeatureChanges.snapshot(featureRoot, file.name) { pending ->
                        val time = file.lastModified()
                        file.copyTo(staged)
                        val entry = known[file.name]?.takeIf {
                            touched != null && file.name !in touched && !pending &&
                                it.optLong("modified") == time && it.optLong("bytes") == staged.length()
                        }
                        time to entry?.getString("sha256")
                    }
                    val sha = previousHash ?: BackupArchive.sha(staged)
                    listing.put(JSONObject().put("name", file.name).put("sha256", sha)
                        .put("modified", modified).put("bytes", staged.length()))
                    file.name to sha
                }
                val fingerprint = BackupArchive.sha(File(work, "features-$date.txt").apply {
                    writeText(list.joinToString("\n") { (n, h) -> "$n $h" }) })
                val path = "features/resound-features-$date.zip$suffix"
                val prior = oldFeatures[date]
                if (prior != null && old!!.encrypted == encrypted && prior.getString("fingerprint") == fingerprint && store.exists(path)) {
                    features.put(prior.put("files", listing)); return@forEach
                }
                val zip = File(work, "features-$date.zip"); zip(dir, zip, checkActive)
                val archive = BackupEncryption.prepare(zip, passphrase,checkActive)
                publish(path, archive, prior)
                features.put(fileInfo(archive, path).put("date", date).put("fingerprint", fingerprint).put("files", listing))
            }
        val startedAt = old?.manifest?.getLong("startedAt") ?: at
        val currentPaths = entries(days).map { it.getString("path") }.toSet()
        val featurePaths = entries(features).map { it.getString("path") }.toSet()
        val removed = oldDays.values.filter { it.getString("path") !in currentPaths } +
            oldFeatures.values.filter { it.getString("path") !in featurePaths }
        val removedRecoveries = removed.map { previousPath(it.getString("path"), it.getString("sha256")) }
        val liveRecoveries = referencedRecoveries(previous + removedRecoveries,entries(days) + entries(features))
        val cleanup = (removed.map { it.getString("path") } + previous +
            removedRecoveries +
            stateName(!encrypted) + if (at - startedAt >= WEEK)
                store.legacy().filter { it.startsWith("resound-") && BackupNames.metadata(it) != null } else emptyList()).toSet() - liveRecoveries
        val manifest = JSONObject().put("format", FORMAT).put("schema", stateVersion).put("at", at)
            .put("target", target).put("checkpoint", token).put("startedAt", startedAt).put("encrypted", encrypted)
            .put("includesSecrets", true).put("uploadedPayloadBytes", uploaded).put("days", JSONArray(entries(days).sortedBy { it.getString("date") })).put("features", features)
            .put("pendingDeletes", JSONArray(cleanup.sorted()))
        manifest.put("files", JSONArray(stateDir.walkTopDown().filter { it.isFile }.map { fileInfo(it, it.relativeTo(stateDir).invariantSeparatorsPath) }.toList()))
        File(stateDir, "manifest.json").writeText(DayVolumeRows.canonical(manifest))
        val stateZip = File(work, "state.zip"); zip(stateDir, stateZip,checkActive)
        val stateFile = BackupEncryption.prepare(stateZip, passphrase,checkActive)
        store.put(stateName(encrypted), stateFile) // 最后提交清单，之后才允许删除。
        // 清理意图随状态提交。断网/进程中断后，下次先重试，不能遗留隐私删除的日分卷。
        if (rememberTarget) runBlocking { database.writeSql("INSERT OR REPLACE INTO volume_checkpoints(target,token,revision) SELECT ?,?,? FROM volume_structure WHERE since<=?",
            arrayOf(target, token, window.revision, window.revision)) }
        cleanup.forEach(store::delete)
        return State(manifest, stateDir, stateFile.length()).summary()
    }
    private fun fetch(store: VolumeStore, item: JSONObject, work: File): File {
        val path = item.getString("path"); require(volumePath(path) && '/' in path)
        val file = File(work, "download-${UUID.randomUUID()}")
        if (!store.read(path, file) || runCatching { verifyFile(file, item) }.onFailure {
            FailureNotes.record("backup/DayVolumes.kt:210", it)
        }.isFailure) {
            require(store.read(previousPath(path, item.getString("sha256")), file)) { "分卷缺失或损坏" }
        }
        verifyFile(file, item)
        return file
    }
    fun restore(context: Context, store: VolumeStore, work: File, verified: File, stored: String?, supplied: String?,
                onProgress: (String) -> Unit = {}) {
        onProgress("正在读取备份状态…")
        val state = readState(store, work, stored, supplied) ?: throw BackupFailure("还没有按天分卷备份")
        val manifest = state.manifest
        val days = entries(state.days)
        require(days.map { it.getString("date") }.distinct().size == days.size)
        val rowFiles = days.mapIndexed { index, item ->
            onProgress("正在校验分卷 ${index + 1}/${days.size}（${(index + 1) * 100 / days.size}%）…")
            require(item.getInt("schema") <= manifest.getInt("schema"))
            val source = fetch(store, item, work)
            val dir = File(work, "day-${UUID.randomUUID()}")
            unzip(plaintext(source, work, stored, supplied), dir) { it == "rows.jsonl" }
            File(dir, "rows.jsonl").also { require(BackupArchive.sha(it) == item.getString("fingerprint")) }
        }
        check(verified.mkdirs())
        val featureItems = entries(manifest.getJSONArray("features"))
        featureItems.forEachIndexed { index, item ->
            onProgress("正在恢复附件 ${index + 1}/${featureItems.size}…")
            val dir = File(work, "features-${UUID.randomUUID()}")
            val listing = entries(item.getJSONArray("files"))
            val names = listing.map { it.getString("name") }.toSet()
            unzip(plaintext(fetch(store, item, work), work, stored, supplied), dir) { it in names }
            listing.forEach { f ->
                val name = f.getString("name"); require(BackupArchive.allowed(BackupArchive.FEATURES + name))
                val file = File(dir, name); require(BackupArchive.sha(file) == f.getString("sha256"))
                file.copyTo(File(verified, BackupArchive.FEATURES + name).apply { parentFile!!.mkdirs() })
            }
        }
        DayVolumeRows.rebuild(context, File(verified, BackupArchive.DATABASE), manifest.getInt("schema"), File(state.directory, "rows.jsonl"), rowFiles, onProgress)
        state.directory.walkTopDown().filter { it.isFile && it.name !in setOf("manifest.json", "rows.jsonl") }.forEach {
            it.copyTo(File(verified, it.relativeTo(state.directory).invariantSeparatorsPath).apply { parentFile!!.mkdirs() })
        }
        File(verified, "day-volumes").writeText("37")
    }
    fun export(context: Context, database: CaptureDatabase, work: File, target: File, passphrase: String?, checkActive: ()->Unit = {}) {
        val bundle = File(work, "bundle").apply { mkdirs() }
        sync(context, database, DirectoryVolumeStore(bundle), File(work, "generate"), passphrase, rememberTarget = false, checkActive=checkActive)
        zip(bundle, target,checkActive)
    }
    fun isBundle(file: File): Boolean = ZipInputStream(file.inputStream().buffered()).use { input ->
        var found = false
        while (true) { val entry = input.nextEntry ?: break; if (entry.name in setOf("resound-state.zip", "resound-state.zip.enc")) { found = true; break } }
        found
    }
}
