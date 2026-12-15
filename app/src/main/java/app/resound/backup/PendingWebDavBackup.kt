package app.resound.backup

import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/** 保留原样的恢复点和实际生成的对象，续传无需再次打包或加密。 */
internal class PendingWebDavBackup(private val root: File, private val destination: String, private val passphrase: String? = null) {
    private val ready = File(root, "ready")
    private val previous = File(root, "previous")
    private val index = File(root, "inventory")
    private val sweep = File(root, "last-sweep")
    private val headChecks = File(root, "head-verified")
    private var retainedRevisions: Map<String, String>? = null

    var percent = 0
        private set

    init {
        // 重建遗失的继承对象时，进程可能停在两个目录改名之间。
        if (!ready.exists() && previous.exists()) check(previous.renameTo(ready))
    }

    fun lastSweep(): Long? = if (sweep.isFile) sweep.readText().toLongOrNull() else null
    fun completedSweep(now: Long) {
        val next = File(root, "last-sweep-next")
        next.writeText(now.toString())
        check(next.renameTo(sweep))
    }

    data class Batch(val name: String, val manifest: File, private val directory: File) {
        fun objectFile(path: String): File? {
            require(objectPath(path))
            return File(directory, path.substringAfterLast('/')).takeIf { it.isFile }
        }
        val verified = File(directory, "verified")
    }

    fun load(work: File, recovery: () -> String?): Batch? {
        if (!ready.exists()) return null
        val info = JSONObject(File(ready, "batch").readText())
        val name = info.getString("name")
        require(historyPath(name))
        if (info.getString("destination") != destination) { clear(); return null }
        val point = File(ready, "point")
        check(BackupArchive.sha(point) == info.getString("pointHash"))
        val batch = Batch(name, point, ready)
        val manifest = HistoryVolumes.load(name, point)
        if (manifest.encrypted != (passphrase != null)) { clear(); return null }
        val state = manifest.refs.single { it.logical == if (manifest.encrypted) "resound-state.zip.enc" else "resound-state.zip" }
        val archive = checkNotNull(batch.objectFile(state.path))
        val probe = File(work, "pending-state")
        return try {
            if (manifest.encrypted) BackupEncryption.decrypt(archive, probe, passphrase, null)
            // 续传会跳过整个采集阶段。码已变更时不得把旧状态当作本次备份提交。
            val previousCode = ZipFile(if (manifest.encrypted) probe else archive).use { zip ->
                val text = zip.getInputStream(zip.getEntry("secrets.json")).bufferedReader().use { it.readText() }
                BackupSettings.recoveryCode(BackupSettings.secrets(text))
            }
            if (previousCode == recovery()) batch else { clear(); null }
        } catch (e: BackupFailure) {
            if (e.human != "口令不对") throw e
            clear()
            null
        } finally { probe.delete() }
    }

    fun prepare(name: String, point: File, objects: Map<String, File>): Batch {
        percent = 0
        val stage = File(root, "building")
        check(stage.deleteRecursively() && stage.mkdirs())
        for ((path, file) in objects) {
            require(objectPath(path))
            val target = File(stage, path.substringAfterLast('/'))
            if (target.exists()) continue
            // 修复批次时，旧批次要保留到新清单落盘。
            if (file.parentFile == ready) file.copyTo(target) else check(file.renameTo(target))
        }
        point.copyTo(File(stage, "point"))
        File(ready, "verified").takeIf(File::isFile)?.copyTo(File(stage, "verified"))
        File(stage, "batch").writeText(JSONObject().put("name", name).put("destination", destination)
            .put("pointHash", BackupArchive.sha(point)).toString())
        check(previous.deleteRecursively())
        if (ready.exists()) check(ready.renameTo(previous))
        check(stage.renameTo(ready))
        check(previous.deleteRecursively())
        return Batch(name, File(ready, "point"), ready)
    }

    private fun revisions(): Map<String, String> {
        retainedRevisions?.let { return it }
        val saved = if (index.isFile) JSONObject(index.readText()).getJSONObject("objects") else JSONObject()
        return saved.keys().asSequence().associateWith(saved::getString).also { retainedRevisions = it }
    }

    private fun revision(file: VolumeFile) = file.etag ?: file.modifiedAt.toString()

    private fun proofs(file: File): Map<String, String> = if (file.isFile) file.useLines { lines ->
        lines.mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }
            .associate { it.optString("path") to it.optString("revision") }
    } else emptyMap()

    private fun remember(file: File, path: String, revision: String) {
        file.appendText(JSONObject().put("path", path).put("revision", revision).toString() + "\n")
    }

    /** 缺失或修改过的对象单独重算。被服务器截断的目录在发布时补查。 */
    fun damaged(store: VolumeStore, refs: List<HistoryVolumes.Ref>, inventory: ObjectInventory, work: File): Set<String> {
        val prior = revisions()
        val checked = proofs(headChecks)
        val probe = File(work, "check-existing")
        return refs.distinctBy { it.path }.filter { ref ->
            val remote = inventory.files[ref.path]
            when {
                remote == null -> !inventory.mayOmit(ref.path)
                remote.bytes != ref.bytes -> true
                prior[ref.path] == null || prior[ref.path] == revision(remote) -> false
                else -> {
                    val stamp = revision(remote)
                    when (checked[ref.path]) {
                        "ok:$stamp" -> false
                        "bad:$stamp" -> true
                        else -> {
                            val valid = matches(store, ref, probe)
                            remember(headChecks, ref.path, if (valid) "ok:$stamp" else "bad:$stamp")
                            !valid
                        }
                    }
                }
            }
        }.mapTo(mutableSetOf()) { it.path }
    }

    private fun matches(store: VolumeStore, ref: HistoryVolumes.Ref, probe: File): Boolean =
        store.read(ref.path, probe) && probe.length() == ref.bytes && BackupArchive.sha(probe) == ref.hash

    /** 返回远端遗失、且本机未保留原始字节的继承对象。调用方可只重建这些分卷。 */
    fun publish(store: VolumeStore, batch: Batch, point: HistoryVolumes.Point, manifest: File,
        inventory: ObjectInventory, work: File, knownGood: Boolean, checkActive: () -> Unit): Set<String> {
        val prior = revisions()
        val verified = proofs(batch.verified)
        val probe = File(work, "verify-object")
        val refs = point.refs.distinctBy { it.path }
        val revisions = JSONObject()
        val missing = mutableSetOf<String>()
        var finished = 0
        for (ref in refs) {
            checkActive()
            val path = ref.path
            val source = batch.objectFile(path)
            val remote = inventory.files[path]
            val stamp = remote?.let(::revision) ?: UNLISTED.takeIf { inventory.mayOmit(path) }
            val recorded = verified[path] ?: prior[path]
            val sameSize = remote == null || remote.bytes == ref.bytes
            val reusable = stamp != null && sameSize && when {
                inventory.uploaded(path) -> true
                stamp == recorded -> true
                source == null && remote != null && (knownGood || recorded == null) -> true
                else -> matches(store, ref, probe)
            }
            val accepted = if (reusable) stamp else if (source != null) {
                check(source.length() == ref.bytes && BackupArchive.sha(source) == ref.hash)
                store.putContentObject(path, source).also { inventory.noteUpload(path, ref.bytes, it) }
            } else {
                missing += path
                continue
            }
            if (accepted != null) {
                revisions.put(path, accepted)
                if (accepted != recorded && (source != null || !knownGood || remote == null)) {
                    remember(batch.verified, path, accepted)
                }
            }
            finished++
            percent = finished * 100 / refs.size
        }
        if (missing.isNotEmpty()) return missing
        val next = File(root, "inventory-next")
        next.writeText(JSONObject().put("point", point.name).put("objects", revisions).toString())
        store.put(point.name, manifest)
        check(next.renameTo(index))
        retainedRevisions = null
        headChecks.delete()
        clear()
        return emptySet()
    }

    fun clear() {
        val retired = File(root, "retired")
        check(retired.deleteRecursively() && ready.renameTo(retired))
        check(retired.deleteRecursively())
    }

    private companion object {
        const val UNLISTED = "verified-outside-list"
    }
}
