package app.resound.devices.plugins.sonicloud

import app.resound.devices.CrcAlgo
import app.resound.devices.core.Crc
import app.resound.devices.driver.*
import app.resound.devices.plugins.sonicloud.SonicloudProtocol.le
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 用模拟录音卡走完整协议；内容全部是合成的。 */
@OptIn(ExperimentalCoroutinesApi::class)
class SonicloudDriverTest {
    private val utc = java.time.ZoneOffset.UTC
    private fun at(text: String) = java.time.LocalDateTime.parse(text).toInstant(utc).toEpochMilli()
    /** 北京时间 2026-12-24 20:00 */
    private var now = at("2026-12-24T12:00:00")
    private var zone = 480

    private class Item(val name: String, val seconds: Long, val data: ByteArray)
    private fun item(name: String, seconds: Long, size: Int = (seconds * 2000).toInt()) = Item(name, seconds, ByteArray(size) { (it * 31 + name.length).toByte() })

    private inner class Card(val items: MutableList<Item>) : GattLink {
        val main = Channel<ByteArray>(Channel.UNLIMITED); val keys = Channel<ByteArray>(Channel.UNLIMITED)
        var fixed = true; var endMark = true; var zeroCrc = false; var batteryOnKeys = false; var answersBattery = true; var opus = true
        var state: Int? = 2; var writing = ""
        var decodersClosed = 0
        fun audio(packets: Int = 3, lost: Boolean = false, silent: Boolean = false) =
            say(1, 1, ByteArray(40 * packets) { if (silent) 0 else (1 + it / 40).toByte() }, lost)
        fun pause() { state = 3; say(3, 5, byteArrayOf(), channel = keys) }
        fun invalidAudio() = say(1, 1, ByteArray(39))
        var endSkips = false; var loseAt = -1L; var shortOnce = false
        /** 删除：认哪种写法、回不回结果、会不会误删 */
        var deleteByName = false; var answersDelete = true; var refuses = false; var wipes = false
        val deletes = mutableListOf<ByteArray>()
        val requests = mutableListOf<Pair<String, Long>>(); val acks = mutableListOf<Int>(); var clock: List<Int> = emptyList(); val commands = mutableListOf<Pair<Int, Int>>()
        private var seq = 0
        private fun say(type: Int, command: Int, body: ByteArray, lost: Boolean = false, channel: Channel<ByteArray> = main) {
            val bytes = SonicloudProtocol.frame(seq++ and 255, type, command, body)
            if (zeroCrc) { bytes[2] = 0; bytes[3] = 0 }
            if (!lost) bytes.toList().chunked(100).forEach { channel.trySend(it.toByteArray()) }
        }
        fun reconnect() { while (main.tryReceive().isSuccess) Unit; while (keys.tryReceive().isSuccess) Unit; requests.clear() }
        override fun maxWriteLength(withResponse: Boolean) = 244
        override suspend fun read(service: String, characteristic: String) = byteArrayOf()
        override fun notifications(service: String, characteristic: String): Flow<ByteArray> = (if (characteristic == SonicloudProtocol.KEYS) keys else main).receiveAsFlow()
        override suspend fun write(service: String, characteristic: String, bytes: ByteArray, withResponse: Boolean) {
            assertEquals(SonicloudProtocol.WRITE, characteristic); assertFalse(withResponse)
            assertEquals(le(bytes, 2, 2), Crc.compute(CrcAlgo.Crc16Xmodem, bytes.copyOfRange(4, bytes.size)))
            if (bytes.size == 7) { assertEquals(3, bytes[6].toInt()); acks += bytes[1].toInt() and 255; return }
            val type = bytes[6].toInt(); val command = bytes[7].toInt(); val body = bytes.copyOfRange(8, bytes.size)
            commands += type to command
            when (type to command) {
                0 to 0 -> clock = listOf(le(body, 0, 2).toInt()) + body.drop(2).map { it.toInt() }
                0 to 3 -> if (answersBattery) say(0, 4, byteArrayOf(88), channel = if (batteryOnKeys) keys else main)
                0 to 10 -> say(0, 11, "1.2.23".encodeToByteArray())
                0 to 1 -> say(0, 2, le(1000, 4) + le(4000, 4))
                1 to 0 -> {
                    state = 1; writing = "note20261224-200000"
                    say(1, 0, "$writing.opus".encodeToByteArray())
                }
                1 to 2 -> { state = 2; say(1, 4, byteArrayOf(2)) }
                3 to 19 -> state?.let { say(3, 20, byteArrayOf(it.toByte())) }
                3 to 23 -> say(3, 24, "$writing.opus".encodeToByteArray())
                2 to 0 -> if (items.isNotEmpty()) {
                    items.chunked(3).forEach { part -> say(2, 1, be(part.size.toLong()) + part.map { file ->
                        be(file.seconds) + be(file.data.size.toLong()) + "${file.name}.".encodeToByteArray().let { if (fixed) it.copyOf(20) else it }
                    }.fold(ByteArray(0)) { a, b -> a + b }) }
                    if (endMark) say(2, 18, byteArrayOf(0))
                }
                2 to 2 -> send(body.drop(4).takeWhile { it != 0.toByte() }.toByteArray().decodeToString(), le(body, 0, 4))
                2 to 8 -> {
                    deletes += body
                    val hit = items.firstOrNull { file -> !refuses && if (deleteByName) body.copyOf(4).all { it == 0.toByte() } && body.drop(4).toByteArray().decodeToString() == "${file.name}.opus"
                        else body.size == 28 && body.drop(8).takeWhile { it != 0.toByte() }.toByteArray().decodeToString() == "${file.name}." }
                    if (hit != null) { items -= hit; if (wipes) items.clear() }
                    if (answersDelete) say(2, 13, byteArrayOf(if (hit != null) 0 else 1))
                }
                2 to 7 -> say(2, 11, byteArrayOf(0))
                else -> error("unexpected $type-$command")
            }
        }
        private fun send(name: String, offset: Long) {
            requests += name to offset
            val file = items.firstOrNull { it.name == name.substringBeforeLast('.') }
            if (file == null || name.endsWith(".opus") && !opus) return say(2, 5, byteArrayOf(1))
            val data = if (name.endsWith(".wav")) wav(file) else file.data
            say(2, 3, name.encodeToByteArray())
            var at = offset.toInt()
            val end = if (shortOnce) data.size - 200 else data.size
            if (offset == 0L && at < data.size && requests.size > 1) shortOnce = false
            while (at < end) {
                val size = minOf(200, end - at)
                val lost = loseAt in at until at + size
                if (lost) loseAt = -1
                say(2, 4, data.copyOfRange(at, at + size), lost); at += size
            }
            if (endSkips) seq++
            say(2, 5, byteArrayOf(0))
        }
        fun wav(file: Item) = "RIFF".encodeToByteArray() + le(file.data.size + 36L, 4) + "WAVE".encodeToByteArray() + ByteArray(32) + file.data
        private fun be(value: Long) = le(value, 4).reversedArray()
    }
    private class Store : DriverStore {
        val values = mutableMapOf("platformIdentity" to "android:test")
        override fun getString(key: String) = values[key]
        override fun putString(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
        override fun getBytes(key: String): ByteArray? = null
        override fun putBytes(key: String, value: ByteArray?) {}
        override fun keys(): Set<String> = values.keys
    }
    private inner class Session(override val link: GattLink, override val store: DriverStore) : DriverSession {
        override val toolbox = object : Toolbox {
            override val crypto: CryptoPort get() = error("unused")
            override fun opusDecoder(sampleRate: Int, channels: Int): OpusDecoder {
                assertEquals(16000, sampleRate); assertEquals(1, channels)
                return object : OpusDecoder {
                    override fun decode(packet: ByteArray): ShortArray {
                        assertEquals(40, packet.size)
                        return ShortArray(320) { packet[0].toShort() }
                    }
                    override fun close() { (link as Card).decodersClosed++ }
                }
            }
        }
        override val clock = object : ClockPort { override fun nowEpochMillis() = now; override fun monotonicMillis() = 0L; override fun zoneOffsetMinutes() = zone }
        override val extras = object : PlatformExtras {}
        override fun schedule(name: String, everyMillis: Long, task: suspend () -> Unit) = error("unused")
        override fun log(level: LogLevel, message: String) {}
    }
    private suspend fun open(card: Card, store: Store = Store()) = SonicloudDriver().open(Session(card, store))

    @Test fun selectedLiveInputDecodesEarlyPacketsAndOnlyCreditsProcessedAudio() = runTest {
        val card = Card(mutableListOf(item("note20261224-200000", 20)))
        val connection = open(card)
        assertTrue(Capability.LiveAudio in connection.capabilities)
        assertFalse(card.commands.contains(1 to 0))
        val input = connection.live!!
        input.start()
        card.audio(); runCurrent()
        val chunks = input.frames.take(2).toList()
        assertEquals(listOf(480,480), chunks.map { it.pcm.size })
        assertEquals(listOf(1,2,2,3), chunks.flatMap { listOf(it.pcm.first().toInt(),it.pcm.last().toInt()) })
        assertEquals(listOf(0L,30L), chunks.map { it.origin!!.offsetMillis })
        assertEquals(1, card.decodersClosed)
        assertEquals(ErrorCode.StateConflict, (runCatching { connection.files!!.list() }.exceptionOrNull() as DeviceException).code)
        input.processed(chunks[0].origin!!, 480)
        input.captureFinished(false)
        input.processed(chunks[1].origin!!, 480)
        input.captureFinished(true)
        input.stop()
        assertEquals(2, card.state)
        assertEquals(listOf(MillisRange(0,30)), connection.files!!.list().single().liveCovered)
        connection.close()
        assertEquals(1, card.commands.count { it == 1 to 2 })
    }

    @Test fun standaloneRecordingAndPausedOrUnknownCardAreNeverRestartedOrStopped() = runTest {
        for (initial in listOf(1, 3, null)) {
            val card = Card(mutableListOf()).apply { state = initial }
            val connection = open(card)
            connection.live!!.start()
            if (initial == 1) {
                card.audio()
                assertNull(connection.live!!.frames.first().origin)
            }
            connection.live!!.stop()
            connection.close()
            assertTrue(card.commands.none { it.first == 1 })
        }
    }

    @Test fun packetLossStopsPositionClaimsAndSilenceOnTheLinkReturnsControl() = runTest {
        val card = Card(mutableListOf())
        val connection = open(card)
        val input = connection.live!!
        input.start()
        card.audio(lost = true); card.audio()
        val seen = mutableListOf<AudioChunk>()
        val error = runCatching { input.frames.toList(seen) }.exceptionOrNull()
        assertEquals(ErrorCode.Timeout, (error as DeviceException).code)
        assertEquals(2, seen.size)
        assertTrue(seen.all { it.origin == null })
        card.writing = "another-recording"
        connection.close()
        assertFalse(card.commands.contains(1 to 2))
    }

    @Test fun hardwarePauseSurvivesReconnectAndBadAudioNeverReachesTheMicrophone() = runTest {
        val store = Store()
        val card = Card(mutableListOf())
        val connection = open(card, store)
        connection.live!!.start(); runCurrent()
        card.pause(); runCurrent()
        card.audio(); runCurrent() // 在途尾包不能解除按键暂停
        assertEquals(RecordingState.Paused, connection.status.value.recording)
        assertEquals(ErrorCode.StateConflict, (runCatching { connection.live!!.frames.first() }.exceptionOrNull() as DeviceException).code)
        connection.close()
        card.reconnect(); card.state = 2
        val next = open(card, store)
        next.live!!.start()
        assertEquals(1, card.commands.count { it == 1 to 0 })
        card.invalidAudio()
        assertEquals(ErrorCode.ProtocolError, (runCatching { next.live!!.frames.first() }.exceptionOrNull() as DeviceException).code)
        next.close()
    }

    @Test fun leadingZeroSamplesAndControlEventsDoNotSwitchAwayFromThePhone() = runTest {
        val card = Card(mutableListOf())
        val connection = open(card)
        val input = connection.live!!
        input.start()
        card.audio(silent = true)
        val first = async { input.frames.first() }
        runCurrent()
        assertFalse(first.isCompleted)
        card.audio()
        assertEquals(60L, first.await().origin!!.offsetMillis)
        connection.close()
    }
    private suspend fun DriverConnection.take(file: RecordingFile, from: Long = 0) = files!!.read(file, from).toList().fold(ByteArray(0)) { a, b -> a + b }

    @Test fun matchesPublishedFrameAndNames() {
        // QS668 公开协议里的示例帧
        val expected = "5a039e201e000202000000006e6f746532303236303731302d3136323933382e77617600"
        val frame = SonicloudProtocol.frame(3, 2, 2, SonicloudProtocol.download("note20260710-162938.wav", 0))
        assertEquals(expected, frame.joinToString("") { "%02x".format(it) }); assertEquals(36, frame.size)
        assertEquals(at("2026-07-10T16:29:38"), SonicloudProtocol.localTime("note20260710-162938"))
        assertEquals(at("2026-02-09T08:01:02"), SonicloudProtocol.localTime("call 2026-02-09_08-01-02"))
        assertNull(SonicloudProtocol.localTime("note 2070-00-00_00-02-08")); assertNull(SonicloudProtocol.localTime("REC001"))
        val ad = Advertisement("h", "CB08", setOf(SonicloudProtocol.SERVICE), emptyMap(), -50)
        assertEquals(MatchConfidence.Certain, SonicloudDriver().match(ad)); assertEquals("SoniCloud 录音卡 CB08", SonicloudDriver().label(ad))
        assertEquals("QS668 录音卡", SonicloudDriver().label(ad.copy(name = "QS668"))); assertEquals("SoniCloud 录音卡", SonicloudDriver().label(ad.copy(name = null)))
        assertEquals(MatchConfidence.None, SonicloudDriver().match(ad.copy(services = emptySet())))
    }

    @Test fun syncsClockAndReadsCompressedFilesInEveryListLayout() = runTest {
        val names = listOf("note20261224-090000", "note20261224-100000", "call20261224-110000", "note20261224-120000")
        for (layout in 0..2) {
            val card = Card(names.mapIndexed { i, name -> item(name, 10L + i) }.toMutableList()).apply {
                fixed = layout == 0; endMark = layout != 1; zeroCrc = layout == 1; batteryOnKeys = layout == 1; if (layout == 1) state = null
                if (layout == 2) { items.clear(); items += item("note 2026-12-24_09-00-00", 12); items += item("note 2026-12-24_10-00-00", 13) }
            }
            val connection = open(card)
            assertEquals(listOf(2026, 12, 24, 20, 0, 0), card.clock)
            assertEquals(88, connection.status.value.batteries.single().percent)
            assertEquals(4000L * 1024, connection.status.value.storage!!.totalBytes)
            val files = connection.files!!.list()
            assertEquals(if (layout == 2) 2 else 4, files.size)
            assertEquals(at("2026-12-24T01:00:00"), files.first().start.epochMillis)
            assertEquals(AudioFileFormat.Opus20, files.first().format)
            assertEquals(if (layout == 2) 12_000L else 10_000L, files.first().durationMillis)
            for (file in files) assertArrayEquals(card.items.first { it.name == file.id }.data, connection.take(file))
            assertTrue(card.requests.all { it.first.endsWith(".opus") }); assertTrue("每帧都要应答", card.acks.size > 100)
            assertTrue("绝不删卡里的录音", card.commands.none { it.first == 2 && it.second in 8..9 })
            connection.close()
        }
    }

    @Test fun lostDataIsFetchedAgainFromWhereItBroke() = runTest {
        val card = Card(mutableListOf(item("note20261224-090000", 60)))
        val connection = open(card); val file = connection.files!!.list().single(); card.requests.clear(); card.loseAt = 50_100
        assertArrayEquals(card.items.single().data, connection.take(file))
        assertEquals(listOf(0L, 50_000L), card.requests.map { it.second })
        // 断开后续传
        assertArrayEquals(card.items.single().data.copyOfRange(8_192, 120_000), connection.take(file, 8_192))
        connection.close()
    }

    @Test fun lostWavDataAndLostLastFrameAreFetchedAgain() = runTest {
        val card = Card(mutableListOf(item("note20261224-090000", 20))).apply { opus = false }
        val connection = open(card); val file = connection.files!!.list().single(); val whole = card.wav(card.items.single())
        for (from in listOf(0L, 9_000L)) {
            card.requests.clear(); card.loseAt = 30_100
            assertArrayEquals(whole.copyOfRange(from.toInt(), whole.size), connection.take(file, from))
            // 现转的 WAV 只能从头要，已经收到的部分跳过
            assertEquals(listOf(0L, 0L), card.requests.map { it.second })
        }
        connection.close()
        // 丢的正好是最后一帧：结束帧的序号接不上，也要补
        val raw = Card(mutableListOf(item("note20261224-090000", 20)))
        val other = open(raw); val compressed = other.files!!.list().single(); raw.requests.clear(); raw.loseAt = 39_900
        assertArrayEquals(raw.items.single().data, other.take(compressed))
        assertEquals(listOf(0L, 39_800L), raw.requests.map { it.second })
        other.close()
    }

    @Test fun completeWavIsNotFetchedAgainWhenEndMarkSkipsNumber() = runTest {
        val card = Card(mutableListOf(item("note20261224-090000", 20))).apply { opus = false; endSkips = true }
        val connection = open(card); val file = connection.files!!.list().single(); val whole = card.wav(card.items.single())
        for (from in listOf(0, 9_000)) {
            card.requests.clear()
            assertArrayEquals(whole.copyOfRange(from, whole.size), connection.take(file, from.toLong()))
            assertEquals(1, card.requests.size)
        }
        // 真丢了最后一帧，仍然要补
        card.requests.clear(); card.loseAt = whole.size - 10L
        assertArrayEquals(whole, connection.take(file)); assertEquals(2, card.requests.size)
        connection.close()
    }

    @Test fun fallsBackToWavWhenCompressedIsUnavailable() = runTest {
        val card = Card(mutableListOf(item("note20261224-090000", 20))).apply { opus = false }
        val store = Store(); val connection = open(card, store); val file = connection.files!!.list().single()
        assertEquals(AudioFileFormat.Wav, file.format); assertNull(file.bytes); assertEquals(20_000L, file.durationMillis)
        val whole = card.wav(card.items.single())
        assertArrayEquals(whole, connection.take(file)); assertArrayEquals(whole.copyOfRange(9_000, whole.size), connection.take(file, 9_000))
        assertEquals("wav", store.getString("format")); connection.close()
        // 大小和时长对不上公开的压缩格式：只对这一份改用 WAV
        val mixed = Card(mutableListOf(item("note20261224-090000", 20), item("note20261224-100000", 60, 240_000)))
        val other = open(mixed)
        assertEquals(listOf(AudioFileFormat.Opus20, AudioFileFormat.Wav), other.files!!.list().sortedBy { it.id }.map { it.format }); other.close()
    }

    @Test fun skipsTheOneBeingRecordedAndEmptyOnes() = runTest {
        val card = Card(mutableListOf(item("note20261224-090000", 10), item("note20261224-093000", 0, 200), item("note20261224-195900", 30))).apply { state = 1; writing = "note20261224-195900" }
        val connection = open(card)
        assertEquals(listOf("note20261224-090000"), connection.files!!.list().map { it.id })
        assertEquals(RecordingState.Recording, connection.status.value.recording)
        card.state = 2
        assertEquals(2, connection.files!!.list().size); connection.close()
        // 问不到状态时，刚刚还在变的先不取
        card.reconnect(); card.state = null
        val blind = open(card)
        assertEquals(listOf("note20261224-090000"), blind.files!!.list().map { it.id })
        assertNull(blind.status.value.recording)
        assertTrue(card.requests.none { it.first.startsWith("note20261224-195900") })
        blind.close()
    }

    @Test fun missingCurrentNameDefersRecentRecordingEvenForTheFormatProbe() = runTest {
        val card = Card(mutableListOf(item("note20261224-090000", 12), item("note20261224-195900", 60))).apply { state = 1 }
        val connection = open(card)
        assertEquals(listOf("note20261224-090000"), connection.files!!.list().map { it.id })
        assertTrue(card.requests.isNotEmpty())
        assertTrue(card.requests.none { it.first.startsWith("note20261224-195900") })
        card.state = 2
        assertEquals(2, connection.files!!.list().size)
        connection.close()
    }

    @Test fun startTimesStayPutWhenTheTimeZoneOrClockChanges() = runTest {
        val store = Store()
        val card = Card(mutableListOf(item("note20261220-090000", 10), item("note 2070-00-00_00-02-08", 10))).apply { fixed = false }
        val connection = open(card, store); val files = connection.files!!; val since = files.autoFrom()!!
        assertEquals(now - 86_400_000L, since)
        val before = files.list().associate { it.id to it.start.epochMillis!! }
        assertEquals(at("2026-12-20T01:00:00"), before["note20261220-090000"])
        assertTrue("连接前就有的录音不自动同步", before.values.all { it < since })
        connection.close(); card.reconnect()
        // 飞到东京，卡重新对时；旧录音时间不变，新录音按东京时间算；没对过时的新录音按刚录完算
        now += 86_400_000L; zone = 540
        card.items += item("note20261225-200000", 10); card.items += item("note 2070-00-00_00-09-00", 20)
        val later = open(card, store); val after = later.files!!.list().associate { it.id to it.start.epochMillis!! }
        assertEquals(since, later.files!!.autoFrom())
        before.forEach { (id, start) -> assertEquals(id, start, after[id]) }
        assertEquals(now - 20_000, after["note 2070-00-00_00-09-00"])
        later.close(); card.reconnect(); now += 3_600_000
        card.items += item("note20261225-215000", 10)
        val last = open(card, store); val final = last.files!!.list().associate { it.id to it.start.epochMillis!! }
        assertEquals(at("2026-12-25T12:50:00"), final["note20261225-215000"]); assertEquals(after["note 2070-00-00_00-09-00"], final["note 2070-00-00_00-09-00"])
        last.close()
    }

    @Test fun deletesOnlyTheChosenOneAndChecksTheListAfterwards() = runTest {
        val names = listOf("note20261224-090000", "note20261224-100000", "note20261224-110000")
        // 两种固件各自的写法，都是一次就对；老固件不回结果也行
        for (variable in listOf(false, true)) for (answers in listOf(true, false)) {
            val names = if (variable) listOf("note 2026-12-24_09-00-00", "note 2026-12-24_10-00-00", "note 2026-12-24_11-00-00") else names
            val card = Card(names.map { item(it, 10) }.toMutableList()).apply { fixed = !variable; deleteByName = variable; answersDelete = answers }
            val connection = open(card); val files = connection.files!!; assertTrue(files.caps.delete)
            files.delete(files.list().first { it.id == names[1] })
            assertEquals(listOf(names[0], names[2]), card.items.map { it.name }); assertEquals(1, card.deletes.size)
            assertEquals(listOf(names[0], names[2]), files.list().map { it.id }); connection.close()
        }
        // 固件和列表格式不搭：换另一种写法
        val odd = Card(names.map { item(it, 10) }.toMutableList()).apply { deleteByName = true }
        val connection = open(odd); connection.files!!.run { delete(list().first()) }
        assertEquals(names.drop(1), odd.items.map { it.name }); assertEquals(2, odd.deletes.size); connection.close()
    }

    @Test fun deletionStopsWheneverSomethingIsOff() = runTest {
        val names = listOf("note20261224-090000", "note20261224-100000")
        suspend fun attempt(change: Card.() -> Unit, before: Card.() -> Unit = {}): Pair<ErrorCode?, Card> {
            val card = Card(names.map { item(it, 10) }.toMutableList()).apply(change); val connection = open(card)
            val file = connection.files!!.list().first(); card.before()
            val code = try { connection.files!!.delete(file); null } catch (e: DeviceException) { e.code }
            connection.close(); return code to card
        }
        attempt({ refuses = true }).let { (code, card) -> assertEquals(ErrorCode.VendorError, code); assertEquals(2, card.items.size) }
        assertEquals("别的也没了要停下", ErrorCode.ProtocolError, attempt({ wipes = true }).first)
        attempt({}) { items[0] = item(names[0], 20) }.let { (code, card) -> assertEquals(ErrorCode.StateConflict, code); assertTrue(card.deletes.isEmpty()) }
        attempt({}) { state = 1; writing = names[0] }.let { (code, card) -> assertEquals(ErrorCode.StateConflict, code); assertTrue(card.deletes.isEmpty()) }
        assertEquals("只剩一份又没答复，不敢说删掉了", ErrorCode.Timeout, attempt({ items.removeAt(1); answersDelete = false; endMark = false }).first)
        assertNull(attempt({ items.removeAt(1) }).first)
    }

    @Test fun anEmptyCardIsNotAnError() = runTest {
        val connection = open(Card(mutableListOf())); assertTrue(connection.files!!.list().isEmpty()); connection.close()
    }

    @Test fun anotherDeviceWithTheSameServiceIsRefused() = runTest {
        val card = Card(mutableListOf()).apply { answersBattery = false }
        assertEquals(ErrorCode.Timeout, try { open(card); null } catch (e: DeviceException) { e.code })
        assertTrue("没认出来之前不改它的时间", card.clock.isEmpty())
    }

    @Test fun damagedAndSplitFramesAreHandled() {
        val parser = SonicloudProtocol.Parser()
        val good = SonicloudProtocol.frame(1, 0, 4, byteArrayOf(50)); val bad = SonicloudProtocol.frame(2, 0, 4, byteArrayOf(51)).also { it[8] = 99 }
        val stream = byteArrayOf(1, 0x5A) + good + bad + SonicloudProtocol.frame(3, 3, null) + SonicloudProtocol.frame(4, 0, 4, byteArrayOf(52))
        val seen = stream.toList().chunked(5).flatMap { parser.feed(it.toByteArray()) }
        assertEquals(listOf(50, 52), seen.map { it.body.single().toInt() })
        assertTrue(SonicloudProtocol.entries(byteArrayOf(0, 0, 0, 0)).isEmpty()); assertTrue(SonicloudProtocol.entries(ByteArray(20) { -1 }).isEmpty())
    }
}
