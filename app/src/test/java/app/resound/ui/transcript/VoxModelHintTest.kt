package app.resound.ui.transcript

import app.resound.transcribe.local.LocalAsrLanguage
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoxModelHintTest {
    @Test fun acceleratedPhoneKeepsSenseVoiceEvenForMandarin() {
        val hint = voxModelHint(LocalAsrLanguage.Chinese, eligible = false)
        assertTrue(hint.contains("使用 SenseVoice"))
        assertFalse(hint.contains("尝试 VoxNexus"))
    }

    @Test fun cpuMandarinExplainsLanguageSwitch() {
        val hint = voxModelHint(LocalAsrLanguage.Chinese, eligible = true)
        assertTrue(hint.contains("仅支持普通话"))
        assertTrue(hint.contains("自动改用 SenseVoice"))
    }
}
