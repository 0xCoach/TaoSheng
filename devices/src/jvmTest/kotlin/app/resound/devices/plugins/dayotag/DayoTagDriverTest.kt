package app.resound.devices.plugins.dayotag

import app.resound.devices.CrcAlgo
import app.resound.devices.core.Crc
import app.resound.devices.driver.*
import app.resound.devices.plugins.dayotag.DayoTagProtocol.hex
import app.resound.devices.plugins.dayotag.DayoTagProtocol.number
import app.resound.devices.plugins.dayotag.DayoTagProtocol.text
import app.resound.devices.replay.redactSecrets
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** 用模拟设备走完整协议；内容全部是合成的，不含真实录音。 */
@OptIn(ExperimentalCoroutinesApi::class)
class DayoTagDriverTest {
    private var now = 1_766_500_000_000L
    private val hour = now - now % 3_600_000L

    private class Item(val name: String, val data: ByteArray, val start: Long, val millis: Long, val spans: String = "") {
        val crc = Crc.compute(CrcAlgo.Crc32, data)
    }

    /** 按协议应答的假设备：一次给一份、16 KB 发送窗口、发完才认 done */
    private inner class Tag(private val scope: CoroutineScope, val hw: Int = 1, val items: MutableList<Item> = mutableListOf()) : GattLink {
        val out = Channel<ByteArray>(Channel.UNLIMITED)
        val commands = mutableListOf<String>()
        var token: ByteArray? = null
        var caps = "[\"button_pair\",\"transfer_skip\",\"sync_now\"]"
        /** 用户按键；null 表示一直没按 */
        var press: (suspend () -> Unit)? = {}
        var dropChunkAt = -1L
        var corruptOnce = false
        val skipped = mutableSetOf<String>()
        val acknowledged = mutableListOf<String>()
        val offsets = mutableListOf<Long>()
        var readyBytes = 0L
        private var trusted = false
        private val nonce = ByteArray(16) { (it + 1).toByte() }
        private var batch: String? = null
        private var current: Item? = null
        private var sent = 0L; private var acked = 0L; private var finished = false; private var seq = 0L
        private fun say(text: String) { check(text.length <= 244) { "帧太长：${text.length}" }; out.trySend(text.encodeToByteArray()) }
        fun reset() { token = null; trusted = false; say("{\"type\":\"unpaired\"}") }
        fun reconnect() { trusted = false; batch = null; current = null; while (out.tryReceive().isSuccess) Unit }

        override fun maxWriteLength(withResponse: Boolean) = 244
        override suspend fun read(service: String, characteristic: String) = byteArrayOf()
        override fun notifications(service: String, characteristic: String): Flow<ByteArray> = out.receiveAsFlow()
        override suspend fun write(service: String, characteristic: String, bytes: ByteArray, withResponse: Boolean) {
            assertEquals(DayoTagProtocol.CONTROL, characteristic); assertTrue(bytes.size <= 244)
            val command = bytes.decodeToString(); commands += command
            assertFalse("设备按紧凑 JSON 匹配：$command", ' ' in command)
            val message = DayoTagProtocol.parse(bytes)!!
            val id = message.text("request_id")
            when (message.text("type")) {
                "status_request" -> {
                    say("{\"type\":\"device_status\",\"fw_version\":\"$hw.15.50\",\"hw\":$hw," + if (trusted)
                        "\"battery_available\":true,\"battery_percent\":64,\"battery_mv\":3900,\"runtime_hours\":20,\"charging\":false,\"rec_gap_ms\":0}" else "\"battery_available\":false}")
                    say("{\"type\":\"device_features\",\"protocol_version\":2,\"caps\":$caps}")
                }
                "auth_begin" -> say(if (token == null) "{\"type\":\"auth_result\",\"status\":\"open\"}" else "{\"type\":\"auth_challenge\",\"nonce\":\"${nonce.hex()}\"}")
                "auth" -> { trusted = message.text("mac") == hmac(token!!, nonce).hex(); say("{\"type\":\"auth_result\",\"status\":\"${if (trusted) "ok" else "fail"}\"}") }
                "pair_begin" -> when {
                    token != null -> say(if (hw == 2) "{\"type\":\"pair_result\",\"status\":\"already_bonded\",\"method\":\"button_confirm\"}"
                        else "{\"type\":\"pair_result\",\"status\":\"already_bonded\",\"method\":\"button_confirm\",\"request_id\":\"$id\"}")
                    else -> {
                        say("{\"type\":\"pair_ready\",\"method\":\"button_confirm\",\"request_id\":\"$id\",\"confirm_ms\":30000}")
                        press?.let { button -> scope.launch {
                            button(); delay(1_000); token = ByteArray(16) { (it * 7).toByte() }; trusted = true
                            say("{\"type\":\"pair_result\",\"status\":\"ok\",\"method\":\"button_confirm\",\"request_id\":\"$id\",\"token\":\"${token!!.hex()}\"}")
                        } }
                    }
                }
                "unpair" -> { token = null; trusted = false; say("{\"type\":\"pair_result\",\"status\":\"unpaired\"}") }
                "time_sync" -> assertEquals(now, message.number("epoch_ms"))
                "storage_info" -> say("{\"type\":\"storage_info_result\",\"request_id\":\"$id\",\"status\":\"ok\",\"files\":9,\"unsynced\":${items.size},\"bytes\":100}")
                "skip_reset" -> { skipped.clear(); say("{\"type\":\"skip_result\",\"request_id\":\"$id\",\"status\":\"ok\"}") }
                "skip_add" -> { skipped += message.text("fileId")!!; say("{\"type\":\"skip_result\",\"request_id\":\"$id\",\"status\":\"ok\"}") }
                "sync_now" -> if (trusted) { batch = id; deferred.clear(); say("{\"type\":\"sync_now_result\",\"request_id\":\"$id\",\"status\":\"draining\"}"); if (current == null) offer() }
                null -> file(message)
            }
        }
        /** 等确认太久：30 秒后重新给同一份；两分钟后先给别的，下一轮再给 */
        fun giveAgain() { current = null; offer() }
        fun moveOn() { deferred += current!!.name; current = null; offer() }
        private val deferred = mutableSetOf<String>()
        private fun offer() {
            val next = items.firstOrNull { it.name !in skipped && it.name !in deferred }
            current = next; finished = false; sent = 0; acked = 0
            if (next == null) { batch?.let { say("{\"type\":\"sync_now_done\",\"request_id\":\"$it\",\"status\":\"${if (skipped.isEmpty()) "ok" else "failed"}\",\"files\":${acknowledged.size}}") }; batch = null; return }
            val parts = if (next.spans.isEmpty()) emptyList() else next.spans.split(',').chunked(3).map { it.joinToString(",") }
            // 没等到应答会整组重发，这里固定发两遍
            repeat(2) {
                say("{\"type\":\"file_start\",\"name\":\"${next.name}\",\"size\":${next.data.size},\"crc32\":${next.crc},\"start_ts\":${next.start}," +
                    "\"start_ts_source\":\"app_epoch_ms\",\"duration_ms\":${next.millis},\"spans_parts\":${parts.size}}")
                parts.forEachIndexed { i, text -> say("{\"type\":\"file_spans\",\"name\":\"${next.name}\",\"part\":$i,\"parts\":${parts.size},\"s\":\"$text\"}") }
            }
        }
        private fun file(message: kotlinx.serialization.json.JsonObject) {
            assertTrue(trusted)
            val item = current?.takeIf { it.name == message.text("fileId") } ?: return
            when (message.text("status")) {
                "ready" -> { sent = message.number("offset")!!; acked = sent; offsets += sent; readyBytes += item.data.size - sent; pump(item) }
                "chunk" -> { acked = maxOf(acked, message.number("offset")!!); if (!finished) pump(item) }
                "retry" -> { sent = message.number("offset")!!; acked = sent; pump(item) }
                "done" -> { assertTrue("没发完就确认", finished); acknowledged += item.name; items -= item; offer() }
                "error" -> { batch?.let { say("{\"type\":\"sync_now_done\",\"request_id\":\"$it\",\"status\":\"failed\",\"files\":0}") }; batch = null; offer() }
            }
        }
        private fun pump(item: Item) {
            while (sent < item.data.size && sent - acked < 16_384) {
                val size = minOf(229L, item.data.size - sent).toInt()
                val data = item.data.copyOfRange(sent.toInt(), sent.toInt() + size)
                if (corruptOnce && sent == 0L) { data[0] = (data[0] + 1).toByte(); corruptOnce = false }
                if (dropChunkAt in sent until sent + size) dropChunkAt = -1
                else out.trySend("MBF1".encodeToByteArray() + 2 + le(seq++, 4) + le(sent, 4) + le(size.toLong(), 2) + data)
                sent += size
            }
            if (sent >= item.data.size && !finished) { finished = true; say("{\"type\":\"file_end\",\"name\":\"${item.name}\",\"size\":${item.data.size},\"crc32\":${item.crc},\"duration_ms\":${item.millis}}") }
        }
        private fun le(value: Long, count: Int) = ByteArray(count) { (value ushr (8 * it)).toByte() }
    }

    private class Store : DriverStore {
        val values = mutableMapOf("platformIdentity" to "android:test")
        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
        override fun getBytes(key: String): ByteArray? = null
        override fun putBytes(key: String, value: ByteArray?) {}
        override fun keys(): Set<String> = values.keys
    }
    private inner class Session(override val link: GattLink, override val store: DriverStore = Store()) : DriverSession {
        private var random = 0
        override val toolbox = object : Toolbox {
            override fun opusDecoder(sampleRate: Int, channels: Int): OpusDecoder = error("unused")
            override val crypto = object : CryptoPort {
                override fun randomBytes(size: Int) = ByteArray(size) { (++random).toByte() }
                override fun hmacSha256(key: ByteArray, data: ByteArray) = hmac(key, data)
                override fun sha256(data: ByteArray) = error("unused")
                override fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int) = error("unused")
                override fun p256KeyPair() = error("unused")
                override fun p256Ecdh(own: P256KeyPair, peerPublic: ByteArray) = error("unused")
                override fun p256VerifyDer(spkiPublicKey: ByteArray, data: ByteArray, derSignature: ByteArray) = error("unused")
                override fun aesCtr(key: ByteArray, iv: ByteArray, data: ByteArray) = error("unused")
                override fun aesGcmEncrypt(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray) = error("unused")
                override fun aesGcmDecrypt(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray) = error("unused")
            }
        }
        override val clock = object : ClockPort { override fun nowEpochMillis() = now; override fun monotonicMillis() = 0L; override fun zoneOffsetMinutes() = 480 }
        override val extras = object : PlatformExtras {}
        override fun schedule(name: String, everyMillis: Long, task: suspend () -> Unit) = error("unused")
        override fun log(level: LogLevel, message: String) { assertFalse(message.contains("token")) }
    }

    private suspend fun connected(tag: Tag, store: Store = Store()): Pair<DriverConnection, Store> {
        if (tag.token == null) tag.token = ByteArray(16) { 9 }
        store.putString("token", tag.token!!.hex())
        return DayoTagDriver().open(Session(tag, store)) to store
    }
    private fun data(size: Int, seed: Int = 1) = ByteArray(size) { (it * 31 + seed).toByte() }
    private suspend fun drain(connection: DriverConnection): List<Pair<RecordingFile, ByteArray>> {
        val files = connection.files!!; val result = mutableListOf<Pair<RecordingFile, ByteArray>>()
        while (true) {
            val file = files.list().firstOrNull() ?: return result
            val bytes = files.read(file, 0).toList().fold(ByteArray(0)) { a, b -> a + b }
            result += file to bytes
            files.confirm(file, null)
        }
    }

    @Test fun recognisesTheTagByNameAndServiceTogether() {
        val driver = DayoTagDriver()
        fun ad(name: String?, vararg services: String) = Advertisement("h", name, services.toSet(), emptyMap(), -50)
        assertEquals(MatchConfidence.Certain, driver.match(ad("Micband-1a2b", DayoTagProtocol.SERVICE)))
        assertEquals("DayoTag 1A2B", driver.label(ad("Micband-1a2b", DayoTagProtocol.SERVICE)))
        assertEquals(MatchConfidence.None, driver.match(ad("ESP32 demo", DayoTagProtocol.SERVICE)))
        assertEquals(MatchConfidence.None, driver.match(ad(null, DayoTagProtocol.SERVICE)))
        assertEquals(MatchConfidence.None, driver.match(ad("Micband-1A2B")))
    }

    @Test fun bothVersionsBindWithOnePressThenSync() = runTest {
        for (hw in 1..2) {
            val tag = Tag(backgroundScope, hw, mutableListOf(Item("12.24.09.opus", data(30_000), hour, 10_000)))
            val store = Store()
            val connection = DayoTagDriver().open(Session(tag, store))
            assertFalse(connection.binding!!.isBound())
            assertEquals(ErrorCode.NotBound, code { connection.files!!.list() })
            val prompts = mutableListOf<BindPrompt>()
            connection.binding!!.bind { prompts += it; true }
            assertEquals(listOf(BindPrompt.PressButton), prompts)
            assertTrue(connection.binding!!.isBound())
            assertEquals("DayoTag V$hw", connection.identity.model)
            assertEquals(64, connection.status.value.batteries.single().percent)
            assertEquals(1, connection.files!!.remaining())
            val (file, bytes) = drain(connection).single()
            assertArrayEquals(data(30_000), bytes)
            assertEquals(hour, file.start.epochMillis); assertEquals(10_000L, file.durationMillis)
            assertEquals(listOf("12.24.09.opus"), tag.acknowledged)
            connection.close()
            // 下次连接直接用保存的密钥，不用再按键
            tag.reconnect()
            val again = DayoTagDriver().open(Session(tag, store))
            assertTrue(again.binding!!.isBound()); assertTrue(again.files!!.list().isEmpty())
            again.close()
        }
    }

    @Test fun waitsForTheOldBindingToBeReleasedThenContinues() = runTest {
        for (hw in 1..2) {
            val tag = Tag(backgroundScope, hw).apply { token = ByteArray(16) { 5 } }
            val connection = DayoTagDriver().open(Session(tag))
            assertEquals(ErrorCode.AlreadyBound, code { connection.files!!.list() })
            val prompts = mutableListOf<BindPrompt>()
            connection.binding!!.bind { prompt ->
                prompts += prompt
                if (prompt == BindPrompt.ReleaseOldOwner) backgroundScope.launch { delay(20_000); tag.reset() }
                true
            }
            assertEquals(listOf(BindPrompt.ReleaseOldOwner, BindPrompt.PressButton), prompts)
            assertTrue(connection.binding!!.isBound())
            assertEquals(2, tag.commands.count { "pair_begin" in it })
            connection.close()
        }
    }

    @Test fun noPressTimesOutAndOldFirmwareIsNamed() = runTest {
        val silent = Tag(backgroundScope).apply { press = null }
        val connection = DayoTagDriver().open(Session(silent))
        assertEquals(ErrorCode.BindTimeout, code { connection.binding!!.bind { true } })
        assertTrue(silent.commands.last().contains("pair_cancel"))
        connection.close()
        val old = Tag(backgroundScope).apply { caps = "[\"sync_now\"]" }
        assertEquals(ErrorCode.FirmwareTooOld, code { DayoTagDriver().open(Session(old)) })
    }

    @Test fun recoversALostChunkAndResumesFromAnOffset() = runTest {
        val content = data(100_000)
        val tag = Tag(backgroundScope, items = mutableListOf(Item("12.24.10.opus", content, hour, 33_000))).apply { dropChunkAt = 50_000 }
        val (connection, _) = connected(tag)
        val files = connection.files!!
        val file = files.list().single()
        val tail = files.read(file, 20_000).toList()
        assertArrayEquals(content.copyOfRange(20_000, 100_000), tail.fold(ByteArray(0)) { a, b -> a + b })
        assertTrue("每块要攒够再落盘", tail.size <= 11)
        assertEquals(20_000L, tag.offsets.first())
        assertEquals(1, tag.commands.count { "\"retry\"" in it })
        files.confirm(file, null); assertTrue(files.list().isEmpty())
        connection.close()
    }

    @Test fun rereadsTheSameRecordingAfterABadChecksum() = runTest {
        val content = data(20_000)
        val tag = Tag(backgroundScope, items = mutableListOf(Item("12.24.11.opus", content, hour, 7_000))).apply { corruptOnce = true }
        val (connection, _) = connected(tag)
        val files = connection.files!!; val file = files.list().single()
        val expected = file.checksum!!.fold(0L) { a, b -> (a shl 8) or (b.toLong() and 255) }
        suspend fun read() = files.read(file, 0).toList().fold(ByteArray(0)) { a, b -> a + b }
        assertNotEquals(expected, Crc.compute(CrcAlgo.Crc32, read()))
        assertEquals(expected, Crc.compute(CrcAlgo.Crc32, read()))
        files.confirm(file, null); assertEquals(listOf("12.24.11.opus"), tag.acknowledged)
        connection.close()
    }

    @Test fun oneRecordingThatCannotBeSavedDoesNotBlockTheRest() = runTest {
        val tag = Tag(backgroundScope, items = mutableListOf(Item("a.opus", data(9_000), hour, 3_000), Item("b.opus", data(9_000, 2), hour, 3_000)))
        val (connection, store) = connected(tag)
        val files = connection.files!!
        assertEquals("a.opus", files.list().single().name)
        val next = files.list().single(); assertEquals("b.opus", next.name)
        files.read(next, 0).collect(); files.confirm(next, null)
        assertTrue(files.list().isEmpty()); connection.close()
        // 下次连接重新给它机会
        tag.reconnect()
        val again = DayoTagDriver().open(Session(tag, store))
        assertEquals("a.opus", again.files!!.list().single().name)
        again.close()
    }

    @Test fun emptyHoursAndShortCopiesAreConfirmedWithoutTransfer() = runTest {
        val tag = Tag(backgroundScope, items = mutableListOf(Item("12.24.03.opus", data(300), hour, 0),
            Item("12.24.09_idea0512.opus", data(9_000), hour, 3_000), Item("12.24.09.opus", data(9_000), hour, 3_000)))
        val (connection, _) = connected(tag)
        val file = connection.files!!.list().single()
        assertEquals("12.24.09.opus", file.name)
        assertEquals(0L, tag.readyBytes)
        // 本机早已导入的那份：不重传也能确认
        connection.files!!.confirm(file, null)
        assertTrue(connection.files!!.list().isEmpty())
        assertEquals(3, tag.acknowledged.size); assertEquals(0L, tag.readyBytes)
        connection.close()
    }

    @Test fun slowImportsStillGetConfirmedWhenTheDeviceStopsWaiting() = runTest {
        for (later in listOf(false, true)) {
            val tag = Tag(backgroundScope, items = mutableListOf(Item("a.opus", data(9_000), hour, 3_000), Item("b.opus", data(9_000, 2), hour, 3_000)))
            val (connection, _) = connected(tag); val files = connection.files!!
            val a = files.list().single(); files.read(a, 0).collect()
            if (later) tag.moveOn() else tag.giveAgain()
            runCurrent()
            files.confirm(a, null)
            val names = mutableListOf<String>()
            while (true) { val next = files.list().singleOrNull() ?: break; names += next.name!!; if (next.name == "b.opus") files.read(next, 0).collect(); files.confirm(next, null) }
            assertEquals(if (later) listOf("b.opus", "a.opus") else listOf("b.opus"), names)
            assertEquals(setOf("a.opus", "b.opus"), tag.acknowledged.toSet())
            assertEquals("内容只传一遍", 18_000L, tag.readyBytes)
            connection.close()
        }
    }

    @Test fun placesEachSoundAtItsRealTime() = runTest {
        // 从整点后 5 分钟起有 4 段声音，中间隔着安静
        val spans = "300000:60000,900000:30000,930000:10000,3000000:20000"
        val tag = Tag(backgroundScope, items = mutableListOf(Item("12.24.09.opus", data(9_000), hour + 300_000, 120_000, spans)))
        val (connection, _) = connected(tag)
        val file = connection.files!!.list().single()
        assertEquals(hour + 300_000, file.start.epochMillis)
        assertEquals(listOf(AudioSpan(0, 60_000), AudioSpan(600_000, 40_000), AudioSpan(2_700_000, 20_000)), file.timeline)
        assertEquals(2_720_000L, file.durationMillis)
        connection.close()
        // 位置重叠时顺延，声音不丢；对不上的表不用
        assertEquals(listOf(AudioSpan(0, 5_000), AudioSpan(9_000, 1_000)), DayoTagProtocol.timeline(listOf(100L to 3_000L, 2_000L to 2_000L, 9_100L to 1_000L), 6_000))
        assertTrue(DayoTagProtocol.timeline(listOf(0L to 50_000L, 90_000L to 50_000L), 10_000).isEmpty())
        assertTrue(DayoTagProtocol.parseSpans("1:2,x").isEmpty())
    }

    @Test fun aWrongDeviceClockGivesAStableEstimate() = runTest {
        val item = Item("1.1.08.opus", data(9_000), 946_684_800_000L, 60_000)
        val tag = Tag(backgroundScope, items = mutableListOf(item))
        val (connection, store) = connected(tag)
        assertEquals(now - 60_000, connection.files!!.list().single().start.epochMillis)
        connection.close(); tag.reconnect()
        store.values.keys.first { it.startsWith("start:") }.let { store.putString(it, (now - 99_000).toString()) }
        val again = DayoTagDriver().open(Session(tag, store))
        assertEquals(now - 99_000, again.files!!.list().single().start.epochMillis)
        again.close()
    }

    @Test fun aWrongClockEstimateSurvivesUntilTheDeviceIsTold() = runTest {
        val tag = Tag(backgroundScope, items = mutableListOf(Item("a.opus", data(9_000), 946_684_800_000L, 60_000), Item("b.opus", data(9_000, 2), hour, 3_000)))
        val (connection, _) = connected(tag); val files = connection.files!!
        val a = files.list().single(); files.read(a, 0).collect()
        // 导入太慢，设备先给了别的；这份要到下一轮才能确认
        tag.moveOn(); runCurrent()
        files.confirm(a, null)
        now += 180_000
        val b = files.list().single(); files.read(b, 0).collect(); files.confirm(b, null)
        val again = files.list().single()
        assertEquals("a.opus", again.name)
        assertEquals(a.start, again.start)
        files.confirm(again, null)
        connection.close()
    }

    @Test fun unbindingClearsTheKeyAndCapturesNeverContainIt() = runTest {
        val tag = Tag(backgroundScope); val (connection, store) = connected(tag)
        connection.binding!!.unbind()
        assertNull(tag.token); assertNull(store.getString("token")); assertFalse(connection.binding!!.isBound())
        connection.close()
        val frame = "{\"type\":\"pair_result\",\"token\":\"00ff00ff\",\"x\":1}".encodeToByteArray()
        assertEquals("{\"type\":\"pair_result\",\"token\":\"00000000\",\"x\":1}", redactSecrets(frame).decodeToString())
    }

    private suspend fun code(block: suspend () -> Unit): ErrorCode? = try { block(); null } catch (e: DeviceException) { e.code }
    private companion object {
        fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(data) }
    }
}
