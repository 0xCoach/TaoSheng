package app.resound.digest

import org.junit.Test
import org.junit.Assert.assertEquals

/** 0.7.1：“整理前先思考”改回默认开：新装开；升级统一打开一次，原来关着的提示一次；之后尊重用户选择 */
class DeepThinkingDefault222Test {
    private fun store(saved: MutableMap<String, Boolean>, newInstall: Boolean) = DigestPreferenceStore(
        { k, d -> saved[k] ?: d }, { _, d -> d }, { 30 }, { k, v -> saved[k] = v; true }, { _, _ -> true }, { newInstall })

    @Test fun newInstallDefaultsOnWithoutNotice() {
        val s = store(mutableMapOf(), newInstall = true)
        assertEquals(true, s.deepThinking.value)
        assertEquals(false, s.deepThinkingNotice.value)
    }

    @Test fun upgradingUserWhoHadItOffIsTurnedOnAndToldOnce() {
        // 0.7.0 统一关过一次的老用户
        val saved = mutableMapOf("deepThinking" to false, "deepThinkingDefaultOff" to true)
        val s = store(saved, newInstall = false)
        assertEquals(true, s.deepThinking.value)
        assertEquals(true, s.deepThinkingNotice.value)
        s.dismissDeepThinkingNotice()
        assertEquals(false, store(saved, newInstall = false).deepThinkingNotice.value)
    }

    @Test fun upgradingUserWhoHadItOnSeesNoNotice() {
        val s = store(mutableMapOf("deepThinking" to true), newInstall = false)
        assertEquals(true, s.deepThinking.value)
        assertEquals(false, s.deepThinkingNotice.value)
    }

    @Test fun turningItOffAfterwardsSticks() {
        val saved = mutableMapOf<String, Boolean>()
        store(saved, newInstall = false).setDeepThinking(false)
        val again = store(saved, newInstall = false)
        assertEquals(false, again.deepThinking.value)
    }

    @Test fun pendingOldTurnedOffNoticeIsReplaced() {
        // 0.7.0 的“已为你关掉”还没看，升级后换成“已为你打开”，不会两条说法打架
        val s = store(mutableMapOf("deepThinking" to false, "deepThinkingNotice" to true, "deepThinkingDefaultOff" to true), newInstall = false)
        assertEquals(true, s.deepThinking.value)
        assertEquals(true, s.deepThinkingNotice.value)
    }
}
