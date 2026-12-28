package app.resound.capture

import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** 暂存名带上录音开始时的偏移秒数。编码、补存和删除共用路径，不额外写一份索引。 */
internal class SegmentPaths(private val root: File, private val legacyNames: Set<String> = emptySet()) {
    private companion object {
        val clock = DateTimeFormatter.ofPattern("HH-mm-ss-SSS", Locale.ROOT)
        val extensions = listOf(".ogg", ".m4a")
    }

    // 缓存只归当前批次所有，不把历史目录或已删除路径留在常驻的保存任务中。
    private val days = mutableMapOf<LocalDate, Map<String, List<File>>>()

    fun batch(names: Sequence<String>): SegmentPaths {
        val legacy = names.filterNot { "_z" in it }.toHashSet()
        return if (legacy.isEmpty()) this else SegmentPaths(root, legacy)
    }

    fun newName(start: Long): String {
        val offset = ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(start))
        return "${start}_${UUID.randomUUID()}_z${offset.totalSeconds}"
    }

    private fun offset(name: String) = name.substringAfterLast("_z", "").toIntOrNull()?.let(ZoneOffset::ofTotalSeconds)

    fun target(name: String): File {
        val start = Instant.ofEpochMilli(name.substringBefore('_').toLong())
        val local = start.atZone(offset(name) ?: ZoneId.systemDefault())
        return File(root, "${local.toLocalDate()}/${local.format(clock)}_$name")
    }

    fun existing(name: String, target: File): File? {
        for (ext in extensions) {
            val file = File(target.path + ext)
            if (file.isFile && file.length() > 0) return file
        }
        if (offset(name) == null) {
            return legacyFiles(name).firstOrNull { it.extension != "part" && it.isFile && it.length() > 0 }
        }
        return null
    }

    fun deleteEncoded(name: String) {
        if (offset(name) == null) {
            legacyFiles(name).forEach { Files.deleteIfExists(it.toPath()) }
        } else {
            val target = target(name)
            for (ext in extensions) {
                Files.deleteIfExists(File(target.path + ext).toPath())
                Files.deleteIfExists(File(target.path + ext + ".part").toPath())
            }
        }
    }

    // 旧文件没有偏移。任何时区下的本地日期都在 UTC 日期的前后一天内。
    private fun legacyFiles(name: String): List<File> {
        val day = Instant.ofEpochMilli(name.substringBefore('_').toLong()).atOffset(ZoneOffset.UTC).toLocalDate()
        return buildList {
            for (delta in -1L..1L) {
                val date = day.plusDays(delta)
                val matches = if (name in legacyNames) days.getOrPut(date) { index(date, legacyNames) }
                    else index(date, setOf(name))
                addAll(matches[name].orEmpty())
            }
        }
    }

    private fun index(day: LocalDate, names: Set<String>): Map<String, List<File>> {
        val folder = root.toPath().resolve(day.toString())
        if (Files.notExists(folder)) return emptyMap()
        val matches = mutableMapOf<String, MutableList<File>>()
        Files.newDirectoryStream(folder).use { paths ->
            for (path in paths) {
                val file = path.fileName.toString().removeSuffix(".part")
                if (file.indexOf('_') != 12) continue // HH-mm-ss-SSS_片段编号.扩展名
                val dot = file.lastIndexOf('.')
                if (dot <= 13 || file.substring(dot) !in extensions) continue
                val name = file.substring(13, dot)
                if (name in names) matches.getOrPut(name) { mutableListOf() }.add(path.toFile())
            }
        }
        return matches
    }
}
