package app.resound.ask

import app.resound.ask.core.AskServiceChanged
import app.resound.digest.LlmError
import app.resound.digest.LlmException
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class AskServiceSwitch275Test {
    @Test fun repeatedServiceChangesStopAfterTwoRestarts() = runTest {
        var calls = 0
        val engine = AskEngine(AskStream { _, _, _, _ ->
            check(++calls <= 3)
            throw AskServiceChanged()
        }, JSONArray(), { _, _, _ -> error("无需工具") }, { _, _ -> })
        val failure = runCatching { engine.answer("", emptyList(), "合成问题") {} }.exceptionOrNull()
        assertEquals(LlmError.Server, (failure as LlmException).type)
        assertEquals(3, calls)
    }
}
