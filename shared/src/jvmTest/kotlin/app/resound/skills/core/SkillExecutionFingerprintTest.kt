package app.resound.skills.core

import app.resound.digest.core.MemoryEventData
import app.resound.digest.core.MemoryItemData
import app.resound.digest.core.TranscriptLineData
import app.resound.skills.Skill
import app.resound.skills.SkillDefinitionStore
import app.resound.skills.SkillOrigin
import app.resound.skills.SkillScope
import app.resound.skills.SkillTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillExecutionFingerprintTest {
    @Test fun ordinarySaveFailureLeavesInputEligibleForRetry() = runTest {
        assertSaveRetry(IllegalStateException("保存失败"))
    }

    @Test fun cancelledSaveLeavesInputEligibleForRetry() = runTest {
        assertSaveRetry(CancellationException("保存中断"))
    }

    @Test fun runRecordFailureLeavesInputEligibleForRetry() = runTest {
        val fixture = Fixture()
        val failure = IllegalStateException("运行记录写入失败")
        fixture.store.recordFailure = failure

        assertSame(failure, runCatching { fixture.execution.run(SKILL.id, DAY, SkillSchedule.AFTER) }.exceptionOrNull())
        assertEquals(1, fixture.requests)
        assertEquals(1, fixture.store.cards.size)
        assertTrue(fixture.store.runs.isEmpty())

        fixture.assertRetryThenDeduplication()
    }

    private suspend fun assertSaveRetry(failure: Exception) {
        val fixture = Fixture()
        fixture.store.saveFailure = failure

        val first = runCatching { fixture.execution.afterDigest() }
        if (failure is CancellationException) assertSame(failure, first.exceptionOrNull()) else first.getOrThrow()
        assertEquals(1, fixture.requests)
        assertTrue(fixture.store.cards.isEmpty())
        assertFalse(fixture.store.runs.single().ok)

        fixture.assertRetryThenDeduplication()
    }

    @Test fun everyRunHasItsOwnLedgerLine() = runTest {
        val fixture = Fixture()
        fixture.execution.afterDigest()
        assertEquals("阅读记录", fixture.runs.single()!!.localName)
        assertTrue(fixture.runs.single()!!.wire().toString().endsWith(""""name":"custom","action":"after_digest"}"""))
    }

    private class Fixture {
        val runs = mutableListOf<app.resound.official.LedgerRun?>()
        private var now = DAY.atMillis(LocalTime(12, 0))
        val store = RunStore()
        var requests = 0
            private set
        val execution = SkillExecution(
            files = Definitions(),
            dao = store,
            clock = { now },
            models = {
                object : SkillModel {
                    override val ready = true
                    override suspend fun request(system: String, user: String): SkillReply {
                        requests++
                        runs += kotlin.coroutines.coroutineContext[app.resound.official.LedgerRun]
                        return SkillReply("""{"cards":[{"title":"阅读记录","values":{},"evidence":["L1"]}]}""", 1, 1)
                    }
                }
            },
            hotwords = { emptyList() },
            appName = { "回响" },
            usage = { _, _ -> },
            push = { _, _ -> },
            decorate = { it },
            beforeWeeklyReview = {},
            running = { _, _ -> },
        )

        suspend fun assertRetryThenDeduplication() {
            now += 3_600_000L
            execution.afterDigest()
            assertEquals("第二轮应重新调用模型", 2, requests)
            assertEquals("阅读记录", store.cards.values.single().title)
            assertTrue(store.runs.last().ok)

            now += 3_600_000L
            execution.afterDigest()
            assertEquals(2, requests)
            assertEquals(1, store.cards.size)
            assertTrue(store.runs.last().ok)
            assertEquals("资料和上次一样，没有新内容", store.runs.last().result)
        }
    }

    private class Definitions : SkillDefinitionStore {
        override val skills = MutableStateFlow(listOf(SKILL))
        override fun prompt(id: String) = "记录今天读过的内容"
        override fun setEnabled(id: String, enabled: Boolean) = error("测试不会修改技能")
        override fun setSchedule(id: String, schedule: SkillTrigger.Daily) = error("测试不会修改技能")
        override fun setPush(id: String, push: Boolean) = error("测试不会修改技能")
        override fun setPreset(id: String, presetId: String?) = error("测试不会修改技能")
        override fun defaultPrompt(id: String) = error("测试不会读取默认提示")
        override fun savePrompt(id: String, text: String) = error("测试不会修改技能")
        override fun resetPrompt(id: String) = error("测试不会修改技能")
        override fun copyAsMine(id: String) = error("测试不会修改技能")
        override fun saveMine(s: Skill, prompt: String) = error("测试不会修改技能")
        override fun deleteMine(id: String) = error("测试不会修改技能")
    }

    private class RunStore : SkillRunStore {
        val runs = mutableListOf<SkillRunData>()
        val cards = mutableMapOf<String, SkillCardData>()
        var saveFailure: Exception? = null
        var recordFailure: Exception? = null
        private val at = DAY.atMillis(LocalTime(10, 0))
        private val line = TranscriptLineData(1, 1, at, at + 2_000, "今天读了十页书", null, "我")

        override suspend fun runsOf(id: String) = runs.toList()
        override suspend fun run(row: SkillRunData) {
            recordFailure?.let {
                recordFailure = null
                throw it
            }
            runs += row
        }
        override suspend fun mergeWithReason(row: SkillCardData, max: Int, manual: Boolean): SkillMergeResult {
            saveFailure?.let {
                saveFailure = null
                throw it
            }
            val saved = row.copy(id = 1)
            val previous = cards.put(row.entity, saved)
            return SkillMergeResult.Saved(saved, isNew = previous == null)
        }
        override suspend fun dayRows(id: String, date: Long) = cards.values.toList()
        override suspend fun lines(start: Long, end: Long) = listOf(line)
        override suspend fun events(start: Long, end: Long, since: Long, until: Long) = emptyList<MemoryEventData>()
        override suspend fun eventLines(events: List<Long>) = emptyList<TranscriptLineData>()
        override suspend fun items(events: List<Long>) = emptyList<MemoryItemData>()
        override suspend fun standaloneItems(start: Long, end: Long) = emptyList<MemoryItemData>()
        override suspend fun starredEvents(start: Long, end: Long, until: Long) = emptyList<MemoryEventData>()
        override suspend fun reviews(start: String, end: String) = emptyList<SkillReviewData>()
        override suspend fun newEventStarts(since: Long, until: Long) = emptyList<Long>()
        override suspend fun trimRuns(before: Long) = Unit
    }

    private companion object {
        val DAY = LocalDate.parse("2026-10-23")
        val SKILL = Skill(
            id = "my_reading",
            name = "阅读记录",
            summary = "",
            icon = "star",
            origin = SkillOrigin.Mine,
            version = 1,
            enabled = true,
            trigger = SkillTrigger.AfterDigest(60),
            scope = SkillScope(),
            fields = emptyList(),
            maxCardsPerDay = 1,
            push = false,
            presetId = null,
            promptCustomized = false,
        )
    }
}
