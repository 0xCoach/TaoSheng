package app.resound.net

import app.resound.transcribe.*
import io.ktor.client.engine.mock.*
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** 同一段录音回退重发（verbose_json → json，或去掉 definition 热词）时，落账钩子只能触发一次。 */
class CustomAsrReserveOnceTest {
    private val upload = AudioUpload("a.wav", "wav", 2) { it(byteArrayOf(1, 2)) }
    private val url = "https://synthetic.invalid/asr"

    private suspend fun recognize(engine: MockEngine, reserved: () -> Unit, diarized: Boolean = false): AsrResult {
        val client = networkClient(engine, NetworkTimeouts(1000, 1000, 1000))
        return try {
            customRecognize(client, listOf(url), "", emptyList(), upload, 1000, "diarize", null, "boundary", reserved,
                speakerFormat = if (diarized) CustomSpeakerFormat.Diarized else CustomSpeakerFormat.Auto,
                hotwords = if (diarized) listOf("巴塘") else emptyList())
        } finally { client.close() }
    }

    @Test fun formatFallbackReservesAudioOnlyOnce(): Unit = runBlocking {
        var reserved = 0
        val engine = MockEngine { request ->
            if (request.body.toByteArray().decodeToString().contains("verbose_json")) respond("response_format", HttpStatusCode.BadRequest)
            else respond("""{"text":"成功"}""")
        }
        assertEquals("成功", recognize(engine, { reserved++ }).sentences.single().text)
        assertEquals("同一段录音只落账一次", 1, reserved)
    }

    @Test fun droppingPhraseListReservesAudioOnlyOnce(): Unit = runBlocking {
        CustomPhraseList.resetForTest()
        var reserved = 0
        val engine = MockEngine { request ->
            if (request.body.toByteArray().decodeToString().contains("definition")) respond("Unrecognized request argument: definition", HttpStatusCode.BadRequest)
            else respond("""{"segments":[{"start":0,"end":1,"text":"巴塘","speaker":"A"}]}""")
        }
        assertEquals("巴塘", recognize(engine, { reserved++ }, diarized = true).sentences.single().text)
        assertEquals("同一段录音只落账一次", 1, reserved)
    }
}
