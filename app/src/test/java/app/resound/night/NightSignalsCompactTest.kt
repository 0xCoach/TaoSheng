package app.resound.night

import app.resound.testing.cancelAndWait
import android.app.Application
import app.resound.data.CaptureDatabase
import app.resound.data.open
import app.resound.platform.FileRef
import app.resound.platform.ZoneHistory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.LocalDate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** 底噪只记在包络里：旧版本每 5 秒一条的底噪信号去掉后，睡眠记录一行大幅缩小，可信度和原因不变。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class NightSignalsCompactTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun legacyBackgroundSignalsAreDroppedWithoutChangingTheResult() = runBlocking(Dispatchers.IO) {
        val context = RuntimeEnvironment.getApplication()
        val db = CaptureDatabase.open(context, temp.newFolder().resolve("night.db").path)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val decode: (NightEnvelopeRow) -> NightEnvelope = { row ->
            val data = NightFiles.unpack(row.points); val n = data.size / 3
            NightEnvelope(row.start, 5_000, ByteArray(n) { data[it * 3] }, ByteArray(n) { data[it * 3 + 1] }, ByteArray(n) { data[it * 3 + 2] })
        }
        val start = 1_000_000_000L
        val points = 8 * 3600 / 5 // 8 小时，每 5 秒一个点
        val end = start + points * 5_000L
        val store = NightStore(db, scope, NightSettings(), {}, {}, { end + 3_600_000 }, { ZoneHistory(emptyList(), "UTC") },
            { true }, { FileRef(it) }, decode, {}, {}, MutableStateFlow(emptyList()))
        try {
            // 底噪 -35 dB，高于“背景较吵”的门槛
            val background = (0 until points).map { NightSignal(start + it * 5_000L, start + it * 5_000L + 2_000, "background", -35.0) }
            val others = listOf(NightSignal(start + 600_000, start + 900_000, "quiet"), NightSignal(start + 3_600_000, start + 3_602_000, "voice"))
            val session = NightSession(start, start, start + 1_200_000, end, signals = (background + others).sortedBy { it.start })
            val id = store.create(session, LocalDate(2026, 12, 9))
            val raw = ByteArray(points * 3) { i -> when (i % 3) { 0 -> -20; 1 -> -30; else -> -35 }.toByte() }
            db.night().envelope(NightEnvelopeRow(id, start, NightFiles.envelope(raw)))
            store.recompute(id)
            val before = store.summary(db.night().get(id)!!)
            val sizeBefore = db.night().get(id)!!.signals.length
            assertTrue("背景较吵" in before.reasons)

            store.compactSignals()
            val row = db.night().get(id)!!
            val kept = store.session(row).signals
            assertTrue(kept.none { it.kind == "background" })
            assertEquals(others, kept.filter { it.kind in setOf("quiet", "voice") })
            assertTrue("$sizeBefore → ${row.signals.length}", row.signals.length * 20 < sizeBefore)

            // 底噪改从包络取：重算结果与之前一致
            store.recompute(id)
            val after = store.summary(db.night().get(id)!!)
            assertEquals(before.confidence, after.confidence)
            assertEquals(before.reasons, after.reasons)
            // 已经瘦身过的不再处理
            assertTrue(db.night().nightsWithLegacyBackground().isEmpty())
        } finally { scope.cancelAndWait(); db.close() }
    }
}
