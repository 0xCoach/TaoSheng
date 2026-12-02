package app.resound.ask

import app.resound.ask.core.*
import app.resound.net.Arr
import app.resound.net.NetStreamReply
import app.resound.net.Obj
import app.resound.screentime.*
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import org.junit.Assert.*
import org.junit.Test

class AskSourcePrefetchTest {
    private val zone = TimeZone.of("Asia/Shanghai")
    private val today = LocalDate(2026, 11, 28)
    private fun at(time: String) = AskTime.timestamp(time, false, zone)
    private fun session(name: String, day: Int, start: String, end: String) =
        NamedAppSession(name, name, at("2026-11-$day $start"), at("2026-11-$day $end"))

    private val sessions = listOf(
        session("微信", 28, "08:00", "08:12"), session("微信", 28, "09:00", "09:08"),
        session("抖音", 27, "08:00", "08:30"), session("墨笺", 28, "12:00", "12:05"),
    )
    private inner class Fixture(
        screenOn: Boolean = true, privacyOn: Boolean = true, permitted: Boolean = true,
        history: List<NamedAppSession> = sessions,
    ) {
        val calls = mutableListOf<Obj>()
        var nameLookups = 0
        val screen = AskScreenToolsCore({ ScreenTimeReader { from, until ->
            val gaps = if (permitted) emptyList() else listOf(CoverageGap(GapCode.USAGE_ACCESS_MISSING, "screen", from, until, "开启使用情况访问"))
            ScreenTimeResult(true, history.filter { it.from >= from && it.from < until }, at("2026-11-28 13:00"), gaps)
        } }, zone, { privacyOn }, { screenOn })
        val core = AskPrefetchCore({ name, args, sources ->
            if (name == "apps_during") {
                calls += Obj(args)
                screen.execute(args, sources)
            } else """{"results":[]}"""
        }, { question, from, until ->
            screen.matchesApp(question, from, until) {
                nameLookups++
                history.any { question.contains(it.name) }
            }
        }, zone) { today }
    }

    @Test fun officialAnswersCiteAppTotalsInTheRequestedWindow() = runTest {
        for ((question, name, minutes) in listOf(
            Triple("今天用了多久手机", "微信", 20), Triple("昨天刷了多久抖音", "抖音", 30),
            Triple("我今天微信用了多少", "微信", 20),
        )) {
            val f = Fixture()
            val engine = AskEngineCore(stream = AskModel { messages, tools, _, _ ->
                assertEquals("[]", tools)
                val context = Arr(messages).let { rows ->
                    (0 until rows.length()).map { rows.getJSONObject(it).optString("content") }
                        .single { it.contains("本机预查片段（") }
                }
                val rows = Arr(context.substringAfter("ref 对应出处）：\n").substringBefore("\n\n"))
                val row = rows.getJSONObject(0)
                assertEquals(name, row.getString("name"))
                assertEquals(minutes, row.getInt("minutes"))
                assertFalse(context.contains("\"end\""))
                AskReply(NetStreamReply("${name}约 $minutes 分钟 [^${row.getInt("ref")}]。", emptyList(), null))
            }, definitions = "[]", search = { _, _, _ -> error("工具模式") }, usage = { _, _ -> },
                mode = { AskMode.Prefetch }, prefetch = { _, _ -> error("完整预查") }, adaptivePrefetch = { f.core })
            var answer: AskEngineCore.Update? = null
            engine.answer("", emptyList(), question) { answer = it }
            assertEquals(1, f.calls.size)
            assertNull(answer!!.error)
            assertTrue(answer!!.sources.single().quote.contains("$minutes 分钟"))
            assertTrue(answer!!.text.contains("[^1]"))
        }
    }

    @Test fun nameOnlyRequiresAnActualSessionAndDefaultsToToday() = runTest {
        val f = Fixture()
        val context = f.core.readCompact("墨笺呢", null)
        assertTrue(context.sources.any { it.title == "墨笺 使用总时长" })
        assertEquals("2026-11-28", f.calls.single().getString("from"))
        f.core.readCompact("昨天墨笺呢", null)
        f.core.read("昨天开会说了什么", null)
        f.core.readCompact("昨天开会用了多少张纸", null)
        assertEquals(1, f.calls.size)
    }

    @Test fun mentionedAppKeepsASlotEvenBelowTheDurationCutoff() = runTest {
        val history = (1..6).map { index ->
            val start = at("2026-11-28 0${index}:00")
            NamedAppSession("pkg$index", "工具$index", start, start + index * 60_000L)
        }
        val result = Fixture(history = history).core.readCompact("工具1呢", null)
        val rows = Arr(result.text.substringAfter('\n'))
        val apps = (0 until rows.length()).map(rows::getJSONObject).filter { it.has("minutes") }
        assertEquals(listOf("工具6", "工具5", "工具4", "工具3", "工具1"), apps.map { it.getString("name") })
    }

    @Test fun disabledAndPrivacyNoticesCanBeCitedWithoutReadingNames() = runTest {
        for ((fixture, reason, notice) in listOf(
            Triple(Fixture(screenOn = false), "disabled", "屏幕时间未开启，没有 App 使用数据。"),
            Triple(Fixture(privacyOn = false), "privacy_off", "用户关闭了整理时带上 App 与播放信息"),
        )) {
            val context = fixture.core.readCompact("手机用了多久", null)
            val row = Arr(context.text.substringAfter('\n')).getJSONObject(0)
            assertEquals(reason, row.getString("reason"))
            assertEquals(notice, context.sources[row.getInt("ref") - 1].quote)
            val rows = Arr(context.text.substringAfter('\n'))
            val reasons = (0 until rows.length()).map(rows::getJSONObject)
            assertTrue(reasons.any { it.optString("source") == "screen" && it.optString("reason") == reason })
            fixture.core.readCompact("墨笺呢", null)
            assertEquals(0, fixture.nameLookups)
        }
    }

    @Test fun fullReadKeepsTotalsCoverageGapsThenChronologicalSessions() = runTest {
        val f = Fixture(permitted = false)
        val previous = AskSource("event", 3, 0, "会议", "讨论")
        val context = f.core.read("今天几点用手机", AskContext("原有资料", listOf(previous)))
        val rows = Arr(context.text.substringAfterLast('\n'))
        val entries = (0 until rows.length()).map(rows::getJSONObject)
        assertEquals("微信 使用总时长", entries.first().getString("title"))
        val coverage = entries.indexOfFirst { it.has("coverageUntil") }
        assertEquals("no_permission", entries[coverage].getString("reason"))
        assertTrue(entries[coverage + 1].has("gap"))
        assertEquals("2026-11-28 08:00", entries[coverage + 2].getString("time"))
        for (entry in entries.filter { it.has("ref") }) {
            assertEquals(entry.getString("quote"), context.sources[entry.getInt("ref") - 1].quote)
        }
    }

    @Test fun supplementCanAddSessionsWithoutRepeatingTotals() = runTest {
        val f = Fixture()
        val initial = f.core.readCompact("昨天刷了多久抖音", null)
        val more = f.core.supplement("昨天刷了多久抖音", initial,
            AskEvidenceRequest(listOf("抖音"), "几点开始", ""))!!
        assertEquals(initial.sources.size + 1, more.sources.size)
        assertTrue(more.sources.last().quote.contains("08:00"))
        assertEquals(f.calls.first().toString(), f.calls.last().toString())
    }

    @Test fun emptyScreenHistoryDistinguishesPermissionCoverageAndNoMatch() = runTest {
        for ((fixture, question, reason) in listOf(
            Triple(Fixture(permitted = false, history = emptyList()), "手机用了多久", "no_permission"),
            Triple(Fixture(history = emptyList()), "今天晚上手机用了多久", "no_coverage"),
            Triple(Fixture(history = emptyList()), "昨天手机用了多久", "not_found"),
        )) {
            val context = fixture.core.readCompact(question, null)
            val rows = Arr(context.text.substringAfter('\n'))
            val status = (0 until rows.length()).map(rows::getJSONObject).single { it.optString("source") == "screen" }
            assertEquals(reason, status.getString("reason"))
        }
    }

    @Test fun monthCombinesDisjointToolWindowsIntoOneTotal() = runTest {
        val f = Fixture()
        val context = f.core.readCompact("这个月手机用了多久", null)
        val rows = Arr(context.text.substringAfter('\n'))
        assertEquals(30, rows.getJSONObject(0).getInt("minutes"))
        assertTrue(context.sources.single { it.title == "手机使用总时长" }.quote.contains("55 分钟"))
        val windows = f.calls.map { AskTime.timestamp(it.getString("from"), false, zone) to AskTime.timestamp(it.getString("to"), true, zone) }
        assertTrue(windows.zipWithNext().all { (left, right) -> left.second == right.first })
    }
}
