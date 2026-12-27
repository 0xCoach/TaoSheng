package app.resound.storage

import app.resound.transcribe.local.LocalBackend
import app.resound.transcribe.local.LocalBackend.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageUsage376Test {
    @get:Rule val temp = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private val started = now - 10 * 3_600_000L
    private val old = started - 86_400_000L
    private val roots by lazy { StorageRoots(temp.newFolder("files"), temp.newFolder("private"), temp.newFolder("cache"), temp.newFolder("databases")) }
    private val usage by lazy { StorageUsage(roots, started) { now } }

    private fun put(root: File, path: String, bytes: Int, at: Long = old) = File(root, path).apply {
        parentFile!!.mkdirs(); writeBytes(ByteArray(bytes)); check(setLastModified(at)); if (parentFile != root) parentFile!!.setLastModified(at)
    }

    @Test fun kindsAddUpToTheTotal() = runBlocking {
        put(roots.files, "segments/2027-01-01/a.ogg", 1000); put(roots.files, "night/1/a.ogg", 200)
        put(roots.private, "asr-models/x/model.onnx", 3000); put(roots.databases, "capture.db", 700)
        put(roots.files, "pre-update/0001/databases/capture.db", 600); put(roots.private, "before-restore/a.zip", 50)
        put(roots.cache, "official-assets/k", 30); put(roots.cache, "agent-link/pack", 9); put(roots.files, "push-state/s", 11)
        val r = usage.measure()
        assertEquals(mapOf(StorageKind.Audio to 1200L, StorageKind.Models to 3000L, StorageKind.Records to 700L,
            StorageKind.Safety to 650L, StorageKind.Cache to 30L, StorageKind.Other to 20L), r.sizes)
        assertEquals(5600L, r.total)
    }

    @Test fun cacheKeepsEverythingStillNeeded() = runBlocking {
        val gone = listOf(put(roots.cache, "official-assets/k", 1, now), put(roots.cache, "problem-reports/a.txt", 2),
            put(roots.cache, "night-share/a.mp4", 4), put(roots.cache, "asr-1.pcm", 8), put(roots.cache, "resound-diagnostics-a.txt", 16, started + 1))
        val kept = listOf(put(roots.cache, "problem-reports/new.txt", 1, now - 1000), put(roots.cache, "asr-2.pcm", 1, started + 1),
            put(roots.cache, "exports/a/a.m4a", 1), put(roots.cache, "agent-link/a", 1), put(roots.cache, "import/a.wav", 1),
            put(roots.cache, "speaker-campplus.onnx", 1), put(roots.files, "push-state/a", 1), put(roots.files, "segments/d/a.ogg", 1),
            put(roots.databases, "capture.db", 1), put(roots.private, "asr-models/x/m", 1), put(roots.private, "before-restore/a.zip", 1))
        assertEquals(31L, usage.clearCache())
        gone.forEach { assertFalse(it.path, it.exists()) }
        kept.forEach { assertTrue(it.path, it.exists()) }
    }

    @Test fun safetyKeepsTheCopyJustMade() = runBlocking {
        val before = put(roots.files, "pre-update/${"%019d".format(old)}/databases/capture.db", 10)
        val fresh = put(roots.files, "pre-update/${"%019d".format(now - 1000)}/databases/capture.db", 10)
        val zip = put(roots.private, "before-restore/a.zip", 5)
        val writing = put(roots.private, "before-restore/.b.part", 5)
        assertEquals(15L, usage.clearSafety())
        assertFalse(before.exists()); assertFalse(zip.exists()); assertTrue(fresh.exists()); assertTrue(writing.exists())
    }

    @Test fun theOnlyModelInUseCannotBeDeleted() {
        val both = setOf<LocalBackend>(Npu, Cpu)
        assertEquals(ModelRemoval.Spare, LocalModelStorage.removal(Cpu, both, Npu, true))
        assertEquals(ModelRemoval.Switches, LocalModelStorage.removal(Npu, both, Npu, true))
        assertEquals(ModelRemoval.Blocked, LocalModelStorage.removal(Cpu, setOf(Cpu), Cpu, true))
        assertEquals(ModelRemoval.LastBackup, LocalModelStorage.removal(Cpu, setOf(Cpu), Cpu, false))
    }
}
