package app.resound.backup

import org.json.JSONObject
import java.io.File

/** 目录改名是本机提交点。只保留待发密文（或明文模式的 ZIP）和原样的恢复点。 */
internal class PendingWebDavBackup(private val root: File, private val destination: String, private val passphrase: String? = null) {
    private val batch = File(root, "ready")
    var percent = 0
        private set

    // 有些网盘拒绝 MOVE 覆盖已有清理标记。只在整轮删除完成后记下本机水位。
    private val sweep = File(root, "last-sweep")
    fun lastSweep(): Long? = if (sweep.isFile) sweep.readText().toLongOrNull() else null
    fun completedSweep(now: Long) {
        val next = File(root, "last-sweep-next")
        next.writeText(now.toString())
        check(next.renameTo(sweep))
    }

    // 按恢复点保存服务器的修改标识。目录项含修改标识时，有变化的同长度对象才回读。
    private val index = File(root, "inventory")
    fun reusableHead(store: VolumeStore, head: String, files: List<VolumeFile>, work: File): Boolean {
        if (!index.isFile) return true
        val snapshot = JSONObject(index.readText())
        if (snapshot.optString("point") != head) return true
        val previous = snapshot.getJSONObject("objects")
        val probe = File(work, "check-existing")
        for (file in files) {
            if (previous.has(file.path) && previous.getString(file.path) != revision(file)) {
                if (!store.read(file.path, probe) || BackupArchive.sha(probe) != file.path.substringAfter('/').removeSuffix(".bin")) return false
            }
        }
        return true
    }

    private fun revision(file: VolumeFile) = file.etag ?: file.modifiedAt.toString()

    fun prepare(name: String, point: File, objects: Map<String, File>, base: String?, now: Long) {
        percent = 0
        check(!batch.exists())
        val stage = File(root, "building")
        check(stage.deleteRecursively() && stage.mkdirs())
        for ((path, file) in objects) {
            require(objectPath(path))
            check(file.renameTo(File(stage, path.substringAfter('/'))))
        }
        point.copyTo(File(stage, "point"))
        File(stage, "batch").writeText(JSONObject().put("name", name).put("base", base.orEmpty())
            .put("destination", destination).put("created", now).put("pointHash", BackupArchive.sha(point)).toString())
        check(stage.renameTo(batch))
    }

    fun publish(store: VolumeStore, head: String?, now: Long, work: File, knownFiles: List<VolumeFile>? = null): Boolean {
        if (!batch.exists()) return false
        val info = JSONObject(File(batch, "batch").readText())
        val name = info.getString("name")
        require(historyPath(name))
        if (info.getString("destination") != destination || info.getString("base") != head.orEmpty() ||
            now - info.getLong("created") !in 0 until 7 * 86400000L) {
            clear()
            return false
        }
        val point = File(batch, "point")
        check(BackupArchive.sha(point) == info.getString("pointHash"))
        val manifest = JSONObject(point.readText())
        val refs = manifest.getJSONArray("refs")
        if (knownFiles == null) {
            val encrypted = manifest.getBoolean("encrypted")
            val matches = encrypted == (passphrase != null) && (!encrypted || run {
                val state = (0 until refs.length()).map(refs::getJSONObject).single { it.getString("logical") == "resound-state.zip.enc" }
                val probe = File(work, "pending-state")
                try {
                    BackupEncryption.decrypt(File(batch, state.getString("path").substringAfter('/')), probe, passphrase, null)
                    true
                } catch (e: BackupFailure) {
                    if (e.human != "口令不对") throw e
                    false
                } finally { probe.delete() }
            })
            if (!matches) { clear(); return false }
        }
        val sizes = (0 until refs.length()).map(refs::getJSONObject).associate { it.getString("path") to it.getLong("bytes") }
        val files = knownFiles ?: store.files("objects")
        val inventory = files.associateBy { it.path }
        if (knownFiles == null && head != null && !reusableHead(store, head, files, work)) {
            clear()
            return false
        }
        // 若另一个客户端删了继承对象，丢弃旧计划并从当前数据库重新生成。
        if (sizes.any { (path, bytes) -> inventory[path]?.bytes != bytes && !File(batch, path.substringAfter('/')).isFile }) {
            clear()
            return false
        }
        val candidates = sizes.keys.filter { File(batch, it.substringAfter('/')).isFile }
        val checked = File(batch, "verified")
        val verified = if (checked.exists()) checked.useLines { lines ->
            lines.mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }
                .associate { it.optString("path") to it.optString("revision") }
        } else emptyMap()
        val probe = File(work, "verify-object")
        var finished = 0
        for (path in candidates) {
            require(objectPath(path))
            val source = File(batch, path.substringAfter('/'))
            val hash = source.nameWithoutExtension
            val remote = inventory[path]
            val stamp = remote?.let(::revision)
            val sameSize = remote?.bytes == sizes[path]
            // 同名未确认对象可能是一次断开的 PUT，即使长度相同也要比较内容。
            val reusable = sameSize && ((stamp != null && verified[path] == stamp) ||
                (store.read(path, probe) && BackupArchive.sha(probe) == hash))
            if (!reusable) {
                check(source.length() == sizes[path] && BackupArchive.sha(source) == hash)
                store.put(path, source)
            } else if (verified[path] != stamp) {
                checked.appendText(JSONObject().put("path", path).put("revision", stamp).toString() + "\n")
            }
            finished++
            percent = finished * 100 / candidates.size
        }
        val finalFiles = store.files("objects").associateBy { it.path }
        check(sizes.all { (path, size) -> finalFiles[path]?.bytes == size })
        val revisions = JSONObject()
        sizes.keys.forEach { revisions.put(it, revision(finalFiles.getValue(it))) }
        val next = File(root, "inventory-next")
        next.writeText(JSONObject().put("point", name).put("objects", revisions).toString())
        store.put(name, point)
        check(next.renameTo(index))
        clear()
        return true
    }

    private fun clear() {
        val retired = File(root, "retired")
        check(retired.deleteRecursively() && batch.renameTo(retired))
        check(retired.deleteRecursively())
    }
}
