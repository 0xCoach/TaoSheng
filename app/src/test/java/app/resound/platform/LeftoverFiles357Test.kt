package app.resound.platform

import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.File

class LeftoverFiles357Test {
    @get:Rule val temp = TemporaryFolder()
    private val day = 86_400_000L
    private val started = 1_800_000_000_000L

    private fun folder(root: File, name: String, at: Long) = File(root, name).apply {
        mkdirs(); File(this, "content").writeText("x"); check(setLastModified(at)) }
    private fun file(root: File, name: String, at: Long) = File(root, name).apply { writeText("x"); check(setLastModified(at)) }

    @Test fun onlyWorkLeftByEarlierProcessesIsRemoved() {
        val cache = temp.newFolder("cache"); val private = temp.newFolder("private")
        val old = started - 60_000
        val names = listOf("backup-a", "resound-volumes-a", "resound-bundle-a", "resound-restore-a", "device-archive-backup-a")
        val left = names.map { folder(cache, it, old) } + listOf("resound-import-a", "resound-restore-a.download", "volume-copy-1.tmp",
            "downloads-copy-1.tmp", "device-import-k.ogg", "asr-1.pcm", "asr-test-1.ogg", "todo-voice-1.wav").map { file(cache, it, old) } +
            folder(private, "resound-restore-a", old)
        val before = File(private, "before-restore").apply { mkdirs() }
        val half = listOf(folder(before, ".a-content", old), file(before, ".a.part", old),
            file(cache, "speaker-campplus-123.part", started - day - 1))

        // 本次进程已经在用的，名字一样也不能碰。
        val current = names.map { folder(cache, it.dropLast(1) + "now", started + 1) } + folder(private, "resound-restore-now", started + 1) +
            file(cache, "asr-now.pcm", started + 1)
        // 跨进程有效的数据、模型、回滚副本和刚导出的记录都要留下。
        val kept = listOf("exports", "night-share", "official-assets", "asr-time-maps", "import", "agent-link").map { folder(cache, it, old - 9 * day) } +
            listOf("webdav-upload", "backup-restore", "backup-restore-failed", "restore-journal", "import", "asr-models").map { folder(private, it, old - 9 * day) } +
            file(cache, "speaker-campplus.onnx", old - 9 * day) + file(before, "a.zip", old - 9 * day) +
            file(cache, "resound-diagnostics-new.txt", old) + file(cache, "speaker-campplus-456.part", old)
        val shared = file(cache, "resound-diagnostics-old.txt", started - day - 1)

        LeftoverFiles.clean(cache, private, started)

        (left + half + shared).forEach { assertFalse(it.name, it.exists()) }
        (current + kept).forEach { assertTrue(it.name, it.exists()) }
    }

    @Test fun missingFoldersAreFine() = LeftoverFiles.clean(File(temp.root, "none"), File(temp.root, "none2"), started)
}
