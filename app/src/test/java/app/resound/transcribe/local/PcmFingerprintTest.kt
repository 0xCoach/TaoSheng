package app.resound.transcribe.local

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Test

class PcmFingerprintTest {
    @Test fun keepsOldResumeKeysAcrossFullAndPartialBuffers() {
        for (size in listOf(0, 1, 8192, 16389)) {
            val pcm = ShortArray(size) { (it * 7919 - 32768).toShort() }
            val old = MessageDigest.getInstance("SHA-256")
            pcm.forEach { old.update(it.toByte()); old.update((it.toInt() shr 8).toByte()) }
            val expected = old.digest().joinToString("") { "%02x".format(it) }
            assertEquals(expected, LocalResumeFiles.pcmHash(pcm))
        }
    }
}
