package app.resound.devices.android

import app.resound.devices.*
import app.resound.devices.plugins.d3200.D3200Driver
import app.resound.devices.plugins.d3200.D3200Ogg
import app.resound.devices.plugins.dayotag.DayoTagDriver
import app.resound.devices.plugins.sonicloud.SonicloudDriver
import java.io.File
import java.io.RandomAccessFile

/** 唯一品牌装配目录；实际 MTU 由 GATT 协商并反馈给驱动。 */
internal object DriverCatalog {
    fun registered(): List<RegisteredDriver> {
        val driver = D3200Driver()
        val transport = DeviceCard(driver.meta.id, driver.meta.name.zh, 1, "0.2.22", CardStatus.Trial, Transport.Ble,
            CardMatch(), link = LinkParams(mtu = 517), offline = OfflineMode.Files, filePlugin = driver.meta.id)
        val tag = DayoTagDriver()
        val tagTransport = DeviceCard(tag.meta.id, tag.meta.name.zh, 1, "0.9.3", CardStatus.Trial, Transport.Ble,
            CardMatch(), link = LinkParams(mtu = 517), offline = OfflineMode.Files, filePlugin = tag.meta.id)
        val card = SonicloudDriver()
        val cardTransport = DeviceCard(card.meta.id, card.meta.name.zh, 1, "0.9.3", CardStatus.Trial, Transport.Ble,
            CardMatch(), link = LinkParams(mtu = 517), offline = OfflineMode.Files, filePlugin = card.meta.id)
        return listOf(RegisteredDriver(driver, transport, discovery = BleDiscovery(driver.scanService, "classicAddress", driver::broadcastAddress)),
            RegisteredDriver(tag, tagTransport, liveInput = false, archive = false, autoSync = true),
            RegisteredDriver(card, cardTransport, archive = false, autoSync = true, pickFiles = true, separateLiveAndFiles = true))
    }
    /** 定长裸 Opus 包按原协议封装到 Ogg，队列仍持久化原始数据以支持精确续传。 */
    fun encode(driverId: String, input: File, output: File): Boolean {
        val size = when (driverId) { "d3200" -> 160; "sonicloud" -> 40; else -> return false }
        RandomAccessFile(input, "r").use { source ->
            if (size == 40) {
                val start = ByteArray(4); if (source.length() >= 4) source.readFully(start); source.seek(0)
                if (String(start, Charsets.US_ASCII) == "RIFF") return false // 卡已经转成 WAV
            }
            // 录音卡的结尾可能有不满一包的零头，不要
            val end = if (size == 40) source.length() - source.length() % size else source.length()
            require(end > 0 && end % size == 0L)
            val first = ByteArray(size); source.readFully(first); source.seek(0)
            val channels = if (first[0].toInt() and 4 != 0) 2 else 1
            val head = "OpusHead".encodeToByteArray() + byteArrayOf(1,channels.toByte(),0,0,0x80.toByte(),0xbb.toByte(),0,0,0,0,0)
            val vendor = (if (size == 160) "TaoSheng D3200" else "TaoSheng").encodeToByteArray()
            fun le(n: Int) = ByteArray(4) { (n ushr (8*it)).toByte() }
            val tags = "OpusTags".encodeToByteArray() + le(vendor.size) + vendor + le(0)
            val serial = 0x44333230; var sequence = 0; var granule = 0L
            output.outputStream().buffered().use { sink ->
                sink.write(D3200Ogg.page(listOf(head),serial,sequence++,0,2))
                sink.write(D3200Ogg.page(listOf(tags),serial,sequence++,0))
                while (source.filePointer < end) {
                    val count = minOf(50L,(end-source.filePointer)/size).toInt()
                    val packets = (0 until count).map {
                        ByteArray(size).also { packet ->
                            source.readFully(packet); granule += if (size == 160) D3200Ogg.packetSamples(packet) else 960
                            require((if (packet[0].toInt() and 4 != 0) 2 else 1) == channels)
                        }
                    }
                    sink.write(D3200Ogg.page(packets,serial,sequence++,granule,if (source.filePointer==end) 4 else 0))
                }
            }
        }
        return true
    }
}
