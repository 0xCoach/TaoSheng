package app.resound.net

import app.resound.digest.LlmPreset
import org.junit.Assert.*
import org.junit.Test

class PromptCacheTest {
    @Test fun usageCountsBothFormatsOnceAndBoundsMalformedCounts() {
        assertEquals(7L, Obj("""{"prompt_tokens":10,"prompt_tokens_details":{"cached_tokens":7},"prompt_cache_hit_tokens":8}""").tokenUsage().cachedTokens)
        assertEquals(8L, Obj("""{"prompt_tokens":10,"prompt_cache_hit_tokens":8}""").tokenUsage().cachedTokens)
        assertEquals(4L, Obj("""{"prompt_tokens":4,"prompt_cache_hit_tokens":999}""").tokenUsage().cachedTokens)
    }

    @Test fun markerRequiresLongSystemAndSupportedUpstream() {
        fun message(host: String, text: String, model: String = "qwen-flash") = Arr().put(Obj().put("role", "system").put("content", text)).also {
            it.markBailianPrefix(LlmPreset("test", "", "https://$host/compatible-mode/v1", model))
        }.getJSONObject(0)
        val long = "合成提示".repeat(500)
        val block = message("dashscope.aliyuncs.com", long).getJSONArray("content").getJSONObject(0)
        assertEquals(long, block.getString("text"))
        assertEquals("ephemeral", block.getJSONObject("cache_control").getString("type"))
        assertEquals(long, message("dashscope.aliyuncs.com.example.org", long).getString("content"))
        assertNotNull(message("sample.eu-central-1.maas.aliyuncs.com", long, "qwen-plus").optJSONArray("content"))
        assertEquals("短", message("dashscope.aliyuncs.com", "短").getString("content"))
    }
}
