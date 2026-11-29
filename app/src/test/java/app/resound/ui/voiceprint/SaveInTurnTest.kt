package app.resound.ui.voiceprint

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SaveInTurnTest {
    @Test fun savesAllInOrder() = runBlocking {
        val saved = mutableListOf<Long>()
        val left = saveInTurn(listOf(1L, 2L, 3L), { saved += it; true })
        assertEquals(emptyList<Long>(), left)
        assertEquals(listOf(1L, 2L, 3L), saved)
    }

    @Test fun stopsAtFirstFailureAndRetryContinuesFromThere() = runBlocking {
        val tried = mutableListOf<Long>()
        // 第 2 组第一次失败
        var failOnce = 2L
        val save = { id: Long -> tried += id; if (id == failOnce) { failOnce = -1; false } else true }
        val left = saveInTurn(listOf(1L, 2L, 3L, 4L), save)
        assertEquals(listOf(2L, 3L, 4L), left)
        assertEquals(listOf(1L, 2L), tried)
        assertEquals(emptyList<Long>(), saveInTurn(left, save))
        assertEquals(listOf(1L, 2L, 2L, 3L, 4L), tried)
    }

    @Test fun progressLabelShowsCountNotList() {
        assertEquals("正在保存 1/3…", savingLabel(0, 3))
        assertEquals("正在保存 3/3…", savingLabel(3, 3))
    }
}
