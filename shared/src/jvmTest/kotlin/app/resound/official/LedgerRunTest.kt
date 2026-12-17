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
        override fun lookup(runId: String) = if (runId == "run-1") "晨会要点" else null
    }
    private fun page(vararg rows: String) = parseLedgerRuns(Json.parseToJsonElement("""{"next":"7","runs":[${rows.joinToString(",")}]}""").jsonObject, names)
    private fun row(id: String, name: String?, title: String, extra: String = "") = """{"id":"$id","runId":"$id","at":5,"kind":"chat","feature":"skill",
        "name":${name?.let { "\"$it\"" }},"trigger":"redo","title":"$title","tier":null,"periods":null,"parts":3,"deltaMillicredits":-1042,
        "sources":{"trial":-1000,"subscription":0,"pack":-42},"requests":4,"unfinished":1$extra}"""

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

    @Test fun customNameComesFromThisPhoneOnly() {
        val rows = page(row("run-1", "custom", "自定义技能"), row("run-2", "custom", "自定义技能"), row("run-1", "meeting", "会议速记")).rows
        assertEquals(listOf("晨会要点", "自定义技能", "会议速记"), rows.map { it.title })
    }

    @Test fun readsAmountsSourcesAndUnknownFields() {
        val page = page(row("run-2", null, "整理", ""","future":{"a":1}"""))
        assertEquals("7", page.next)
        val row = page.rows.single()
        assertEquals(RunTrigger.Redo, row.trigger); assertEquals(3, row.parts); assertEquals(LedgerKind.Charge, row.kind)
        assertEquals(LedgerAmount(-1042, mapOf(CreditSource.Trial to -1000L, CreditSource.Pack to -42L), 1), row.charge)
    }

    @Test fun oldRecordsHaveNoRun() {
        val row = page("""{"id":"41","runId":null,"at":5,"kind":"chat","name":null,"trigger":null,"title":"技能（未记录名称）","parts":0,
            "deltaMillicredits":-40,"sources":{"trial":0,"subscription":-40,"pack":0},"requests":1,"unfinished":0}""").rows.single()
        assertNull(row.runId); assertNull(row.trigger); assertEquals("41", row.id)
    }
}
