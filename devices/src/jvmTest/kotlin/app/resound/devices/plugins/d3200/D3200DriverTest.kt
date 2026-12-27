package app.resound.devices.plugins.d3200

import app.resound.devices.driver.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 合成向量由 PR 的编码函数构造；假密码插口只验证编排，真实加密向量另测。 */
class D3200DriverTest {
    private val file = 1730000000L
    private class Store : DriverStore {
        private val strings=mutableMapOf("platformHandle" to "handle", "platformIdentity" to "test:handle")
        override fun getString(key:String)=strings[key]
        override fun putString(key:String,value:String?) { if (value==null) strings.remove(key) else strings[key]=value }
        override fun getBytes(key:String):ByteArray?=null
        override fun putBytes(key:String,value:ByteArray?) {}
        override fun keys():Set<String> = strings.keys
    }
    private class FakeCrypto : CryptoPort {
        val shared=ByteArray(32) { 7 }
        override fun randomBytes(size:Int)=ByteArray(size)
        override fun sha256(data:ByteArray)=ByteArray(32)
        override fun hmacSha256(key:ByteArray,data:ByteArray)=ByteArray(32)
        override fun hkdfSha256(ikm:ByteArray,salt:ByteArray,info:ByteArray,length:Int)=ByteArray(length)
        override fun p256KeyPair()=object:P256KeyPair { override val publicKey=byteArrayOf(4)+ByteArray(64) }
        override fun p256Ecdh(own:P256KeyPair,peerPublic:ByteArray)=shared
        override fun p256VerifyDer(spkiPublicKey:ByteArray,data:ByteArray,derSignature:ByteArray)=true
        override fun aesCtr(key:ByteArray,iv:ByteArray,data:ByteArray)=data
        override fun aesGcmEncrypt(key:ByteArray,nonce:ByteArray,plain:ByteArray,aad:ByteArray)=plain
        override fun aesGcmDecrypt(key:ByteArray,nonce:ByteArray,sealed:ByteArray,aad:ByteArray)=sealed
    }
    private inner class Link(private val crypto: FakeCrypto): GattLink {
        val notifications=MutableSharedFlow<ByteArray>(extraBufferCapacity=64)
        var recording=true
        var firmware="04.92"
        var serial:String?=null
        var requests=0
        var deletes=0
        var savedExists=true
        var refuseFiles=false
        var audioSink: (suspend (ByteArray) -> Unit)? = null
        fun reply(command:Int,p:ByteArray):ByteArray {
            val size=p.size+10
            val result=byteArrayOf(9,0xff.toByte(),0,0,1,(command ushr 8).toByte(),command.toByte(),size.toByte(),(size ushr 8).toByte())+p+byteArrayOf(0)
            result[result.lastIndex]=result.dropLast(1).sumOf { it.toInt() and 255 }.toByte()
            return result
        }
        fun unit(seq:Long):ByteArray = D3200Protocol.le32(seq)+byteArrayOf(0)+ByteArray(160).apply { this[0]=0xf8.toByte() }+byteArrayOf(0)
        override fun maxWriteLength(withResponse:Boolean)=514
        override suspend fun read(service:String,characteristic:String)=byteArrayOf()
        override fun notifications(service:String,characteristic:String):Flow<ByteArray> = notifications
        override suspend fun write(service:String,characteristic:String,bytes:ByteArray,withResponse:Boolean) {
            when (val command=D3200Protocol.command(bytes)) {
                0x0101 -> {
                    val p=ByteArray(51); p[1]=7; p[2]=1; firmware.encodeToByteArray().copyInto(p,3)
                    serial?.encodeToByteArray()?.copyInto(p,8); p[50]=if(recording) 1 else 0
                    notifications.emit(reply(command,p))
                }
                0x2e01 -> notifications.emit(reply(command,byteArrayOf(4)+ByteArray(64)+crypto.shared))
                0x1a0e -> notifications.emit(reply(command,byteArrayOf(0,0)+D3200Protocol.le32(file)+D3200Protocol.le32(40)))
                0x1b0e -> notifications.emit(reply(command,if(refuseFiles) byteArrayOf(0xff.toByte()) else if(savedExists) byteArrayOf(1,0)+D3200Protocol.le32(file)+D3200Protocol.le32(file+1)+D3200Protocol.le32(40)+ByteArray(8) else ByteArray(10)))
                0x1a10 -> { deletes++;savedExists=false;notifications.emit(reply(command,byteArrayOf())) }
                0x1a05 -> notifications.emit(reply(command,byteArrayOf(1,4,168.toByte(),192.toByte(),0xbb.toByte(),1)))
                0x1a0f -> notifications.emit(reply(command,byteArrayOf()))
                0x1882 -> {
                    recording = D3200Protocol.payload(bytes).single().toInt() == 1
                    notifications.emit(reply(command,byteArrayOf(if (recording) 1 else 2)))
                }
                0x1a07 -> {
                    requests++
                    val p=ByteArray(87); D3200Protocol.le32(file).copyInto(p,0); D3200Protocol.le32(332).copyInto(p,4)
                    ("soundcored3200".encodeToByteArray()+ByteArray(32)).copyInto(p,24)
                    notifications.emit(reply(command,p))
                    val audio = reply(0x1a08,unit(0)+unit(1))
                    audioSink?.invoke(audio) ?: notifications.emit(audio)
                }
                else -> error("unexpected command $command")
            }
        }
    }
    private inner class Session(val crypto:FakeCrypto=FakeCrypto(), serial: ClassicSerialPort? = null, network: LocalFileNetworkPort? = null) : DriverSession {
        val fakeLink=Link(crypto)
        override val link:GattLink=fakeLink
        override val store=Store()
        override val clock=object:ClockPort { override fun nowEpochMillis()=1731000000000L; override fun monotonicMillis()=0L; override fun zoneOffsetMinutes()=0 }
        override val extras: PlatformExtras = if(network == null) object:PlatformExtras { override val classicSerial = serial }
            else object:LocalFileNetworkExtras { override val classicSerial = serial;override val fileNetwork = requireNotNull(network) }
        var heartbeat: (suspend () -> Unit)? = null
        var heartbeatMillis = 0L
        override val toolbox=object:Toolbox {
            override val crypto:CryptoPort=this@Session.crypto
            override fun opusDecoder(sampleRate:Int,channels:Int)=object:OpusDecoder {
                override fun decode(packet:ByteArray)=ShortArray(320*channels) { 1 }
                override fun close() {}
            }
        }
        override fun schedule(name:String,everyMillis:Long,task:suspend ()->Unit)=object:ScheduledTask { override fun cancel() {} }
        override fun keepAlive(everyMillis:Long,task:suspend ()->Unit): ScheduledTask {
            heartbeatMillis=everyMillis; heartbeat=task
            return object:ScheduledTask { override fun cancel() { heartbeat=null } }
        }
        override fun log(level:LogLevel,message:String) {}
    }
    @Test fun deleteRequiresExplicitReceiptAndStoppedDeviceThenRelists() = runTest {
        val network = object : LocalFileNetworkPort {
            override val status = MutableStateFlow(LocalFileNetworkStatus(LocalFileNetworkPhase.Idle))
            override suspend fun detachBluetooth() { error("maintenance must keep Bluetooth") }
            override suspend fun open(config: LocalFileNetworkConfig): LocalFileNetworkChannel = error("maintenance must keep Bluetooth")
            override fun clearPeerTrust() {}
        }
        val session=Session(network = network);session.fakeLink.recording=false;session.store.putString("fastTransfer","true")
        val connection=D3200Driver().open(session);val files=connection.files!!;val entry=files.list().single()
        (connection as DeviceFileMaintenanceConnection).prepareFileMaintenance()
        assertEquals(320,files.read(entry,0).toList().sumOf { it.size })
        assertEquals(1,session.fakeLink.requests)
        try { files.delete(entry);fail("not confirmed") } catch(e:DeviceException) { assertEquals(ErrorCode.NotConfirmed,e.code) }
        files.confirm(entry,ByteArray(32));session.fakeLink.recording=true
        try { files.delete(entry);fail("still recording") } catch(e:DeviceException) { assertEquals(ErrorCode.StateConflict,e.code) }
        assertEquals(0,session.fakeLink.deletes)
        session.fakeLink.recording=false;files.confirm(entry,ByteArray(32));files.delete(entry)
        assertEquals(1,session.fakeLink.deletes);assertTrue(files.list().isEmpty());connection.close()
    }
    @Test fun wifiHandoffPreservesCryptoAndResumesAtPacketBoundary() = runTest {
        assertEquals("08ee0000001a071200f2010000785634121b",D3200Protocol.wifiRequest(0x12345678,3))
        val inbound=Channel<ByteArray>(Channel.UNLIMITED);var detached=0;var closed=0
        lateinit var session: Session
        val network=object:LocalFileNetworkPort {
            override val status=MutableStateFlow(LocalFileNetworkStatus(LocalFileNetworkPhase.Idle))
            override suspend fun detachBluetooth() { detached++ }
            override fun clearPeerTrust() {}
            override suspend fun open(config:LocalFileNetworkConfig):LocalFileNetworkChannel {
                assertEquals("192.168.4.1",config.ipv4);assertEquals(443,config.port)
                assertEquals("okhttp/3.12.13.18",config.webSocketUserAgent);assertFalse(config.requestCompression)
                assertTrue(config.allowExpiredPeerCertificate)
                return object:LocalFileNetworkChannel {
                    override val incoming=inbound.receiveAsFlow()
                    override suspend fun sendText(value:String) {
                        if(value=="FINISH")return
                        assertEquals(36,value.length)
                        val p=ByteArray(87);D3200Protocol.le32(file).copyInto(p,0);D3200Protocol.le32(332).copyInto(p,4)
                        ("soundcored3200".encodeToByteArray()+ByteArray(32)).copyInto(p,24)
                        inbound.send(session.fakeLink.reply(0x1a07,p))
                        inbound.send(session.fakeLink.reply(0x1a08,session.fakeLink.unit(0)+session.fakeLink.unit(1)))
                    }
                    override suspend fun close() { closed++;inbound.close() }
                }
            }
        }
        session=Session(network=network);session.store.putString("fastTransfer","true");session.fakeLink.recording=false
        val connection=D3200Driver().open(session);val entry=connection.files!!.list().single()
        assertEquals(160,connection.files!!.read(entry,160).toList().sumOf { it.size })
        assertEquals(1,detached);assertEquals(0,session.fakeLink.requests)
        connection.close();assertEquals(1,closed)
    }
    @Test fun handshakeLiveAndRefreshKeepAudioAndCoverage() = runTest {
        val session=Session(); val driver=D3200Driver(); val connection=driver.open(session)
        assertEquals(80,connection.status.value.batteries.first().percent)
        val frame=Channel<AudioChunk>(1)
        val collector=backgroundScope.launch { connection.live!!.frames.collect { frame.send(it) } }
        val chunk=withTimeout(5_000) { frame.receive() }
        assertEquals(480,chunk.pcm.size); assertEquals(ChunkOrigin(file.toString(),0),chunk.origin)
        connection.controls.refresh()
        connection.live!!.processed(requireNotNull(chunk.origin),chunk.pcm.size)
        connection.live!!.captureFinished(false)
        collector.cancelAndJoin()
        session.fakeLink.recording=false
        val files=connection.files!!.list()
        assertEquals(listOf(MillisRange(0,30)),files.single().liveCovered)
        connection.close()
        val reopened=driver.open(session)
        assertEquals(listOf(MillisRange(0,30)),reopened.files!!.list().single().liveCovered)
        reopened.close()
    }
    @Test fun savedFileListReadAndRecordingConflict() = runTest {
        val session=Session(); session.fakeLink.recording=false
        val connection=D3200Driver().open(session)
        val file=connection.files!!.list().single()
        assertEquals(40L,file.durationMillis); assertEquals(320L,file.bytes)
        val chunks=connection.files!!.read(file,0).toList()
        assertEquals(320,chunks.sumOf { it.size }); assertEquals(1,session.fakeLink.requests)
        session.fakeLink.recording=true
        try { connection.files!!.list(); fail("recording must prevent backfill") }
        catch (e:DeviceException) { assertEquals(ErrorCode.StateConflict,e.code) }
        connection.close()
    }
    /** 卡 366：安克国际版 03.56 起不认证就只回一个 0xFF；能连上，但不能当成“没有录音” */
    @Test fun unauthenticatedFirmwareConnectsButRefusesTheFileList() = runTest {
        val session=Session(); session.fakeLink.recording=false; session.fakeLink.firmware="03.66"; session.fakeLink.refuseFiles=true
        val connection=D3200Driver().open(session)
        assertEquals("03.66",connection.identity.firmware.first { it.part==1 }.version)
        try { connection.files!!.list(); fail("拒绝不能当成空列表") } catch (_: IllegalArgumentException) {}
        connection.close()
    }
    @Test fun liveAudioOnLightSerialIsNotConsumedAsAReceipt() = runTest {
        checkSerialAudio(backfill = false)
    }
    @Test fun savedAudioOnLightSerialPreservesAllPackets() = runTest {
        checkSerialAudio(backfill = true)
    }
    private suspend fun checkSerialAudio(backfill: Boolean) {
        val wire = Channel<ByteArray>(Channel.UNLIMITED)
        var closes = 0
        val serial = object : ClassicSerialPort {
            override suspend fun open(serviceUuid: String) = object : SerialChannel {
                override val incoming = wire.receiveAsFlow()
                override suspend fun send(bytes: ByteArray) {
                    wire.send(byteArrayOf(0xaa.toByte(),0x55,2,0x2c,1,2,1,0,0,0x57))
                }
                override suspend fun close() { closes++; wire.close() }
            }
        }
        val session = Session(serial = serial)
        session.store.putString("light", "1")
        session.fakeLink.recording = !backfill
        session.fakeLink.audioSink = { audio ->
            // RFCOMM reads need not align with protocol frames.
            wire.send(audio.copyOfRange(0, 13))
            wire.send(audio.copyOfRange(13, audio.size))
        }
        val connection = D3200Driver().open(session)
        try {
            if (backfill) {
                val file = connection.files!!.list().single()
                val bytes = withTimeout(5_000) { connection.files!!.read(file, 0).toList() }
                assertEquals(320, bytes.sumOf { it.size })
            } else {
                val chunk = withTimeout(5_000) { connection.live!!.frames.first() }
                assertEquals(480, chunk.pcm.size)
                assertEquals(ChunkOrigin(file.toString(), 0), chunk.origin)
            }
            session.heartbeat!!.invoke()
            connection.controls.refresh()
        } finally { connection.close() }
        assertEquals(1, closes)
    }
    @Test fun lightCommandsRequireVerifiedFirmwareAndUseTwoSecondHeartbeat() = runTest {
        val sent=mutableListOf<ByteArray>(); val receipts=MutableSharedFlow<ByteArray>(extraBufferCapacity=4)
        var closed=false
        val serial=object:ClassicSerialPort {
            override suspend fun open(serviceUuid:String):SerialChannel = object:SerialChannel {
                override val incoming = receipts.asSharedFlow()
                override suspend fun send(bytes:ByteArray) { sent += bytes; receipts.emit(byteArrayOf(0xaa.toByte(),0x55,2,0x2c,1,2,1,0,0,0x57)) }
                override suspend fun close() { closed=true }
            }
        }
        val session=Session(serial=serial)
        val connection=D3200Driver().open(session)
        assertEquals(listOf(0,1,2),connection.controls.lightModes().map { it.id })
        connection.controls.setLight(1)
        assertEquals(2000L,session.heartbeatMillis); assertArrayEquals(BeanLight.command(false),sent.single())
        session.heartbeat!!.invoke(); assertEquals(2,sent.size)
        connection.controls.setLight(0); assertTrue(closed); assertNull(session.heartbeat)
        connection.close()
        val other=Session(serial=serial); other.fakeLink.firmware="04.91"
        val unverified=D3200Driver().open(other)
        assertEquals(listOf(0),unverified.controls.lightModes().map { it.id })
        try { unverified.controls.setLight(1); fail("unverified firmware") } catch (e:DeviceException) { assertEquals(ErrorCode.Unsupported,e.code) }
        assertEquals(2,sent.size); unverified.close()
    }
    @Test fun manualPauseSurvivesReconnectAndBlocksAutomaticStart() = runTest {
        val session=Session(); val driver=D3200Driver(); val first=driver.open(session)
        first.settings!!.set("autoStart",SettingValue.Bool(true))
        assertEquals(RecordingState.Stopped,first.controls.setRecording(RecordingState.Paused))
        assertFalse(session.fakeLink.recording); first.close()
        val second=driver.open(session)
        second.live!!.start()
        assertFalse(session.fakeLink.recording)
        assertEquals(RecordingState.Recording,second.controls.setRecording(RecordingState.Recording))
        assertTrue(session.fakeLink.recording); second.close()
    }
    @Test fun stoppingWhileWaitingForDeviceRecordingReleasesTheStream() = runTest {
        val session=Session(); session.fakeLink.recording=false
        val connection=D3200Driver().open(session); val live=connection.live!!
        live.start()
        val waiting=async { live.frames.toList() }
        yield(); live.stop()
        assertTrue(withTimeout(1000) { waiting.await() }.isEmpty())
        assertEquals(0,session.fakeLink.requests)
        connection.close()
    }
    @Test fun reconnectRejectsDifferentSerialBeforeTransfer() = runTest {
        val session = Session()
        session.store.putString("expectedDeviceId", "d3200:testserial009999")
        session.fakeLink.serial = "TESTSERIAL001234"
        try { D3200Driver().open(session); fail("wrong device") }
        catch (e: DeviceException) { assertEquals(ErrorCode.ProtocolError, e.code) }
    }

    @Test fun validReportedSerialUsesGlobalIdentityOtherwiseFallsBack() = runTest {
        val session=Session(); session.fakeLink.serial="TESTSERIAL001234"
        val connection=D3200Driver().open(session)
        assertEquals(DeviceId("d3200:testserial001234"),connection.identity.id)
        assertEquals(IdScope.Global,connection.identity.scope); connection.close()
        val unknown=Session(); unknown.fakeLink.serial="0000000000000000"
        val fallback=D3200Driver().open(unknown)
        assertEquals(DeviceId("test:handle"),fallback.identity.id)
        assertEquals(IdScope.PlatformLocal,fallback.identity.scope); fallback.close()
    }
}
