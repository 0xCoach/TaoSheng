package app.resound.digest.core

import org.junit.Assert.assertEquals
import org.junit.Test

class TodoDedupeTest {
    private fun t(s: String, due: Long? = null) = TodoDedupe.Todo(s, due)

    @Test fun repeatsInOneBatchKeepFirst() {
        val items = listOf(t("把投标流程中所有事项列清楚，明确责任人"), t("把投标流程中所有事项列清楚，明确责任人和所需资源"), t("给璐璐打电话"))
        assertEquals(listOf(0, 2), TodoDedupe.keep(items, listOf(true, true, true), emptyList()))
    }

    @Test fun identicalSingleCharacterContentNeedsNoBigrams() {
        val items = listOf(t("盐"), t("盐"), t("糖"))
        assertEquals(listOf(0, 2), TodoDedupe.keep(items, listOf(true, true, true), emptyList()))
    }

    @Test fun alreadyExistingTodoIsNotCreatedAgain() {
        assertEquals(listOf(1), TodoDedupe.keep(listOf(t("向龚老板确认前端投资是否上会"), t("给猫添猫粮")), listOf(true, true),
            listOf(t("向龚老板确认前端投资性支出是否需要上会"))))
    }

    @Test fun differentDaysAreDifferentTodos() {
        val day = 86_400_000L
        assertEquals(listOf(0, 1), TodoDedupe.keep(listOf(t("明天七点出门", day), t("后天七点出门", 2 * day)), listOf(true, true), emptyList()))
    }

    @Test fun nonTodosAndUnrelatedTodosStay() {
        val items = listOf(t("预算 300 万"), t("预算 300 万"), t("找郑琦确认测算方案"), t("跟唐冲确认竞标流程"))
        assertEquals(listOf(0, 1, 2, 3), TodoDedupe.keep(items, listOf(false, false, true, true), emptyList()))
    }
}
