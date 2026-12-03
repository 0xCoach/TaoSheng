package app.resound.importer

import app.resound.data.TranscribeDao
import app.resound.transcribe.IMPORT_RETENTION
import java.io.File

/** 编码前登记目标文件；保留入库失败或进程退出留下的记录，供后台按原有三天宽限回收。 */
internal class ImportOrphans(private val audio: File) {
    private val pending = File(audio.parentFile, audio.name + "-pending")
    private val migrated = File(pending.parentFile, pending.name + ".indexed")
    private fun remember(name: String): File {
        check(pending.isDirectory || pending.mkdirs())
        return File(pending,name).also { check(it.exists() || it.createNewFile()) }
    }
    fun begin(base: File) = listOf("ogg","m4a").map { remember(base.name + "." + it) }
    suspend fun clean(dao: TranscribeDao, now: Long) {
        if (!migrated.exists()) {
            if (audio.isDirectory) for (file in checkNotNull(audio.listFiles())) {
                if (file.isFile && !dao.hasImportPath(file.path,file.path)) remember(file.name)
            }
            check(migrated.exists() || migrated.createNewFile())
        }
        if (!pending.isDirectory) return
        for (marker in checkNotNull(pending.listFiles())) {
            val file = File(audio,marker.name)
            if (!file.exists()) {
                if (now-marker.lastModified()>=IMPORT_RETENTION) marker.delete()
                continue
            }
            if (dao.hasImportPath(file.path,file.path)) marker.delete()
            else if (now-file.lastModified()>=IMPORT_RETENTION && file.delete()) marker.delete()
        }
    }
}
