package app.resound.envsound

import android.app.Application
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 替换 JNI 入口，运行真实分窗、证据验证、用户开关与会话释放。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class EnvSound306Test {
    private val requests = mutableListOf<Triple<Int, Int, Boolean>>()
    private var opened = 0
    private var closed = 0
    private var onBlock: (Int, FloatArray) -> Unit = { _, _ -> }
    private val model = EnvSoundModel({ true }) {
        opened++
        object : TinySession {
            override fun close() { closed++ }
            override fun infer(pcm: ShortArray, offset: Int, count: Int, full: Boolean): FloatArray {
                requests += Triple(offset, count, full)
                val rows = (count + 47999) / 48000
                val frames = if (full) count / 48000 else 0
                val result = FloatArray(18 + 63 * rows)
                result[0] = 1f
                result[1] = count.toFloat()
                result[2] = rows.toFloat()
                if (frames >= 2) result[3] = frames * 48000f else result[6] = -1f
                for (i in listOf(7, 8, 15, 16, 17)) result[i] = -1f
                onBlock(offset, result)
                return result
            }
        }
    }

    private suspend fun classify(samples: Int, purpose: TinyPurpose = TinyPurpose.Whole): TinyResult {
        assertTrue(model.checkReady())
        return model.classify(ShortArray(samples), purpose)
    }

    @Test fun variedWindowsAndNestedOwnersUseOneNativeSession() = runBlocking {
        model.beginBatch()
        model.beginBatch()
        try {
            repeat(12) { classify(16000 + it * 512, TinyPurpose.Gap) }
            assertEquals(1, opened)
            assertEquals((0..11).map { 16000 + it * 512 }, requests.map { it.second })
            assertTrue(requests.none { it.third })
        } finally { model.endBatch() }
        assertEquals(0, closed)
        model.endBatch()
        assertEquals(1, closed)
    }

    @Test fun cancellationAndCorruptReportsDiscardTheNativeSession() = runBlocking {
        model.beginBatch()
        try {
            onBlock = { _, _ -> throw CancellationException() }
            try { classify(480256); fail() } catch (_: CancellationException) { }
            assertEquals(1, closed)
            onBlock = { _, a -> a[18] = Float.NaN }
            try { classify(48000); fail() } catch (_: IllegalStateException) { }
            assertEquals(2, closed)
            onBlock = { _, a -> a[20 + 18] = .14f; a[21 + 18] = .6f }
            assertEquals(mapOf("Snoring" to .14f, "Cough" to .6f), classify(32000, TinyPurpose.Night).scores)
        } finally { model.endBatch() }
        assertEquals(opened, closed)
    }

    @Test fun unavailableNativeLibraryFailsClosedUntilExplicitRetry() = runBlocking {
        var opens = 0
        val broken = EnvSoundModel({ true }) { opens++; throw UnsatisfiedLinkError("fixture") }
        assertTrue(broken.checkReady())
        repeat(2) {
            try {
                broken.classify(ShortArray(32000), TinyPurpose.Night)
                fail("无法加载的库不应产生分数")
            } catch (_: TinyUnavailable) { }
        }
        assertTrue(broken.state.value is EnvModelState.Failed)
        assertEquals(1, opens)
    }

    private val settings = EnvSoundSettings(enabled = true, media = MediaMode.SkipTranscribe)
    private fun decision(t: TinyResult, me: Boolean = false, conf: EnvSoundSettings = settings) =
        EnvSoundRules.decide(EnvSoundEvidence(t.scores, tiny = t.scene), conf, me)

    private fun media(a: FloatArray) {
        a[5] = 1f; a[6] = 1f; a[7] = 0f; a[16] = 1f
        for (i in 0..5) a[18 + 63 * i + 13] = .81f
    }

    @Test fun speechThenMusicDoesNotHideTheTailOrTheConversation() = runBlocking {
        onBlock = { offset, v ->
            if (offset == 0) v[9] = 1024f
            else for (i in 0 until v[2].toInt()) v[18 + i * 63 + 13] = .95f
        }
        val d = decision(classify(479744))
        assertEquals(listOf(288000, 191744), requests.map { it.second })
        assertEquals(SegmentVerdict.Keep, d.verdict)
        assertFalse(d.skip || d.hold)
    }

    @Test fun mixedMediaRetainsSpeechAndOnlyShowsAHint() = runBlocking {
        for (guard in 0..6) {
            onBlock = { _, a ->
                media(a)
                when (guard) {
                    0 -> a[17] = 0f
                    1 -> a[4] = 1f
                    2 -> { a[7] = 1f; a[8] = 0f; a[15] = 200f }
                    3 -> a[16] = 0f
                    4 -> { a[9] = 1024f; a[18 + 11] = .91f; a[18 + 13] = 0f } // 配乐中间有一段独立人声
                    5 -> for (i in 3..5) a[18 + i * 63 + 13] = 0f // 只在开头有背景
                    6 -> a[9] = 4096f // 咳嗽
                }
            }
            val evidence = classify(288000)
            for (mode in MediaMode.entries) {
                val d = decision(evidence, conf = settings.copy(media = mode))
                assertEquals(SegmentVerdict.Keep, d.verdict)
                assertEquals(MEDIA_BACKGROUND, d.reason)
                assertFalse(d.skip || d.hold)
            }
        }
    }

    @Test fun dialogueAndLaughterFollowMediaSettingWhenSourceIsSupported() = runBlocking {
        onBlock = { _, a ->
            media(a)
            for (i in 0..5) {
                a[9 + i] = if (i == 2) 1152f else 1024f
                a[18 + i * 63 + 11] = .94f
                a[18 + i * 63 + 13] = 0f
                a[18 + i * 63 + 14] = .58f
            }
        }
        val t = classify(TinyClassifier.BLOCK)
        val skip = decision(t)
        assertTrue(skip.skip && !skip.hold)
        val hold = decision(t, conf = settings.copy(media = MediaMode.NoDigest))
        assertTrue(!hold.skip && hold.hold)
        val keep = decision(t, conf = settings.copy(media = MediaMode.Keep))
        assertEquals(SegmentVerdict.Keep, keep.verdict)
        assertTrue(!keep.skip && !keep.hold && keep.reason == MEDIA_BACKGROUND)
        assertFalse(decision(t, me = true).skip)
    }

    @Test fun anInterruptionAtTheEndOfALongProgrammeProtectsTheWholeRecording() = runBlocking {
        onBlock = { offset, a ->
            media(a)
            a[9] = 1024f
            if (offset > 0) a[17] = (TinyClassifier.BLOCK - 1).toFloat()
        }
        val t = classify(TinyClassifier.BLOCK + 117)
        assertEquals(listOf(0, 117), requests.map { it.first })
        assertFalse(decision(t).skip)
        assertFalse(decision(t, conf = settings.copy(media = MediaMode.NoDigest)).hold)
        assertEquals(MEDIA_BACKGROUND, decision(t).reason)
    }

    @Test fun onlyCompleteAndConsistentEvidenceObeysFilteringSwitches() = runBlocking {
        onBlock = { _, a -> media(a) }
        val t = classify(288001)
        assertEquals(listOf(0, 1), requests.map { it.first })
        assertTrue(decision(t).skip)
        assertFalse(decision(t, me = true).skip)
        val imported = EnvSoundRules.decide(EnvSoundEvidence(t.scores, tiny = t.scene), settings, false, mayFilter = false)
        assertEquals(SegmentVerdict.Keep, imported.verdict)
        assertEquals(MEDIA_BACKGROUND, imported.reason)
        assertTrue(decision(t, conf = settings.copy(media = MediaMode.NoDigest)).hold)
        assertFalse(decision(t, conf = settings.copy(media = MediaMode.Keep)).skip)
        onBlock = { _, a -> a[5] = 1f; a[6] = 1f }
        assertFalse(decision(classify(287999)).skip)
    }

    @Test fun isolatedGapPredictionsCannotAddLabelsOrRewriteOldRows() = runBlocking {
        onBlock = { _, a ->
            a[9] = 11f
            a[18+1] = .75f; a[18+3] = .17f; a[18+36] = .86f
        }
        val evidence = EnvSoundEvidence(emptyMap(), classify(32000,TinyPurpose.Gap).scores, 32000, 32000,
            tiny = TinyScene(false, false, false))
        val d = EnvSoundRules.decide(evidence, settings, false)
        assertTrue(d.tags.isEmpty() && d.sounds.isEmpty())
        val row = EnvSoundRow(1,1,2,"","Keep",null,"Pet","BabyCry",evidence.json(),false,false)
        assertNull(compactEnvHistoryRow(row, settings))
        assertTrue(row.view { true }.sounds.isEmpty())
        onBlock = { _, a -> a[9] = 2f; a[18+1] = .69f }
        assertFalse("Dog" in classify(32000, TinyPurpose.Gap).scores)
    }

    @Test fun clearCryIsTimedAndHonorsSwitchesWithoutAnotherInference() = runBlocking {
        onBlock = { _, a ->
            a[9] = 1f
            a[18+36] = .96f
        }
        val pcm = ShortArray(48000) { if (it % 2 == 0) 1600 else -1600 }
        val analysis = EnvSoundAnalysis({ pcm }, { x, purpose -> classify(x.size, purpose) }, { false },
            extractGaps = { EnvSoundGaps.extract(it, listOf(it.indices)) })
        val ev = analysis.analyze(File("unused")).first
        assertEquals(listOf(true, false), requests.map { it.third })
        assertEquals(100 until 600, ev.audibleMs)
        assertEquals(setOf(SpecialSound.BabyCry), EnvSoundRules.decide(ev, settings, false).sounds)
        assertTrue(EnvSoundRules.decide(ev, settings.copy(specialSounds = false), false).sounds.isEmpty())
        assertEquals(1100L until 1600L, soundInterval(ev.json(), 1000, 4000))
    }

    @Test fun gapFailureDoesNotOverrideVoiceprintOrTriggerSuppression() = runBlocking {
        onBlock = { _, a -> media(a) }
        var calls = 0
        val a = EnvSoundAnalysis({ ShortArray(288000) }, { x, purpose ->
            if (purpose == TinyPurpose.Gap) error("gap")
            classify(x.size)
        }, { calls++; true }, extractGaps = { EnvSoundGaps.Result(ShortArray(32000),32000) })
        val (ev,me) = a.analyze(File("unused"))
        assertTrue(me && ev.gapFailed)
        assertEquals(1,calls)
        assertFalse(EnvSoundRules.decide(ev,settings,me).skip)
    }
}
