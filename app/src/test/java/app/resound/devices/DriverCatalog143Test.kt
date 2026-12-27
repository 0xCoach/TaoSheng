package app.resound.devices

import app.resound.devices.android.DriverCatalog
import app.resound.devices.plugins.d3200.D3200Ogg
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DriverCatalog143Test {
    @Test fun recorderKeepsFileControlsAndOffersLiveInput() {
        val recorder = DriverCatalog.registered().single { it.driver.meta.id == "sonicloud" }
        assertTrue(recorder.liveInput && recorder.autoSync && recorder.pickFiles)
        assertTrue(recorder.separateLiveAndFiles)
        assertFalse(recorder.archive)
    }

    @Test fun packetFileBecomesValidStereoOggWithOriginalBytes() {
        val raw=File.createTempFile("driver-opus",".part"); val ogg=File.createTempFile("driver-opus",".ogg")
        try {
            val packet=ByteArray(160).apply { this[0]=0xfc.toByte() }
            raw.writeBytes(packet+packet)
            assertTrue(DriverCatalog.encode("d3200",raw,ogg))
            val bytes=ogg.readBytes(); var at=0; var pages=0
            while(at<bytes.size) {
                assertEquals("OggS",String(bytes,at,4))
                val count=bytes[at+26].toInt() and 255
                val size=(0 until count).sumOf { bytes[at+27+it].toInt() and 255 }
                val page=bytes.copyOfRange(at,at+27+count+size)
                val expected=ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN).getInt(22)
                repeat(4) { page[22+it]=0 }; assertEquals(expected,D3200Ogg.crc(page))
                if(pages==0) assertEquals(2,bytes[at+28+9].toInt())
                if(pages==2) {
                    assertEquals(1920L,ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN).getLong(6))
                    assertEquals(4,page[5].toInt()); assertEquals(320,size)
                    assertArrayEquals(packet+packet,page.copyOfRange(27+count,page.size))
                }
                pages++; at+=page.size
            }
            assertEquals(3,pages)
        } finally { raw.delete(); ogg.delete() }
    }

    /** 录音卡每包 40 字节、单声道；结尾不满一包的零头不要，已经是 WAV 的不动 */
    @Test fun cardPacketsBecomeMonoOgg() {
        val raw=File.createTempFile("card-opus",".part"); val ogg=File.createTempFile("card-opus",".ogg")
        try {
            raw.writeBytes(ByteArray(40*60+13) { if (it % 40 == 0) 0x48 else 1 })
            assertTrue(DriverCatalog.encode("sonicloud",raw,ogg))
            val bytes=ogg.readBytes(); assertEquals(1,bytes[28+9].toInt())
            val last=String(bytes,Charsets.ISO_8859_1).lastIndexOf("OggS")
            assertEquals(4,bytes[last+5].toInt()); assertEquals(60*960L,ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getLong(last+6))
            raw.writeBytes("RIFF1234WAVE".toByteArray()); assertFalse(DriverCatalog.encode("sonicloud",raw,ogg))
            System.getenv("CARD_OPUS")?.let { assertTrue(DriverCatalog.encode("sonicloud",File(it),File("$it.ogg"))) }
        } finally { raw.delete(); ogg.delete() }
    }
}
