package app.resound.devices

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.resound.data.CaptureDatabase
import app.resound.devices.android.*
import app.resound.devices.driver.*
import app.resound.devices.hub.*
import app.resound.diagnostics.FailureNotes
import app.resound.importer.TimelineSpreader
import app.resound.importer.deviceWav
import app.resound.ui.verify.fileDeviceLine
import app.resound.ui.verify.linkedDeviceSummary
import app.resound.ui.verify.syncInputText
import app.resound.capture.CaptureState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.CRC32

/** 卡 373：自己录音、按键绑定、一次只给一份的设备——绑定引导、逐份同步、时间还原、附近自动同步 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], manifest = Config.NONE, application = Application::class)
class DeviceFilesOnly373Test {
    private val address = "AA:BB:CC:DD:EE:FF"

    /** bound：设备认这部手机；others：还绑着别的 App */
    private class Tag(guided: Boolean = true) : DeviceDriver {
        var canDelete = false; var stubborn = ""; val stored = mutableListOf<RecordingFile>()
        var bound = false; var others = false; var press = true; var unbinds = 0; var opens = 0
        val release = CompletableDeferred<Unit>()
        val lost = MutableSharedFlow<DeviceException>(extraBufferCapacity = 1)
        override val meta = DriverMeta("tag", DriverTier.Plugin, Stability.Trial, LocalizedText("Tag"), bindingGuide = if (guided) BindingGuide(LocalizedText("按一下")) else null)
        override fun match(ad: Advertisement) = MatchConfidence.Certain
        override fun label(ad: Advertisement) = "Tag 1A2B"
        override suspend fun open(session: DriverSession): DriverConnection {
            opens++
            return object : DriverConnection, DeviceBinding {
                override val identity = DeviceIdentity(DeviceId("id"), IdScope.PlatformLocal, model = "Tag V2")
                override val capabilities = setOf(Capability.Files)
                override val live: LiveAudio? = null
                override val files = object : DeviceFiles {
                    override val caps = app.resound.devices.driver.FileCaps(true, true, canDelete, ChecksumAlgo.Crc32, Reclaim.Auto, true)
                    override suspend fun list(): List<RecordingFile> { if (!bound) throw DeviceException(ErrorCode.NotBound); return stored.toList() }
                    override fun read(file: RecordingFile, fromOffset: Long) = emptyFlow<ByteArray>()
                    override suspend fun confirm(file: RecordingFile, checksum: ByteArray?) {}
                    override suspend fun delete(file: RecordingFile) { if (file.id == stubborn) throw DeviceException(ErrorCode.VendorError); stored.removeAll { it.id == file.id } }
                }
                override val status = MutableStateFlow(DeviceStatusModel(recording = RecordingState.Stopped))
                override val controls = object : DeviceControls {}
                override val settings: DeviceSettings? = null
                override val policy = DriverPolicy()
                override val binding get() = this
                override val closed = MutableSharedFlow<DeviceException>()
                override suspend fun close() {}
                override suspend fun isBound() = bound
                override suspend fun bind(prompt: suspend (BindPrompt) -> Boolean) {
                    if (others) { prompt(BindPrompt.ReleaseOldOwner); release.await(); others = false; lost.emit(DeviceException(ErrorCode.Disconnected)); awaitCancellation() }
                    prompt(BindPrompt.PressButton)
                    delay(5_000)
                    if (!press) throw DeviceException(ErrorCode.BindTimeout)
                    bound = true
                }
                override suspend fun unbind() { unbinds++; bound = false }
            }
        }
    }
    private inner class Link(tag: Tag) : HubLink, GattLink {
        override val gatt get() = this
        override val disconnected = tag.lost
        override fun maxWriteLength(withResponse: Boolean) = 200
        override suspend fun read(service: String, characteristic: String) = byteArrayOf()
        override suspend fun write(service: String, characteristic: String, bytes: ByteArray, withResponse: Boolean) {}
        override fun notifications(service: String, characteristic: String) = emptyFlow<ByteArray>()
        override suspend fun close() {}
    }
    private val scheduled = mutableListOf<Boolean>()
    private var nearby = true
    private var away = false
    private fun TestScope.inputs(tag: Tag, schedule: Boolean = true): DeviceInputs {
        FailureNotes.install { }
        var rows = emptyList<RememberedDevice>()
        val cards = object : DeviceCards {
            override val cards = MutableStateFlow<List<InstalledCard>>(emptyList())
            override fun parse(json: String): Result<DeviceCard> = Result.failure(UnsupportedOperationException())
            override fun setEnabled(cardId: String, enabled: Boolean) {}
        }
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("files-373", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val clock = object : ClockPort {
            override fun nowEpochMillis() = testScheduler.currentTime
            override fun monotonicMillis() = testScheduler.currentTime
            override fun zoneOffsetMinutes() = 0
        }
        return DeviceInputs(cards, object : PairedDeviceStore {
            override fun read() = rows
            override fun write(devices: List<RememberedDevice>) { rows = devices }
        }, AndroidHubRepository(prefs), { _, _ -> if (away) throw DeviceException(ErrorCode.Disconnected) else Link(tag) }, object : Toolbox {
            override val crypto: CryptoPort get() = error("unused")
            override fun opusDecoder(sampleRate: Int, channels: Int): OpusDecoder = error("unused")
        }, clock, object : PlatformExtras {}, { flow { if (nearby) emit(Advertisement(address, "x", emptySet(), emptyMap(), -50)); awaitCancellation() } },
            { _, _ -> }, { DeviceIdentity(DeviceId("id"), IdScope.PlatformLocal) }, backgroundScope,
            registered = listOf(RegisteredDriver(tag, DeviceCard("tag", "tag", 1, "0", CardStatus.Trial, Transport.Ble, CardMatch()),
                liveInput = false, archive = false, autoSync = true)),
            onDriverLinked = { _, connection, _, _, _, _ -> connection.files!!.list() },
            scheduleManual = if (schedule) { _, _, quiet -> scheduled += quiet } else null)
    }
    private fun TestScope.connect(target: DeviceInputs) { target.startScan(); runCurrent(); target.pair(target.found.value.single()); runCurrent() }

    @Test fun guidesThroughReleaseReconnectAndPressThenSyncs() = runTest {
        val tag = Tag().apply { others = true }; val target = inputs(tag)
        connect(target)
        assertEquals("Tag 1A2B", target.found.value.single().name)
        assertFalse(target.hasLiveInput("tag", emptyList()))
        assertEquals(BindStep.Release, target.bindSteps.value[address])
        // 用户过了一分钟才解开，设备随即断开；重连后自动接着来
        advanceTimeBy(60_000); assertEquals(BindStep.Release, target.bindSteps.value[address])
        tag.release.complete(Unit); advanceTimeBy(3_000)
        assertTrue("${target.bindSteps.value}", target.bindSteps.value[address] is BindStep.Press)
        advanceTimeBy(6_000)
        assertEquals(BindStep.Done, target.bindSteps.value[address])
        assertEquals("Tag V2 1A2B", target.devices.value.single().name)
        assertEquals(listOf(false), scheduled)
        target.endBinding(address); runCurrent()
        assertEquals(1, target.devices.value.size); assertNull(target.devices.value.single().lastError)
        // 忘记时先解绑
        target.forget(address); advanceTimeBy(5_000)
        assertEquals(1, tag.unbinds); assertTrue(target.devices.value.isEmpty()); assertTrue(target.leavingDevices.value.isEmpty())
    }

    @Test fun missedPressCanBeRetriedAndGivingUpLeavesNothingBehind() = runTest {
        val tag = Tag().apply { press = false }; val target = inputs(tag)
        connect(target); advanceTimeBy(7_000)
        assertEquals(BindStep.Failed("没等到按键，再试一次"), target.bindSteps.value[address])
        target.startBinding(address); runCurrent()
        assertTrue(target.bindSteps.value[address] is BindStep.Press)
        target.endBinding(address); advanceTimeBy(2_000)
        assertTrue(target.bindSteps.value.isEmpty()); assertTrue(target.devices.value.isEmpty())
    }

    @Test fun neverReleasedSaysSo() = runTest {
        val target = inputs(Tag().apply { others = true })
        connect(target); advanceTimeBy(11 * 60_000)
        assertEquals(BindStep.Failed("原来的绑定还没解开，解开后再试一次"), target.bindSteps.value[address])
    }

    @Test fun opensOnlyWhenNearbyAndStopsAfterBeingUnbound() = runTest {
        val tag = Tag(); val target = inputs(tag, schedule = false)
        connect(target); advanceTimeBy(10_000); target.endBinding(address)
        val opens = tag.opens
        // 刚同步过不重复
        target.syncNearby(); advanceTimeBy(10_000); assertEquals(opens, tag.opens)
        advanceTimeBy(11 * 60_000)
        nearby = false; target.syncNearby(); advanceTimeBy(10_000); assertEquals("不在附近不去连", opens, tag.opens)
        advanceTimeBy(61_000); nearby = true; away = true
        target.syncNearby(); advanceTimeBy(40_000)
        assertNull("自动同步连不上不报错", target.devices.value.single().lastError)
        assertNull(target.manualSyncStates.value[address]?.message)
        advanceTimeBy(6 * 60_000); away = false; tag.bound = false
        target.syncNearby(); advanceTimeBy(10_000)
        assertEquals(opens + 1, tag.opens); assertEquals(setOf(address), target.unboundDevices.value)
        advanceTimeBy(60 * 60_000); target.syncNearby(); advanceTimeBy(10_000)
        assertEquals("解绑后不再自动连", opens + 1, tag.opens)
        // 点一下重新连接；中途放弃也不会丢掉这台设备
        target.startBinding(address); runCurrent(); target.endBinding(address); advanceTimeBy(2_000)
        assertEquals(1, target.devices.value.size)
        target.startBinding(address); advanceTimeBy(8_000)
        assertTrue(target.unboundDevices.value.isEmpty()); assertTrue(tag.bound)
    }

    // ---------- 能列全的录音卡（卡 374） ----------

    @Test fun aCardWithoutBindingSyncsRightAfterItIsChecked() = runTest {
        val target = inputs(Tag(guided = false).apply { bound = true })
        connect(target); advanceTimeBy(3_000)
        assertTrue(target.bindSteps.value.isEmpty()); assertEquals(listOf(false), scheduled); assertNull(target.devices.value.single().lastError)
        // 连得上但读不了录音：说明原因，不去同步
        scheduled.clear()
        val broken = inputs(Tag(guided = false)); connect(broken); advanceTimeBy(3_000)
        assertTrue(scheduled.isEmpty()); assertNotNull(broken.devices.value.single().lastError)
    }

    @Test fun onlyRecentRecordingsSyncOnTheirOwn() {
        val files = listOf(1_000L, 5_000L, 9_000L).map { DeviceFile("f$it", "f$it", 1, it, 1, FileFormat.Opus) }
        fun ids(selected: Set<String>?, from: Long?, unfinished: Set<String> = emptySet()) = filesToSync(files, selected, from, unfinished).map { it.id }
        assertEquals(listOf("f5000", "f9000"), ids(null, 5_000))
        assertEquals("以前挑过、没传完的接着传", listOf("f1000", "f9000"), ids(null, 6_000, setOf("f1000")))
        assertEquals(listOf("f1000"), ids(setOf("f1000"), 5_000))
        assertEquals(3, ids(null, null).size)
    }

    @Test fun onlyWholeImportsCountAsSynced() {
        val file = RecordingFile("a", FileState.Complete, 80, AudioFileFormat.Opus20, DeviceTime(1_000), 40)
        val row = DeviceTransfer("k", address, "a", "a", 80, 1_000, 40, "Opus", 0, 40, 1_000, imported = true)
        fun synced(row: DeviceTransfer) = syncedFiles(listOf(row), listOf(file)) == setOf("a")
        assertTrue(synced(row))
        assertFalse(synced(row.copy(key = "live-k")))
        for (other in listOf(row.copy(imported = false), row.copy(deleted = true), row.copy(toMillis = 20), row.copy(size = 81), row.copy(startedAt = 2_000), row.copy(key = "archive-k"))) assertFalse(synced(other))
    }

    @Test fun deletingStopsAtTheFirstFailureAndSkipsChangedOnes() = runTest {
        val tag = Tag(guided = false).apply { bound = true; canDelete = true }; val target = inputs(tag)
        connect(target); advanceTimeBy(3_000)
        fun file(id: String, bytes: Long = 10) = RecordingFile(id, FileState.Complete, bytes, AudioFileFormat.Opus20, DeviceTime(1_000), 1_000)
        tag.stored += listOf(file("a"), file("b", 99), file("c"), file("d"), file("e")); tag.stubborn = "d"
        val done = mutableListOf<String>()
        val code = try { target.deleteRecordings(address, listOf("a", "b", "c", "d", "e").map { file(it) }) { done += it.id }; null } catch (e: DeviceException) { e.code }
        assertEquals(ErrorCode.VendorError, code); assertEquals(listOf("a", "c"), done); assertEquals(listOf("b", "d", "e"), tag.stored.map { it.id })
        tag.canDelete = false
        assertEquals(ErrorCode.Unsupported, try { target.deleteRecordings(address, listOf(file("e"))) {}; null } catch (e: DeviceException) { e.code })
    }

    @Test fun wrongLengthIsThrownAwayAndFetchedAgain() = runBlocking {
        val root = File.createTempFile("card", "").apply { delete(); mkdirs() }
        try {
            suspend fun valid(format: AudioFileFormat, bytes: Long?, content: ByteArray): Boolean {
                val file = RecordingFile("a", FileState.Complete, bytes, format, DeviceTime(1_000), 1_000)
                val adapter = DriverFileAdapter("x", object : DeviceFiles {
                    override val caps = app.resound.devices.driver.FileCaps(true, false, false, null, Reclaim.Never, exactSize = true)
                    override suspend fun list() = listOf(file)
                    override fun read(file: RecordingFile, fromOffset: Long) = flowOf(content)
                    override suspend fun confirm(file: RecordingFile, checksum: ByteArray?) {}
                    override suspend fun delete(file: RecordingFile) {}
                })
                val local = File(root, "a").apply { writeBytes(content) }; val row = adapter.list(NoDeviceLink).single()
                adapter.download(NoDeviceLink, row, 0).collect(); return adapter.validSize(row, local)
            }
            assertTrue(valid(AudioFileFormat.Opus20, 80, ByteArray(80))); assertFalse(valid(AudioFileFormat.Opus20, 80, ByteArray(40)))
            val wav = "RIFF".toByteArray() + byteArrayOf(92, 0, 0, 0) + "WAVE".toByteArray() + ByteArray(88)
            assertTrue(valid(AudioFileFormat.Wav, null, wav)); assertFalse(valid(AudioFileFormat.Wav, null, wav.copyOf(90)))
        } finally { root.deleteRecursively() }
    }

    // ---------- 逐份同步 ----------

    private class Files(val rows: MutableList<Pair<RecordingFile, ByteArray>>, var damaged: String? = null) : DeviceFiles {
        override val caps = app.resound.devices.driver.FileCaps(true, true, false, ChecksumAlgo.Crc32, Reclaim.Auto, true)
        val confirmed = mutableListOf<String>(); val reads = mutableListOf<String>()
        private var given: String? = null; private val skipped = mutableSetOf<String>()
        override suspend fun remaining() = 2
        override suspend fun list(): List<RecordingFile> {
            given?.let { skipped += it }
            return rows.map { it.first }.firstOrNull { it.id !in skipped }.also { given = it?.id }.let(::listOfNotNull)
        }
        override fun read(file: RecordingFile, fromOffset: Long) = flow {
            reads += file.id
            val bytes = rows.first { it.first.id == file.id }.second
            emit(if (file.id == damaged) ByteArray(bytes.size) else bytes.copyOfRange(fromOffset.toInt(), bytes.size))
        }
        override suspend fun confirm(file: RecordingFile, checksum: ByteArray?) { confirmed += file.id; rows.removeAll { it.first.id == file.id }; given = null }
        override suspend fun delete(file: RecordingFile) = error("unused")
    }
    private fun recording(id: String, start: Long, seed: Int): Pair<RecordingFile, ByteArray> {
        val bytes = ByteArray(3_200) { (it * seed + 1).toByte() }
        val crc = CRC32().apply { update(bytes) }.value.toInt()
        return RecordingFile(id, FileState.Complete, bytes.size.toLong(), AudioFileFormat.OggOpus, DeviceTime(start), 100,
            java.nio.ByteBuffer.allocate(4).putInt(crc).array(), name = "$id.opus") to bytes
    }
    @Test fun confirmsOnlyWhatIsSavedAndSkipsWhatIsAlreadyHere() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(context, CaptureDatabase::class.java).setDriver(androidx.sqlite.driver.AndroidSQLiteDriver()).allowMainThreadQueries().build()
        val root = File(context.filesDir, "test-373").apply { deleteRecursively(); mkdirs() }
        try {
            val rows = listOf(recording("a", 1_000_000, 3), recording("bad", 2_000_000, 5), recording("c", 3_000_000, 7), recording("erased", 4_000_000, 9))
            val card = DeviceCard("tag", "tag", 1, "0", CardStatus.Trial, Transport.Ble, CardMatch(), offline = OfflineMode.Files, filePlugin = "tag")
            val imported = mutableListOf<String>(); val positions = mutableListOf<Pair<Int, Int?>>()
            suspend fun run(files: Files) = DeviceOneByOneSync("dev", "tag", files, db, { it.id != "erased" }, { at, total -> positions += at to total }) { adapter, file ->
                DeviceSync("dev", root, db, listOf(adapter), { source, f, _, _ -> assertEquals(3_200L, source.length()); imported += f.name })
                    .importSelected(card, NoDeviceLink, null, setOf(file.id))
            }.run()
            val first = Files(rows.toMutableList(), damaged = "bad")
            assertEquals(1, run(first))
            assertEquals(listOf("a.opus", "c.opus"), imported)
            assertEquals(listOf("a", "c", "erased"), first.confirmed)
            assertEquals("校验不对要重传三次", 3, first.reads.count { it == "bad" })
            assertEquals(listOf(1 to 2, 2 to 2, 3 to 3, 4 to 4), positions)
            // 上次确认没送到，设备又给了一遍：不重下、不重复导入，直接确认
            val second = Files(rows.take(2).toMutableList())
            assertEquals(0, run(second))
            assertEquals(listOf("bad"), second.reads); assertEquals(listOf("a", "bad"), second.confirmed)
            assertEquals(listOf("a.opus", "c.opus", "bad.opus"), imported)
        } finally { db.close(); root.deleteRecursively() }
    }

    // ---------- 时间还原 ----------

    @Test fun soundGoesBackToItsRealTimeWithSilenceBetween() = runBlocking {
        val timeline = listOf(AudioSpan(0, 100), AudioSpan(1_500, 50), AudioSpan(4_000, 100))
        val audio = ShortArray(260 * 16) { (it / 16 + 1).toShort() } // 第 n 毫秒的值是 n+1；比表多 10 毫秒
        val out = mutableListOf<Short>()
        TimelineSpreader(timeline) { block -> block.forEach(out::add) }.run {
            audio.toList().chunked(333).forEach { accept(it.toShortArray()) }; finish(4_110L * 16)
        }
        assertEquals(4_110 * 16, out.size)
        fun at(ms: Int) = out[ms * 16].toInt()
        assertEquals(listOf(1, 100, 0, 0, 101, 150, 0, 151, 250, 260), listOf(0, 99, 100, 1_499, 1_500, 1_549, 1_550, 4_000, 4_099, 4_109).map(::at))
        // 声音比表短：缺的地方是静音，时间不乱
        val source = File.createTempFile("tag", ".pcm"); val target = File.createTempFile("tag", ".wav")
        try {
            source.writeBytes(ByteArray(120 * 32) { 1 })
            deviceWav(source, target, FileFormat.Pcm16, DeviceSlice(0, 4_100, 0), timeline)
            val wav = target.readBytes()
            assertEquals(44 + 4_100 * 32, wav.size)
            assertEquals(listOf(1, 0, 1, 0), listOf(50, 700, 1_510, 4_050).map { wav[44 + it * 32].toInt() })
        } finally { source.delete(); target.delete() }
    }

    @Test fun listLineSaysWhatIsHappeningAndWhatToDo() {
        val d = DeviceState("a", "Tag", "tag", DeviceStatus.Disconnected, lastError = "连不上")
        val detail = DeviceSyncDetail(DeviceSyncPhase.Downloading, position = 3, expected = 12)
        assertEquals("已连接 · 正在同步第 3 段，共约 12 段" to false, fileDeviceLine(d, false, false, true, detail, linked = true))
        assertEquals("已连接 · 正在同步第 3 段" to false, fileDeviceLine(d, false, false, true, detail.copy(expected = null), linked = true))
        assertEquals("正在同步" to false, fileDeviceLine(d, false, false, true, detail, linked = false))
        assertEquals("已经解绑，点这里重新连接" to true, fileDeviceLine(d, true, false, false, detail))
        assertEquals("连不上" to true, fileDeviceLine(d, false, false, false, detail))
        assertEquals("已连接过，打开涛声时会自动同步" to false, fileDeviceLine(d.copy(lastError = null), false, false, false, detail))
    }

    @Test fun hardwareSummaryFollowsTheLinkEvenWhenTheMicrophoneIsThePhone() {
        val meta = app.resound.devices.android.DriverCatalog.registered().first { !it.liveInput }.driver.meta
        val card = HubDevice("a", "录音卡", meta, connection = ConnectionState.Connected)
        val syncing = mapOf("a" to ManualSyncState(running = true))
        assertEquals("已连接 · 正在同步", linkedDeviceSummary(listOf(card), syncing))
        assertEquals("录音卡 已连接", linkedDeviceSummary(listOf(card), emptyMap()))
        assertNull(linkedDeviceSummary(listOf(card.copy(connection = ConnectionState.WaitingReconnect)), syncing))
        assertEquals("涛声正在用手机麦克风收音", syncInputText(CaptureState.Listening, "手机麦克风"))
        assertEquals("涛声收音已暂停", syncInputText(CaptureState.Paused, "手机麦克风"))
    }
}
