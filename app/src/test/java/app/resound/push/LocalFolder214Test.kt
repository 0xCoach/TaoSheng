package app.resound.push

import java.io.*
import org.junit.Test
import org.junit.Assert.*

class LocalFolder214Test {
    private class Memory:FolderDocuments {
        val files=mutableMapOf<String,ByteArray>(); var corrupt=false; var revoked=false
        override fun size(path:String):Long? { check(!revoked); return files[path]?.size?.toLong() }
        override fun directories(path:String) {}
        override fun write(path:String):OutputStream { check(!revoked); return object:ByteArrayOutputStream(){ override fun close(){files[path]=toByteArray()} } }
        override fun read(path:String):InputStream? { check(!revoked); return files[path]?.let { if(corrupt) byteArrayOf(0).inputStream() else it.inputStream() } }
        override fun delete(path:String) {files.remove(path)}
        var rejectPublish = false
        override fun rename(from:String,to:String) {
            check(!rejectPublish || !from.endsWith(".part"))
            files[to]=files.remove(from)!!
        }
    }
    @Test fun partialIsOverwrittenReadBackAndRenamed() {
        val docs=Memory(); val store=LocalFolderStorage(docs)
        docs.files["录音/.a.ogg.part"]="old-part".toByteArray()
        val file=File.createTempFile("local214-",".ogg").apply{writeText("audio")}
        try {store.audio("录音/a.ogg",file); assertEquals(setOf("录音/a.ogg"),docs.files.keys); assertEquals("audio",docs.files.values.single().decodeToString()); assertEquals(5L,store.size("录音/a.ogg")); assertNull(store.size("录音/missing.ogg"))}
        finally {file.delete()}
    }
    @Test fun hashMismatchOrRevokedPermissionNeverPublishes() {
        val docs=Memory(); val store=LocalFolderStorage(docs)
        docs.corrupt=true
        assertEquals("文件夹不可用，请重新选择",runCatching{store.text("录音/a.txt","body")}.exceptionOrNull()?.message)
        assertFalse(docs.files.containsKey("录音/a.txt"))
        docs.corrupt=false; docs.revoked=true
        assertEquals("文件夹不可用，请重新选择",runCatching{store.size("录音/a.txt")}.exceptionOrNull()?.message)
        assertEquals("文件夹不可用，请重新选择",runCatching{store.text("录音/a.txt","body")}.exceptionOrNull()?.message)
    }
    @Test fun failedSwapKeepsOldCopyAndInterruptedSwapCanResume() {
        val docs = Memory()
        val store = LocalFolderStorage(docs)
        store.text("a.md", "旧")
        docs.rejectPublish = true
        assertThrows(PushFailure::class.java) { store.text("a.md", "新") }
        assertEquals("旧", docs.files.getValue("a.md").decodeToString())
        docs.rename("a.md", ".a.md.part.previous")
        docs.corrupt = true
        assertThrows(PushFailure::class.java) { store.text("a.md", "新") }
        assertEquals("旧", docs.files.getValue("a.md").decodeToString())
        docs.corrupt = false
        docs.rejectPublish = false
        store.text("a.md", "新")
        assertEquals(setOf("a.md"), docs.files.keys)
        assertEquals("新", docs.files.getValue("a.md").decodeToString())
    }

    @Test fun localReconciliationPreservesOldDaysRepairsMissingAndHonorsErasure() {
        val docs = Memory()
        val store = LocalFolderStorage(docs)
        val stateFile = File.createTempFile("sync", ".json").apply { delete() }
        try {
            val state = PushSyncState(stateFile)
            val sync = FolderSync(store, state)
            val today = java.time.LocalDate.of(2027, 1, 1)
            val old = MemoryFolder.dailyPath(today.minusDays(7))
            val current = MemoryFolder.dailyPath(today)
            val files = mapOf(old to "上周", current to "今天")
            sync.run(files, false, 1)
            state.folderStart = today.minusDays(6)
            docs.delete(current)
            val check = sync.run(mapOf(current to "今天"), false, 2)
            assertEquals(1, check.updated)
            assertEquals(files.keys, docs.files.keys)
            sync.run(emptyMap(), false, 3)
            assertEquals(setOf(old), docs.files.keys)
            assertEquals(0, sync.run(emptyMap(), false, 4).updated)
        } finally { stateFile.delete() }
    }

    @Test fun probeLeavesNothingAndReportsRevokedPermission() {
        val docs=Memory(); val store=LocalFolderStorage(docs)
        store.probe(); assertTrue(docs.files.isEmpty())
        docs.revoked=true
        assertEquals("文件夹不可用，请重新选择",runCatching{store.probe()}.exceptionOrNull()?.message)
    }
    @Test fun keepWhatSwitchesTextAndAudioOnly() {
        val start=PushSubscription.ForAgents.copy(lines=LinesMode.All)
        val both=start.keeping(text=true,audio=true)
        assertEquals(AudioPush.Speech,both.audio); assertEquals(LinesMode.All,both.lines)
        val audio=both.keeping(text=false,audio=true)
        assertFalse(audio.keepsText); assertEquals(AudioPush.Speech,audio.audio)
        val text=audio.keeping(text=true,audio=false)
        assertTrue(text.keepsText); assertEquals(AudioPush.Off,text.audio)
    }
}
