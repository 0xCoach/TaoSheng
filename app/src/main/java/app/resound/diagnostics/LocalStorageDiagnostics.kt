package app.resound.diagnostics

import android.content.Context
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** 在问题记录的 IO 线程上统计文件元数据。 */
internal class LocalStorageDiagnostics(
    private val context: Context,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private data class Entry(val label: String, val bytes: Long?, val detail: String = "")
    private class ScanTimeout : Exception()

    fun dump(): String {
        val deadline = nanoTime() + TOTAL_TIMEOUT_NS
        val entries = mutableListOf<Entry>()
        val database = context.getDatabasePath("capture.db").toPath()
        val databaseNames = listOf("capture.db", "capture.db-wal", "capture.db-shm")
        for (name in databaseNames) {
            val label = "databases / $name"
            val problem = scan(label, deadline) { checkTime ->
                val attributes = attributes(database.resolveSibling(name))
                checkTime()
                entries += Entry(label, attributes?.takeIf { it.isRegularFile }?.size() ?: 0L)
            }
            if (problem != null) entries += problem
        }

        val files = context.filesDir.toPath()
        val segmentsLabel = "filesDir / segments"
        val segmentsFailure = scan(segmentsLabel, deadline) { checkTime ->
            entries += measure(files.resolve("segments"), segmentsLabel, segments = true, checkTime)
        }
        if (segmentsFailure != null) entries += segmentsFailure

        val roots = listOf(
            "filesDir" to files,
            "noBackupFilesDir" to context.noBackupFilesDir.toPath(),
            "cacheDir" to context.cacheDir.toPath(),
            "databases" to database.parent,
        )
        for ((label, root) in roots) {
            val directories = mutableListOf<Path>()
            var smallFileBytes = 0L
            val problem = scan(label, deadline) { checkTime ->
                if (attributes(root)?.isDirectory == true) Files.newDirectoryStream(root).use { children ->
                    for (child in children) {
                        checkTime()
                        val name = child.fileName.toString()
                        if ((label == "databases" && name in databaseNames) || (label == "filesDir" && name == "segments")) continue
                        val metadata = attributes(child) ?: continue
                        when {
                            metadata.isDirectory -> directories.add(child)
                            metadata.isRegularFile && metadata.size() >= LARGE_FILE_BYTES ->
                                entries += Entry("$label / 大文件", metadata.size())
                            metadata.isRegularFile -> smallFileBytes += metadata.size()
                        }
                    }
                }
                checkTime()
            }
            if (problem != null) entries += problem
            if (smallFileBytes > 0) entries += Entry("$label / 小文件合计", smallFileBytes)
            for (directory in directories) {
                val name = directory.fileName.toString().replace(controlCharacters, "?")
                val directoryLabel = "$label / $name"
                val failure = scan(directoryLabel, deadline) { checkTime ->
                    entries += measure(directory, directoryLabel, segments = false, checkTime)
                }
                if (failure != null) entries += failure
            }
        }

        return buildString {
            for (entry in entries.sortedWith(compareByDescending<Entry> { it.bytes ?: -1L }.thenBy { it.label })) {
                val size = entry.bytes?.let { "$it 字节" } ?: entry.detail
                val detail = if (entry.bytes != null) entry.detail else ""
                appendLine("${entry.label}  $size$detail")
            }
            val total = entries.sumOf { it.bytes ?: 0L }
            val label = if (entries.any { it.bytes == null }) "已统计合计" else "合计"
            append("$label  $total 字节")
        }
    }

    private fun measure(directory: Path, label: String, segments: Boolean, checkTime: () -> Unit): Entry {
        var bytes = 0L
        val days = mutableSetOf<String>()
        Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkTime()
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkTime()
                if (attrs.isRegularFile) {
                    bytes += attrs.size()
                    if (segments && attrs.size() > 0 && file.fileName.toString().substringAfterLast('.') in audioExtensions) {
                        val relative = directory.relativize(file)
                        if (relative.nameCount > 1) {
                            val day = relative.getName(0).toString()
                            if (day !in days && isDate(day)) days += day
                        }
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                checkTime()
                if (exc !is NoSuchFileException) throw exc
                return FileVisitResult.CONTINUE
            }
        })
        checkTime()
        return Entry(label, bytes, if (segments) "（${days.size} 天）" else "")
    }

    private fun scan(label: String, deadline: Long, block: (() -> Unit) -> Unit): Entry? {
        val itemDeadline = minOf(deadline, nanoTime() + ITEM_TIMEOUT_NS)
        val checkTime = { if (nanoTime() >= itemDeadline) throw ScanTimeout() }
        return try {
            checkTime()
            block(checkTime)
            null
        } catch (_: ScanTimeout) {
            Entry(label, null, "统计超时")
        } catch (_: IOException) {
            Entry(label, null, "统计失败")
        } catch (_: DirectoryIteratorException) {
            Entry(label, null, "统计失败")
        } catch (_: SecurityException) {
            Entry(label, null, "统计失败")
        }
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }

    private fun isDate(day: String): Boolean = try {
        LocalDate.parse(day)
        true
    } catch (_: DateTimeParseException) { false }

    private companion object {
        const val LARGE_FILE_BYTES = 1024L * 1024L
        const val ITEM_TIMEOUT_NS = 800_000_000L
        const val TOTAL_TIMEOUT_NS = 2_500_000_000L
        val controlCharacters = Regex("\\p{Cntrl}")
        val audioExtensions = setOf("ogg", "m4a")
    }
}
