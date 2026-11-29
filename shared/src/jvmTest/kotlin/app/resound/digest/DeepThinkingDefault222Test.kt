package app.resound.digest

import org.junit.Test
import org.junit.Assert.assertEquals

/** “整理前先思考”改为默认关：新装关；老用户升级统一关一次，原来开着的提示一次 */
class DeepThinkingDefault222Test {
    private fun store(saved: MutableMap<String, Boolean>, newInstall: Boolean) = DigestPreferenceStore(
        { k, d -> saved[k] ?: d }, { _, d -> d }, { 30 }, { k, v -> saved[k] = v; true }, { _, _ -> true }, { newInstall })

    @Test fun newInstallDefaultsOffWithoutNotice() {
        val s = store(mutableMapOf(), newInstall = true)
        assertEquals(false, s.deepThinking.value)
        assertEquals(false, s.deepThinkingNotice.value)
    }

    @Test fun upgradingUserWhoHadItOnIsTurnedOffAndToldOnce() {
        val saved = mutableMapOf("deepThinking" to true, "deepThinkingDefaultOn" to true)
        val s = store(saved, newInstall = false)
        assertEquals(false, s.deepThinking.value)
        assertEquals(true, s.deepThinkingNotice.value)
        s.dismissDeepThinkingNotice()
        assertEquals(false, store(saved, newInstall = false).deepThinkingNotice.value)
    }

    @Test fun upgradingUserWhoHadItOffSeesNoNotice() {
        val s = store(mutableMapOf("deepThinking" to false), newInstall = false)
        assertEquals(false, s.deepThinking.value)
        assertEquals(false, s.deepThinkingNotice.value)
    }

    @Test fun turningItOnAfterwardsSticks() {
        val saved = mutableMapOf<String, Boolean>()
        store(saved, newInstall = false).setDeepThinking(true)
        val again = store(saved, newInstall = false)
        assertEquals(true, again.deepThinking.value)
        assertEquals(false, again.deepThinkingNotice.value)
    }

    @Test fun pendingOldNoticeIsReplacedNotShownForAWrongReason() {
        val s = store(mutableMapOf("deepThinking" to false, "deepThinkingNotice" to true), newInstall = false)
        assertEquals(false, s.deepThinkingNotice.value)
    }
}
