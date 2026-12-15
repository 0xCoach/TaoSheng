package app.resound.backup

import android.content.Context
import app.resound.data.CaptureDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** 不可变数据对象 + 最后发布的恢复点。旧恢复点不依赖“最新状态”文件。 */
internal object HistoryVolumes {
    const val GC_MARKER = "resound-gc.json"
    private const val GRACE = 24 * 60 * 60 * 1000L
    data class Ref(val logical: String, val path: String, val bytes: Long, val hash: String)
    data class Point(val name: String, val at: Long, val bytes: Long, val uploaded: Long,
        val days: Int, val encrypted: Boolean, val refs: List<Ref>) {
        fun summary() = BackupSummary(days,bytes,at,uploaded,true,encrypted,firstDay(refs.map { it.logical }))
    }
    /** 恢复点引用的日分卷名里取最早日期，不改格式 */
    private fun firstDay(names: List<String>) = names.mapNotNull { Regex("days/resound-day-(\\d{4}-\\d{2}-\\d{2})").find(it)?.groupValues?.get(1) }.minOrNull()
    private fun metadata(path: String): RemoteBackup? {
        if (!historyPath(path)) return null
        val parts = path.substringAfter("resound-point-").removeSuffix(".json").split('-')
        return RemoteBackup(path,parts[0].toLong(),parts[1].toLong(),parts[3]=="e",full=false)
    }
    fun list(store: VolumeStore): List<RemoteBackup> = store.files("history").mapNotNull { metadata(it.path) }
        .distinctBy { it.name }.sortedWith(compareByDescending<RemoteBackup> { it.at }.thenByDescending { it.name })
    private fun load(store: VolumeStore, name: String, work: File): Point {
        val file = File(work,"point-${UUID.randomUUID()}")
        if (!store.read(name,file)) throw BackupFailure("这个历史恢复点已不存在，请刷新列表")
        return load(name, file)
    }
    fun load(name: String, file: File): Point {
        val meta = requireNotNull(metadata(name))
        require(file.length() in 1..8_000_000)
        val obj = JSONObject(file.readText())
        require(obj.getInt("format")==39 && obj.getLong("at")==meta.at && obj.getLong("bytes")==meta.bytes && obj.getBoolean("encrypted")==meta.encrypted)
        val array = obj.getJSONArray("refs"); require(array.length() in 1..100_000)
        val refs = (0 until array.length()).map { i -> array.getJSONObject(i).let {
            Ref(it.getString("logical"),it.getString("path"),it.getLong("bytes"),it.getString("sha256"))
        } }
        require(refs.map { it.logical }.distinct().size==refs.size)
        refs.forEach { require(legacyVolumePath(it.logical) && objectHash(it.path) == it.hash && it.bytes in 1..2L*1024*1024*1024) }
        require(refs.any { it.logical==stateName(meta.encrypted) })
        require(refs.distinctBy { it.path }.sumOf { it.bytes }==meta.bytes)
        val uploaded = obj.getLong("uploaded"); val days = obj.getInt("days")
        require(uploaded>=0 && days>=0)
        return Point(name,meta.at,meta.bytes,uploaded+file.length(),days,meta.encrypted,refs)
    }
    private fun stateName(encrypted: Boolean) = "resound-state.zip" + if(encrypted) ".enc" else ""

    /** 复用现有分卷生成/恢复逻辑，把逻辑文件名映射到不可变对象；所有写入先在私有临时目录。 */
    private class View(private val store: VolumeStore, refs: List<Ref>, private val work: File,
        private val legacyFallback: Boolean = false, private val allocate: ((String) -> String)? = null,
        private val invalid: Set<String> = emptySet(), saved: Map<String, File> = emptyMap()) : VolumeStore {
        val entries = refs.associateBy { it.logical }.toMutableMap()
        private val sharedPaths = refs.groupingBy { it.path }.eachCount().filterValues { it > 1 }.keys
        private val cachedReads = mutableMapOf<String, File>()
        val staged = saved.toMutableMap()
        private var legacyStateFound = false
        private val deleted = mutableSetOf<String>()
        private val checked = mutableMapOf<String,Boolean>()
        fun missing(path: String) = checked[path] == false
        override fun read(path: String, target: File): Boolean {
            require(legacyVolumePath(path))
            if(path in deleted)return false
            val ref = entries[path] ?: run {
                val state = path == stateName(true) || path == stateName(false)
                if (!legacyFallback || (!state && !legacyStateFound)) return false
                val found = store.read(path, target)
                if (state && found) legacyStateFound = true
                return found
            }
            val local = staged[ref.path] ?: cachedReads[ref.path]
            if(local!=null)local.copyTo(target,true)
            else if (ref.path in invalid) return false
            else if(!store.read(ref.path,target))throw BackupFailure("历史备份数据缺失，未恢复任何内容")
            if(target.length()!=ref.bytes || BackupArchive.sha(target)!=ref.hash)throw BackupFailure("历史备份数据校验失败，未恢复任何内容")
            if (local == null && ref.path in sharedPaths) {
                cachedReads[ref.path] = target.copyTo(File(work, "verified-${ref.hash}"), overwrite = true)
            }
            checked[ref.path] = true
            if(path.endsWith(".enc") && !BackupEncryption.isEncrypted(target))throw BackupFailure("加密备份格式不正确")
            return true
        }
        // 日志只会询问实际变更的日期。刚刚读取并验过哈希的对象可直接复用。
        override fun exists(path: String): Boolean {
            if (path in deleted) return false
            val ref = entries[path] ?: return legacyFallback && legacyStateFound && store.exists(path)
            return ref.path in staged || ref.path !in invalid && checked.getOrPut(ref.path) {
                allocate != null || store.exists(ref.path)
            }
        }
        override fun put(path: String, source: File) {
            require(legacyVolumePath(path))
            val hash = BackupArchive.sha(source)
            val objectName = entries[path]?.takeIf { it.hash == hash }?.path ?: allocate?.invoke(hash) ?: "objects/$hash.bin"
            val file = File(work,hash)
            if(!file.exists())source.copyTo(file)
            staged[objectName]=file
            entries[path]=Ref(path,objectName,file.length(),hash);deleted.remove(path)
        }
        fun freeze(path: String): Ref {
            entries[path]?.let { return it }
            val file = File(work,"freeze-${UUID.randomUUID()}")
            check(read(path,file));put(path,file);file.delete()
            return entries.getValue(path)
        }
        override fun delete(path: String) { entries.remove(path);deleted.add(path) }
        override fun copy(from: String, to: String) { entries[to]=freeze(from).copy(logical=to);deleted.remove(to) }
        override fun legacy() = emptyList<String>()
    }
    fun latest(store: VolumeStore, work: File): VolumeStore {
        val point = list(store).firstOrNull() ?: return store
        return selected(store,point.name,work)
    }
    fun selected(store: VolumeStore, name: String, work: File): VolumeStore = View(store,load(store,name,work).refs,work)
    fun summary(store: VolumeStore, work: File, passphrase: String?): BackupSummary? {
        val point = list(store).firstOrNull()
        return if(point!=null)load(store,point.name,work).summary() else DayVolumes.readState(store,work,passphrase)?.summary()
    }
    fun sync(context: Context, database: CaptureDatabase, store: VolumeStore, work: File,
        passphrase: String?, keep: Int = 7, now: Long = System.currentTimeMillis(),
        pending: PendingWebDavBackup? = null, checkActive: () -> Unit = {}, onSweep: (Long) -> Unit = {}): BackupSummary {
        require(keep in setOf(1,3,7,30));work.mkdirs()
        val previous = list(store)
        val head = previous.firstOrNull()
        val batch = pending?.load(work) { BackupSettings.recoveryForBackup(context) }
        val committed = batch?.let { previous.firstOrNull { historyId(it.name) == historyId(batch.name) } }
        if (committed != null) {
            val point = load(store, committed.name, work)
            checkNotNull(pending).clear()
            finish(store, point, previous, keep, work, now, pending, onSweep)
            return point.summary()
        }
        val inventory = pending?.let { store.objectInventory() }
        val base = if (batch == null) head?.let { load(store, it.name, work) } else load(batch.name, batch.manifest)
        val invalid = if (batch != null) {
            val original = checkNotNull(base)
            // 恢复点内容独立于原来的基准。保留对象与批次 ID，只调整发布顺序。
            val at = maxOf(original.at, (head?.at ?: 0L) + 1)
            val name = original.name.replace("resound-point-${original.at}-", "resound-point-$at-")
            val manifest = if (at == original.at) batch.manifest else File(work, "point-rebased").apply {
                writeText(JSONObject(batch.manifest.readText()).put("at", at).toString())
            }
            val point = load(name, manifest)
            val missing = checkNotNull(pending).publish(store, batch, point, manifest, checkNotNull(inventory), work, false, checkActive)
            if (missing.isEmpty()) {
                finish(store, point, previous, keep, work, now, pending, onSweep)
                return point.summary()
            }
            missing
        } else if (base != null && inventory != null) checkNotNull(pending).damaged(store, base.refs, inventory, work)
        else emptySet()

        val saved = if (batch == null) emptyMap() else checkNotNull(base).refs.mapNotNull { ref ->
            batch.objectFile(ref.path)?.let { ref.path to it }
        }.toMap()
        val repair = base?.refs.orEmpty().filter { it.path in invalid }.mapTo(mutableSetOf()) { it.logical }
        val time = maxOf(now, (head?.at ?: 0L) + 1, (base?.at ?: 0L) + 1)
        // 旧可变日卷从本地数据库生成，避免进入逐卷 HEAD/GET 后，未落盘就耗尽额度。
        val view = View(store, base?.refs.orEmpty(), File(work, "objects").apply { mkdirs() },
            base == null && pending == null, inventory?.let(store::allocateObjects), invalid, saved)
        val summary = DayVolumes.sync(context, database, view, File(work, "generate"), passphrase, time,
            checkActive = checkActive, repair = repair)
        val state = requireNotNull(DayVolumes.readState(view,work,passphrase))
        val names = mutableListOf(stateName(summary.encrypted))
        for(key in listOf("days","features")) {
            val array = state.manifest.getJSONArray(key)
            repeat(array.length()) { names += array.getJSONObject(it).getString("path") }
        }
        val refs = names.distinct().map(view::freeze)
        val published = base?.refs.orEmpty().mapTo(mutableSetOf()) { it.path } - invalid - saved.keys
        val referenced = refs.mapTo(mutableSetOf()) { it.path }
        val uploads = view.staged.filterKeys { it in referenced && (it !in published || view.missing(it)) }
        val uploaded = uploads.values.sumOf { it.length() }
        val bytes = refs.distinctBy { it.path }.sumOf { it.bytes }
        val id = UUID.randomUUID().toString().replace("-","").take(12)
        val name = "history/resound-point-$time-$bytes-$id-${if(summary.encrypted) "e" else "p"}.json"
        val obj = JSONObject().put("format",39).put("at",time).put("bytes",bytes).put("uploaded",uploaded)
            .put("days",summary.days).put("encrypted",summary.encrypted).put("refs",JSONArray().apply {
                refs.forEach { put(JSONObject().put("logical",it.logical).put("path",it.path).put("bytes",it.bytes).put("sha256",it.hash)) }
            })
        val file = File(work,"point.json").apply { writeText(obj.toString()) }
        // 唯一名称最后发布；失败时旧恢复点和其引用的数据始终不变。
        if (pending == null) {
            uploads.forEach { (path, source) -> store.put(path, source) }
            store.put(name, file)
        } else {
            val prepared = pending.prepare(name, file, uploads)
            val missing = pending.publish(store, prepared, load(name, file), file, checkNotNull(inventory), work, batch == null, checkActive)
            if (missing.isNotEmpty()) throw BackupFailure("网盘有分卷缺失，稍后补传", true)
        }
        val point = load(name, file)
        finish(store, point, previous, keep, work, now, pending, onSweep)
        return point.summary()
    }

    private fun finish(store: VolumeStore, point: Point, previous: List<RemoteBackup>, keep: Int, work: File,
        now: Long, pending: PendingWebDavBackup?, onSweep: (Long) -> Unit) {
        val current = requireNotNull(metadata(point.name))
        try {
            val marker=File(work,"gc.json")
            val remoteSweep = if(store.read(GC_MARKER,marker) && marker.length() in 1..128)
                runCatching { JSONObject(marker.readText()).getLong("completed") }.getOrNull() else null
            val last = listOfNotNull(remoteSweep, pending?.lastSweep()).filter { it <= now }.maxOrNull()
            val due = last == null || now-last >= 7*GRACE
            val cleanupStart = System.nanoTime()
            cleanup(store,(listOf(current)+previous).distinctBy { it.name },keep,work,now,due,pending != null)
            if(due) {
                pending?.completedSweep(now)
                marker.writeText(JSONObject().put("completed",now).toString())
                store.put(GC_MARKER,marker)
                onSweep(System.nanoTime()-cleanupStart)
            }
        }
        catch (_: WebDavRateLimit) {
            // 发布已经完成。保留上一次清理水位，下次重新计算引用集合。
        }
        catch(e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (pending == null) throw BackupFailure("备份已保存，但旧备份清理未完成，下次备份时重试",true)
            app.resound.diagnostics.FailureNotes.record("backup/webdav-cleanup", e)
        }
    }
    private fun cleanup(store: VolumeStore, known: List<RemoteBackup>, keep: Int, work: File, now: Long, sweep: Boolean, webDav: Boolean) {
        if (webDav && !sweep && known.size <= keep) return
        val points = (known + list(store)).distinctBy { it.name }.sortedByDescending { it.at }
        val retained = points.take(keep)
        // 先读完保留点，避免清单损坏时误清理它引用的数据。
        val live = if (sweep || !webDav && points.size > keep) retained.flatMap { load(store,it.name,work).refs }.map { it.path }.toSet() else emptySet()
        points.drop(keep).forEach { store.delete(it.name) }
        if (!sweep) return
        // 给未完成上传和中断重试留一天宽限；下次备份自动清掉不再被引用的旧对象。
        store.files("objects").filter { it.path !in live && objectPath(it.path) && it.modifiedAt>0 && it.modifiedAt<=now-GRACE }
            .forEach { store.delete(it.path) }
        // 用户明确要求删除旧格式；只清理命名规则认可的 ZIP，其他文件不动。
        store.legacy().filter { BackupNames.metadata(it)!=null }.forEach(store::delete)
    }
}
