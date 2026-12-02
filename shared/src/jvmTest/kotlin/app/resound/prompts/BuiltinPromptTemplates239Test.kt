package app.resound.prompts

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BuiltinPromptTemplates239Test {
    @Test fun everyTemplateMatchesItsLegacySnapshot() {
        val file = requireNotNull(javaClass.getResource("builtin-prompt-snapshots.json"))
        val snapshots = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals(snapshots.keys, BuiltinPromptTemplates.ids)
        for ((id, snapshot) in snapshots) {
            val data = snapshot.jsonObject
            val values = data.getValue("values").jsonObject.map { (key, value) -> key to value.jsonPrimitive.content }
            assertEquals(id, data.getValue("text").jsonPrimitive.content, BuiltinPromptTemplates.render(id, *values.toTypedArray()))
        }
    }

    @Test fun rejectsMissingUnexpectedAndDuplicateSlots() {
        val id = "redo.skill_input_header"
        assertThrows(IllegalArgumentException::class.java) { BuiltinPromptTemplates.render(id) }
        assertThrows(IllegalArgumentException::class.java) { BuiltinPromptTemplates.render(id, "TODAY" to "2026-12-02") }
        assertThrows(IllegalArgumentException::class.java) {
            BuiltinPromptTemplates.render(id, "DATE" to "2026-12-02", "DATE" to "2026-12-03")
        }
    }

    @Test fun preservesLiteralPlaceholdersInInsertedData() {
        assertEquals(
            "当前日期：2026-12-02\n近期已找到的事件（可能不完整）：\n记下 {{TODAY}} 和 \$5。",
            BuiltinPromptTemplates.render("ask.suggestions_user", "TODAY" to "2026-12-02", "RECENT_EVENTS" to "记下 {{TODAY}} 和 \$5。"),
        )
    }
}
