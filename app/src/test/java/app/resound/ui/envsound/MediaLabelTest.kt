package app.resound.ui.envsound

import android.app.Application
import app.resound.data.MemoryEventEntity
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import app.resound.envsound.*
import org.junit.Assert.*
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class MediaLabelTest {
    private val event = MemoryEventEntity(id = 5, startAt = 0, endAt = 10, scene = "其他", title = "对话",
        summary = "", pointsJson = "[]", peopleJson = "[]", place = null, emotion = null, intensity = null,
        important = false, createdAt = 0, model = "test")
    private val hint = EnvSoundRow(1, 1, 2, "", "Keep", MEDIA_BACKGROUND, "", "", "", false, false)

    @Test fun mediaHintShowsOnCardAndTranscriptWithoutSkipping() {
        val window = hint.view { false }
        assertTrue(window.hasMediaLabel())
        assertFalse(window.untranscribed)
        val sounds = mergeSounds(listOf(event), listOf(hint)).getValue(5)
        assertEquals("疑似媒体", EventSoundDetails(sounds).badges().single().title)
        assertEquals(listOf("疑似媒体", "音乐"), EventSoundDetails(sounds.copy(tags = setOf(EnvTag.Music))).badges().map { it.title })
        assertTrue(hint.copy(verdict = "Media", reason = "疑似影视").view { false }.hasMediaLabel())
    }

    @Test fun correctionClearsLabelAndUnrelatedEventsStayClean() {
        val corrected = hint.copy(reportedWrong = true)
        val later = hint.copy(segmentId = 2, startAt = 10, endAt = 20)
        assertFalse(corrected.view { true }.hasMediaLabel())
        assertFalse(hint.copy(reason = null).view { true }.hasMediaLabel())
        assertTrue(EventSoundDetails(mergeSounds(listOf(event), listOf(corrected, later)).getValue(5)).badges().isEmpty())
    }

    @Test fun tinySeparatesPetsAndTrafficWithoutDuplicatingDogBarks() {
        val evidence = EnvSoundEvidence(emptyMap(),
            mapOf("Dog" to .8f, "Cat" to .9f, "Train" to .9f, "Vehicle" to .8f), 32000, 32000,
            tiny = TinyScene(false, false, false), audibleMs = 0 until 1)
        val row = hint.copy(reason = null, scores = evidence.json(), tags = "Pet,Traffic", sounds = "DogBark")
        fun labels(r: EnvSoundRow) = describeEventSounds(
            mergeSounds(listOf(event), listOf(r)).getValue(5), listOf(r), 1).badges().map { it.title }
        assertEquals(listOf("狗叫", "小猫", "交通声"), labels(row))
        assertEquals(listOf("小狗", "小猫", "交通声"), labels(row.copy(sounds = "")))
        assertEquals(listOf("宠物", "交通声"), labels(row.copy(sounds = "", scores = evidence.copy(tiny = null).json())))
        assertEquals(listOf("宠物", "交通声"), labels(row.copy(sounds = "", scores = "{")))
        assertEquals(listOf("狗叫"), labels(row.copy(tags = "")))
    }
}
