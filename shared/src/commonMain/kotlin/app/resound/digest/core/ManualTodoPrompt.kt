@file:OptIn(kotlin.time.ExperimentalTime::class)
package app.resound.digest.core

import app.resound.prompts.BuiltinPromptTemplates
import app.resound.digest.*
import app.resound.net.Obj as JSONObject
import app.resound.net.Arr as JSONArray
import app.resound.net.NetLlmException as LlmException
import app.resound.net.NetLlmError as LlmError
import kotlinx.datetime.*
import kotlin.time.Instant


/** 手动输入只作为资料；拆卡沿用整理日历和时间解析规则。 */
object ManualTodoPrompt {
    /** [now] 是此刻的钟点：用户常说“3 分钟后”“半小时后”“今晚”，没有它模型算不出具体时间 */
    fun system(today: LocalDate, now: LocalTime = LocalTime(12, 0)) = BuiltinPromptTemplates.render(
        "todo.manual_system", "TODAY" to today.toString(), "WEEKDAY" to "一二三四五六日"[today.dayOfWeek.isoDayNumber - 1].toString(),
        "CURRENT_TIME" to clock(now), "CALENDAR" to DigestPrompt.calendar(today),
    )

    fun parse(raw: String, zone: TimeZone): List<TodoDraft> {
        val json = JSONObject(raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```"))
        val items = json.getJSONArray("items")
        require(items.length() > 0)
        return (0 until minOf(items.length(), 5)).map { index ->
            val row = items.getJSONObject(index)
            fun field(key: String): String? {
                val value = row.opt(key)
                if (value == null || value == JSONObject.NULL) return null
                require(value is String)
                return value.trim().takeIf { it.isNotEmpty() && it != "null" }
            }
            val category = field("category")
            require(category in setOf("待办", "约定", "备忘"))
            val content = requireNotNull(field("content"))
            val kind = if (category == "待办") field("kind") ?: "我要做" else null
            require(kind == null || kind in setOf("我要做", "我答应别人", "别人答应我"))
            val due = field("dueText")
            val dueAt = due?.let { requireNotNull(DigestPrompt.parseDue(it, zone)) }
            // 自己添加的待办默认强提醒（有时间才生效）；AI 从对话里整理出来的默认不加
            TodoDraft(category!!, kind, content, due, dueAt, field("who"), strongReminder = true)
        }
    }
}
