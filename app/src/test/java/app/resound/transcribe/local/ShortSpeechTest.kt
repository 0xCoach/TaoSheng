package app.resound.transcribe.local

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.DeflaterOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ShortSpeechTest {
    private val base = NpuModels.forSoc("SM8650")!!.spec()
    private val short = ShortSpeech.forDevice("SM8650-AC", base)!!

    @Test fun routeUsesActualSnippedFramesAndSafetyMargin() {
        assertFalse(short.fits(399))
        assertTrue(short.fits(111759))
        assertEquals(116, senseVoiceFrames(111759))
        assertFalse(short.fits(111760))
        assertEquals(133, senseVoiceFrames(128000))
        assertFalse(short.fits(128000))
        assertFalse(short.fits(PauseChunks.LIMIT))
        assertNull(ShortSpeech.forDevice("SM8750", base))
        assertNull(ShortSpeech.forDevice("SM8650", base.copy(modelHash="wrong")))
    }

    @Test fun separateContextAndCacheButSameTokens() {
        val spec = short.spec(base)
        val dir = File("model")
        val lang = LocalAsrLanguage.Auto
        assertNotEquals(localRecognizerKey(spec,dir,lang),localRecognizerKey(base,dir,lang))
        val config = localRecognizerConfig(LocalBackend.Npu,lang,spec,dir,"libs").modelConfig
        assertEquals("qnn",config.provider)
        assertEquals("model/tokens.txt",config.tokens)
        assertEquals("model/short-133.bin",config.senseVoice.qnnConfig.contextBinary)
        assertEquals(config.senseVoice.model,config.senseVoice.qnnConfig.contextBinary)
    }

    @Test fun fallbackOnlyOnceAndDoesNotSwallowCancellation() {
        val log = mutableListOf<String>()
        runBlocking {
            assertEquals("ok",tryShortOrBase({ log.add("short"); throw UnsatisfiedLinkError() },
                { log.add("disable") }, { log.add("base"); "ok" }))
            assertEquals(listOf("short","disable","base"), log)
            try {
                tryShortOrBase<Unit>({ throw CancellationException() }, { fail() }, { fail() })
                fail()
            } catch (_: CancellationException) { }
        }
    }

    private val source = ByteArray(256) { it.toByte() }
    private val extra = ByteArray(128) { 17 }
    private val expected = source.copyOfRange(128,256) + extra
    private fun digest(a:ByteArray) = MessageDigest.getInstance("SHA-256").digest(a)
    private fun hash(a:ByteArray) = digest(a).joinToString("") { "%02x".format(it) }
    private fun compress(a:ByteArray) = ByteArrayOutputStream().let {
        DeflaterOutputStream(it).use { z -> z.write(a) }
        it.toByteArray()
    }
    private fun buffer(n:Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    private fun patch(offset:Int=128, literal:ByteArray=extra, version:Int=1):ByteArray {
        val ops = compress(buffer(16).putInt(offset).putInt(128).putInt(-1).putInt(128).array())
        val raw = compress(literal)
        val header = buffer(120).put("TSQDELTA".toByteArray())
        listOf(version,8650,20240717,8,500,133,256,256,2,128,ops.size,raw.size).forEach { header.putInt(it) }
        return header.put(digest(source)).put(digest(expected)).array() + ops + raw
    }
    private fun install(dir:File, patch:ByteArray, pin:String=hash(patch)) {
        requireNotNull(short.delta).copy(baseBytes=256,baseHash=hash(source),bytes=256,hash=hash(expected),
            patchBytes=patch.size,patchHash=pin).install(File(dir,"in"),File(dir,"out"),patch.inputStream())
    }
    private fun fixture(block:(File)->Unit) {
        val dir=Files.createTempDirectory("short-speech").toFile()
        try { File(dir,"in").writeBytes(source); File(dir,"out").writeText("old"); block(dir) }
        finally { dir.deleteRecursively() }
    }
    @Test fun atomicReplace() = fixture { dir ->
        install(dir,patch())
        assertArrayEquals(expected,File(dir,"out").readBytes())
        assertArrayEquals(source,File(dir,"in").readBytes())
    }
    @Test fun refuseBadDigestsAndPreserveExistingModel() = fixture { dir ->
        assertThrows(IllegalArgumentException::class.java) { install(dir,patch(), "wrong") }
        assertThrows(IllegalArgumentException::class.java) { install(dir,patch(literal=ByteArray(128))) }
        File(dir,"in").writeBytes(ByteArray(256))
        assertThrows(IllegalArgumentException::class.java) { install(dir,patch()) }
        assertEquals("old",File(dir,"out").readText())
        assertFalse(File(dir,"out.part").exists())
    }
    @Test fun rejectUnsupportedHeaderRangeAndTrailingData() = fixture { dir ->
        for (bad in listOf(patch(version=2),patch(Int.MAX_VALUE),patch(-2),patch(literal=extra+extra),patch()+0.toByte())) {
            assertThrows(IllegalArgumentException::class.java) { install(dir,bad) }
        }
        assertEquals("old",File(dir,"out").readText())
    }
}
