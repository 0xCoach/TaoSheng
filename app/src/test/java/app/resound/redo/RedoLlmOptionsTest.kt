package app.resound.redo

import app.resound.digest.LlmPreset
import app.resound.digest.OfficialLlmProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedoLlmOptionsTest {
    private val official = LlmPreset(OfficialLlmProvider.ID, OfficialLlmProvider.NAME, "", "服务端选模")

    @Test fun officialIsSelectableWheneverTheServiceIsAvailable() {
        assertTrue(llmOptionReady(official, "", withoutKey = true, officialAvailable = true))
        assertFalse(llmOptionReady(official, "", withoutKey = true, officialAvailable = false))
    }

    @Test fun ownKeyProvidersStillNeedKeyModelAndValidAddress() {
        val own = LlmPreset("deepseek", "DeepSeek", "https://api.deepseek.com", "deepseek-chat")
        assertTrue(llmOptionReady(own, "sk-1", withoutKey = false, officialAvailable = false))
        assertFalse(llmOptionReady(own, "", withoutKey = false, officialAvailable = true))
        assertFalse(llmOptionReady(own.copy(baseUrl = ""), "sk-1", withoutKey = false, officialAvailable = true))
        assertFalse(llmOptionReady(own.copy(model = ""), "sk-1", withoutKey = false, officialAvailable = true))
    }
}
