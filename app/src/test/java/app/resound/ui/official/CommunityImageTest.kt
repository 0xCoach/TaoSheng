package app.resound.ui.official

import org.junit.Assert.*
import org.junit.Test

class CommunityImageTest {
    @Test fun detectsSupportedImageHeaders() {
        assertEquals("image/jpeg" to "jpg", imageType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0)))
        assertEquals("image/png" to "png", imageType(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0)))
        assertEquals("image/webp" to "webp", imageType("RIFF0000WEBPVP8 ".toByteArray(Charsets.US_ASCII)))
        assertNull(imageType("<html>".toByteArray()))
    }
}
