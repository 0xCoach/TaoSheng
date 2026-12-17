package app.resound.official

import app.resound.skills.Skill
import app.resound.skills.SkillOrigin
import app.resound.skills.SkillScope
import app.resound.skills.SkillTrigger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class LedgerRunTest {
    private val names = object : RunNameStore {
        override fun remember(runId: String, name: String) = Unit
        override fun lookup(runId: String) = if (runId in setOf("run-1", "run-2")) "晨会要点" else null
    }
    private fun page(vararg usage: String, credits: String = "") = parseLedgerDays(Json.parseToJsonElement(
        """{"next":"2026-12-10","days":[{"date":"2026-12-17","usedMillicredits":3126,"usage":[${usage.joinToString(",")}],"credits":[$credits]}]}""").jsonObject, names)
    private fun usage(category: String, title: String, name: String? = null, runId: String? = null, auto: Int = 1) = """{"category":"$category","title":"$title",
        "name":${name?.let { "\"$it\"" }},"runId":${runId?.let { "\"$it\"" }},"deltaMillicredits":-1042,"sources":{"trial":-1000,"subscription":0,"pack":-42},
        "times":{"auto":$auto,"manual":0,"redo":1},"unfinished":1,"lastAt":9,"unfinishedAt":7,"future":{"a":1}}"""

    @Test fun sendsCodesOnlyAndKeepsCustomNameLocal() {
        val run = LedgerRun("0123456789abcdef", LedgerRun.CUSTOM_SKILL, RunAction.AfterDigest, "我的私人技能")
        assertEquals("""{"id":"0123456789abcdef","name":"custom","action":"after_digest","stage":"part","part":2,"total":6}""", run.part(2, 6).wire().toString())
        assertEquals("""{"id":"0123456789abcdef","name":"custom","action":"after_digest","stage":"summary"}""", run.summary().wire().toString())
        assertEquals("我的私人技能", run.part(1, 6).localName)
        assertTrue(Regex("[A-Za-z0-9-]{16,64}").matches(LedgerRun.newId()))
    }

    @Test fun skillCodesCoverKnownBuiltinsOnly() {
        val custom = Skill(id = "meeting", name = "\u202e 我的\n会议 ", summary = "", icon = "star", origin = SkillOrigin.Mine,
            version = 1, enabled = true, trigger = SkillTrigger.Daily(0), scope = SkillScope(), fields = emptyList(),
            maxCardsPerDay = 1, push = false, presetId = null, promptCustomized = false)
        val run = LedgerRun.skill(custom, RunAction.of("daily"), "0123456789abcdef")
        assertEquals("""{"id":"0123456789abcdef","name":"custom","action":"daily"}""", run.wire().toString())
        assertEquals("我的会议", run.localName)
        val builtin = LedgerRun.skill(custom.copy(name = "会议速记", origin = SkillOrigin.Builtin), RunAction.Redo, "0123456789abcdef")
        assertEquals("""{"id":"0123456789abcdef","name":"meeting","action":"redo"}""", builtin.wire().toString())
        assertNull(builtin.localName)
    }

    @Test fun liveTranscriptionSharesOneIdPerDay() {
        assertEquals(LedgerRun.liveTranscription(0).id, LedgerRun.liveTranscription(0).id)
        assertTrue(Regex("[A-Za-z0-9-]{16,64}").matches(LedgerRun.liveTranscription(0).id))
    }

    @Test fun customSkillsGetLocalNamesAndMergeByName() {
        val rows = page(usage("skill", "自定义技能", "custom", "run-1"), usage("skill", "自定义技能", "custom", "run-2"),
            usage("skill", "自定义技能", "custom", "run-3"), usage("skill", "会议速记", "meeting")).days.single().usage
        assertEquals(listOf("晨会要点", "自定义技能", "会议速记"), rows.map { it.title })
        assertEquals(listOf(true, true, false), rows.map { it.custom })
        assertEquals(LedgerAmount(-2084, mapOf(CreditSource.Trial to -2000L, CreditSource.Pack to -84L), 2), rows.first().charge)
        assertEquals(mapOf(RunTrigger.Auto to 2, RunTrigger.Redo to 2), rows.first().times)
    }

    @Test fun readsDaysCreditsAndUnknownCategories() {
        val page = page(usage("digest", "整理", auto = 0), usage("video", "视频"), credits = """{"id":"8","at":5,"kind":"redeem","title":"兑换码",
            "tier":null,"periods":null,"deltaMillicredits":350000,"sources":{"trial":0,"subscription":0,"pack":350000}}""")
        assertEquals("2026-12-10", page.next)
        val day = page.days.single()
        assertEquals("2026-12-17" to 3126L, day.date to day.usedMillicredits)
        assertEquals(listOf(LedgerCategory.Digest, LedgerCategory.Other), day.usage.map { it.category })
        assertEquals(mapOf(RunTrigger.Redo to 1), day.usage.first().times)
        assertEquals(LedgerCredit("8", 5, LedgerKind.Redeem, "兑换码", LedgerAmount(350_000, mapOf(CreditSource.Pack to 350_000L))), day.credits.single())
    }
}
