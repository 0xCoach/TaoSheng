package app.resound.net

import org.junit.Assert.assertEquals
import org.junit.Test

class PromptCacheTest {
    @Test fun usageCountsBothFormatsOnceAndBoundsMalformedCounts() {
        assertEquals(7L, Obj("""{"prompt_tokens":10,"prompt_tokens_details":{"cached_tokens":7},"prompt_cache_hit_tokens":8}""").tokenUsage().cachedTokens)
        assertEquals(8L, Obj("""{"prompt_tokens":10,"prompt_cache_hit_tokens":8}""").tokenUsage().cachedTokens)
        assertEquals(4L, Obj("""{"prompt_tokens":4,"prompt_cache_hit_tokens":999}""").tokenUsage().cachedTokens)
    }
}
